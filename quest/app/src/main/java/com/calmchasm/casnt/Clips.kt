package com.calmchasm.casnt

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Environment
import android.provider.MediaStore
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps the last few seconds of the encoded stream in memory so "Clip it" can save them as an
 * MP4 to Movies/Casnt Clips on the Quest, without recording the whole stream.
 */
class ClipBuffer(private val seconds: Int, bitsPerSecond: Int) {
    private class Sample(val video: Boolean, val data: ByteArray, val pts: Long, val key: Boolean)

    private val samples = ArrayDeque<Sample>()
    private var bytes = 0L
    private val maxBytes = minOf(250_000_000L, bitsPerSecond / 8L * (seconds + 6) * 3 / 2)
    @Volatile var videoFormat: MediaFormat? = null
    @Volatile var audioFormat: MediaFormat? = null
    @Volatile var saving = false
        private set

    fun add(video: Boolean, data: ByteArray, pts: Long, key: Boolean) = synchronized(this) {
        samples.addLast(Sample(video, data, pts, key))
        bytes += data.size
        val keepUs = (seconds + 4) * 1_000_000L
        while (samples.size > 1 && (pts - samples.first().pts > keepUs || bytes > maxBytes)) {
            bytes -= samples.removeFirst().data.size
        }
    }

    /** Saves the clip on a background thread; [done] gets a short message for the user. */
    fun save(ctx: Context, done: (String) -> Unit) {
        val vf = videoFormat
        if (vf == null) { done("Nothing to clip yet"); return }
        if (saving) { done("Still saving the last clip…"); return }
        val list = synchronized(this) { samples.toList() }
        val newest = list.lastOrNull { it.video }?.pts ?: run { done("Nothing to clip yet"); return }
        val from = newest - seconds * 1_000_000L
        val startIdx = list.indexOfFirst { it.video && it.key && it.pts >= from }.takeIf { it >= 0 }
            ?: list.indexOfFirst { it.video && it.key }.takeIf { it >= 0 }
            ?: run { done("Nothing to clip yet"); return }
        val startPts = list[startIdx].pts
        val af = audioFormat
        saving = true
        Thread({
            var msg: String
            var uri: android.net.Uri? = null
            try {
                val name = "Casnt clip " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).format(Date()) + ".mp4"
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Casnt Clips")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = ctx.contentResolver
                val u = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: throw IllegalStateException("no storage")
                uri = u
                var secs = 0L
                resolver.openFileDescriptor(u, "rw")!!.use { pfd ->
                    val mux = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    val vt = mux.addTrack(vf)
                    val at = af?.let { mux.addTrack(it) } ?: -1
                    mux.start()
                    val info = MediaCodec.BufferInfo()
                    var lastV = -1L
                    var lastA = -1L
                    for (i in startIdx until list.size) {
                        val s = list[i]
                        val t = s.pts - startPts
                        if (t < 0) continue
                        if (s.video) {
                            if (t <= lastV) continue
                            lastV = t
                            info.set(0, s.data.size, t, if (s.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                            mux.writeSampleData(vt, ByteBuffer.wrap(s.data), info)
                        } else if (at >= 0) {
                            if (t <= lastA) continue
                            lastA = t
                            info.set(0, s.data.size, t, 0)
                            mux.writeSampleData(at, ByteBuffer.wrap(s.data), info)
                        }
                    }
                    secs = (maxOf(lastV, lastA) + 500_000) / 1_000_000
                    mux.stop()
                    mux.release()
                }
                values.clear()
                values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                resolver.update(u, values, null, null)
                msg = "✂ Saved a $secs s clip to Movies/Casnt Clips"
            } catch (e: Exception) {
                uri?.let { try { ctx.contentResolver.delete(it, null, null) } catch (_: Exception) { } }
                msg = "Couldn't save the clip (${e.message ?: e.javaClass.simpleName})"
            }
            saving = false
            done(msg)
        }, "casnt-clip").start()
    }
}

/** Records the whole stream to Movies/Casnt Recordings while live (optional). */
class StreamRecorder(private val ctx: Context, private val vf: MediaFormat, private val af: MediaFormat?) {
    private var mux: MediaMuxer? = null
    private var pfd: android.os.ParcelFileDescriptor? = null
    private var uri: android.net.Uri? = null
    private var vt = -1
    private var at = -1
    private var started = false
    private var base = -1L
    private var lastV = -1L
    private var lastA = -1L
    @Volatile var active = false
        private set
    val name: String = "Casnt stream " + SimpleDateFormat("yyyy-MM-dd HH.mm", Locale.US).format(Date()) + ".mp4"

    fun start(): Boolean = synchronized(this) {
        try {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Casnt Recordings")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val u = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            uri = u
            val fd = ctx.contentResolver.openFileDescriptor(u, "rw") ?: return false
            pfd = fd
            val m = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            vt = m.addTrack(vf)
            at = af?.let { m.addTrack(it) } ?: -1
            mux = m
            active = true
            true
        } catch (_: Exception) { stop(); false }
    }

