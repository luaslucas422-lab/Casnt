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