    /** Called with every encoded sample; recording begins at the next key frame. */
    fun write(video: Boolean, data: ByteArray, pts: Long, key: Boolean) = synchronized(this) {
        val m = mux ?: return
        if (!started) {
            if (!video || !key) return
            m.start(); started = true; base = pts
        }
        val t = pts - base
        if (t < 0) return
        val info = MediaCodec.BufferInfo()
        try {
            if (video) {
                if (t <= lastV) return
                lastV = t
                info.set(0, data.size, t, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                m.writeSampleData(vt, ByteBuffer.wrap(data), info)
            } else if (at >= 0) {
                if (t <= lastA) return
                lastA = t
                info.set(0, data.size, t, 0)
                m.writeSampleData(at, ByteBuffer.wrap(data), info)
            }
        } catch (_: Exception) { }
    }

    /** Finishes the file; returns how many seconds were recorded. */
    fun stop(): Long = synchronized(this) {
        active = false
        val secs = maxOf(lastV, lastA) / 1_000_000
        try { if (started) mux?.stop() } catch (_: Exception) { }
        try { mux?.release() } catch (_: Exception) { }
        mux = null
        try { pfd?.close() } catch (_: Exception) { }
        uri?.let { u ->
            try {
                if (started) ctx.contentResolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                else ctx.contentResolver.delete(u, null, null)
            } catch (_: Exception) { }
        }
        uri = null
        secs
    }
}

/** Casnt's clips and recordings on the Quest, for the Clips tab. */
object ClipLibrary {
    data class Item(val uri: android.net.Uri, val name: String, val durationMs: Long, val size: Long, val folder: String, val width: Int, val height: Int)

    fun list(ctx: Context): List<Item> {
        val out = ArrayList<Item>()
        val cols = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE, MediaStore.Video.Media.RELATIVE_PATH, MediaStore.Video.Media.WIDTH, MediaStore.Video.Media.HEIGHT)
        try {
            ctx.contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cols,
                "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? OR ${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("%Casnt Clips%", "%Casnt Recordings%"), "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    out.add(Item(android.content.ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id),
                        c.getString(1) ?: "clip.mp4", c.getLong(2), c.getLong(3),
                        if ((c.getString(4) ?: "").contains("Recordings")) "Recordings" else "Clips", c.getInt(5), c.getInt(6)))
                }
            }
        } catch (_: Exception) { }
        return out
    }

    fun rename(ctx: Context, item: Item, newName: String): Boolean = try {
        val n = newName.trim().removeSuffix(".mp4").replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80)
        n.isNotEmpty() && ctx.contentResolver.update(item.uri, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, "$n.mp4") }, null, null) > 0
    } catch (_: Exception) { false }

    fun delete(ctx: Context, item: Item): Boolean = try { ctx.contentResolver.delete(item.uri, null, null) > 0 } catch (_: Exception) { false }

    /** A new, empty MP4 in [folder]; returns (uri, fd) for writing. */
    fun create(ctx: Context, name: String, folder: String = "Casnt Clips"): Pair<android.net.Uri, android.os.ParcelFileDescriptor>? = try {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val u = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
        u to ctx.contentResolver.openFileDescriptor(u, "rw")!!
    } catch (_: Exception) { null }

    fun publish(ctx: Context, uri: android.net.Uri) {
        try { ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) } catch (_: Exception) { }
    }
}

/** Trims a clip (no re-encode, starts on the key frame before [startMs]) or turns it into a 9:16 vertical video. */
object ClipEdit {
    fun trim(ctx: Context, src: ClipLibrary.Item, startMs: Long, endMs: Long): String {
        val ex = android.media.MediaExtractor()
        val base = src.name.removeSuffix(".mp4")
        val out = ClipLibrary.create(ctx, "$base (trim).mp4") ?: return "Couldn't make the new file"
        try {
            ex.setDataSource(ctx, src.uri, null)
            val mux = MediaMuxer(out.second.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val map = HashMap<Int, Int>()
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") || mime.startsWith("audio/")) { ex.selectTrack(i); map[i] = mux.addTrack(f) }
            }
            mux.start()
            ex.seekTo(startMs * 1000, android.media.MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val buf = ByteBuffer.allocate(4 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            var first = -1L
            while (true) {
                val n = ex.readSampleData(buf, 0)
                if (n < 0) break
                val t = ex.sampleTime
                if (t > endMs * 1000) break
                if (first < 0) first = t
                val track = map[ex.sampleTrackIndex]
                if (track != null) {
                    info.set(0, n, t - first, if (ex.sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    mux.writeSampleData(track, buf, info)
                }
                ex.advance()
            }
            mux.stop(); mux.release()
            out.second.close()
            ClipLibrary.publish(ctx, out.first)
            return "✂ Saved \"$base (trim)\""
        } catch (e: Exception) {
            try { out.second.close() } catch (_: Exception) { }
            try { ctx.contentResolver.delete(out.first, null, null) } catch (_: Exception) { }
            return "Couldn't trim (${e.message ?: "error"})"
        } finally { ex.release() }
    }

    /** Re-encodes [src] as 1080×1920 (Zoom = cropped to fill, Fit = whole picture in the middle). */
    fun vertical(ctx: Context, src: ClipLibrary.Item, fit: Boolean, progress: (Int) -> Unit): String {
        val base = src.name.removeSuffix(".mp4")
        val out = ClipLibrary.create(ctx, "$base (vertical).mp4") ?: return "Couldn't make the new file"
        val vex = android.media.MediaExtractor()
        val aex = android.media.MediaExtractor()
        var dec: MediaCodec? = null
        var enc: MediaCodec? = null
        var comp: Compositor? = null
        try {
            vex.setDataSource(ctx, src.uri, null)
            aex.setDataSource(ctx, src.uri, null)
            val vt = (0 until vex.trackCount).first { vex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("video/") }
            val atrack = (0 until aex.trackCount).firstOrNull { aex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }
            vex.selectTrack(vt)
            val inF = vex.getTrackFormat(vt)
            val iw = inF.getInteger(MediaFormat.KEY_WIDTH)
            val ih = inF.getInteger(MediaFormat.KEY_HEIGHT)
            val durUs = if (inF.containsKey(MediaFormat.KEY_DURATION)) inF.getLong(MediaFormat.KEY_DURATION) else src.durationMs * 1000
            val ow = 1080; val oh = 1920
            val ef = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, ow, oh).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000); setInteger(MediaFormat.KEY_FRAME_RATE, 30); setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            val e = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC); enc = e
            e.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encSurface = e.createInputSurface()
            e.start()
            val c = Compositor(ow, oh, iw, ih, 60, portraitFit = fit, offline = true); comp = c
            val drawn = java.util.concurrent.Semaphore(0)
            c.onDrawn = { drawn.release() }
            val decSurface = c.start(encSurface) ?: throw IllegalStateException("GL")
            val d = MediaCodec.createDecoderByType(inF.getString(MediaFormat.KEY_MIME)!!); dec = d
            d.configure(inF, decSurface, null, 0)
            d.start()
            val mux = MediaMuxer(out.second.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxV = -1
            var muxA = -1
            var started = false
            val pendingAudio = atrack != null
            if (atrack != null) aex.selectTrack(atrack)
            val info = MediaCodec.BufferInfo()
            var inDone = false
            var decDone = false
            var encDone = false
            while (!encDone) {
                if (!inDone) {
                    val i = d.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = vex.readSampleData(d.getInputBuffer(i)!!, 0)
                        if (n < 0) { d.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { d.queueInputBuffer(i, 0, n, vex.sampleTime, 0); vex.advance() }
                    }
                }
                if (!decDone) {
                    val o = d.dequeueOutputBuffer(info, 10_000)
                    if (o >= 0) {
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val render = info.size > 0
                        d.releaseOutputBuffer(o, render)
                        if (render) { drawn.tryAcquire(500, java.util.concurrent.TimeUnit.MILLISECONDS); progress((info.presentationTimeUs * 100 / maxOf(1L, durUs)).toInt().coerceIn(0, 99)) }
                        if (eos) { decDone = true; e.signalEndOfInputStream() }
                    }
                }
                val eo = e.dequeueOutputBuffer(info, 10_000)
                if (eo == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    muxV = mux.addTrack(e.outputFormat)
                    if (pendingAudio) muxA = mux.addTrack(aex.getTrackFormat(atrack!!))
                    mux.start(); started = true
                } else if (eo >= 0) {
                    val b = e.getOutputBuffer(eo)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0 && started) mux.writeSampleData(muxV, b, info)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encDone = true
                    e.releaseOutputBuffer(eo, false)
                }
            }
            if (muxA >= 0) { // copy the audio as it is
                val buf = ByteBuffer.allocate(1024 * 1024)
                while (true) {
                    val n = aex.readSampleData(buf, 0)
                    if (n < 0) break
                    info.set(0, n, aex.sampleTime, 0)
                    mux.writeSampleData(muxA, buf, info)
                    aex.advance()
                }
            }
            if (started) mux.stop()
            mux.release()
            out.second.close()
            ClipLibrary.publish(ctx, out.first)
            progress(100)
            return "📱 Saved \"$base (vertical)\""
        } catch (e: Exception) {
            try { out.second.close() } catch (_: Exception) { }
            try { ctx.contentResolver.delete(out.first, null, null) } catch (_: Exception) { }
            return "Couldn't make the vertical video (${e.message ?: "error"})"
        } finally {
            try { dec?.stop(); dec?.release() } catch (_: Exception) { }
            comp?.release()
            try { enc?.stop(); enc?.release() } catch (_: Exception) { }
            vex.release(); aex.release()
        }
    }
}
