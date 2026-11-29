package com.calmchasm.casnt

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Surface
import android.widget.Toast
import org.json.JSONObject
import java.nio.ByteOrder

/** One place a stream goes. */
data class Dest(val platform: String, val server: String, val key: String, val chat: String)

/** One Go Live setup, read from Prefs when the user presses Go Live (or Test). */
data class LiveSetup(
    val dests: List<Dest>,
    val outW: Int, val outH: Int, val fps: Int, val bitrate: Int,
    val portrait: Boolean, val fit: Boolean, val test: Boolean, val share: String,
    val autoQuality: Boolean, val record: Boolean,
) {
    val platform get() = dests.firstOrNull()?.platform ?: "custom"

    companion object {
        /** (width, height, fps, bitrate) for a quality name, landscape. */
        fun quality(q: String): IntArray = when (q) {
            "720p30" -> intArrayOf(1280, 720, 30, 3_500_000)
            "1080p30" -> intArrayOf(1920, 1080, 30, 5_000_000)
            "1080p60" -> intArrayOf(1920, 1080, 60, 6_000_000)
            else -> intArrayOf(1280, 720, 60, 4_500_000)
        }

        fun bitrate(prefs: Prefs): Int {
            val base = quality(prefs.liveQuality)[3]
            val mul = when (prefs.liveBitrate) { "low" -> 0.65; "high" -> 1.35; else -> 1.0 }
            return (base * mul).toInt().coerceIn(1_500_000, 9_000_000)
        }

        fun dest2(prefs: Prefs): Dest? {
            if (!prefs.flag("d2On", false)) return null
            val p = prefs.str("d2Platform", "youtube")
            val server = prefs.str("d2Server").ifBlank { LiveDefaults.server(p) }
            val key = prefs.str("d2Key")
            if (key.isBlank() || server.isBlank()) return null
            return Dest(p, server, key, prefs.str("d2Chat"))
        }

        fun from(prefs: Prefs, test: Boolean): LiveSetup {
            val p = prefs.livePlatform
            val q = quality(prefs.liveQuality)
            val portrait = prefs.liveLayout == "portrait"
            val dests = listOfNotNull(Dest(p, prefs.liveServer(p), prefs.liveKey(p), prefs.liveChat(p)), dest2(prefs))
            return LiveSetup(dests, if (portrait) q[1] else q[0], if (portrait) q[0] else q[1], q[2], bitrate(prefs),
                portrait, prefs.livePortrait == "fit", test, prefs.liveShare, prefs.flag("autoQuality", true), prefs.flag("recordAuto", false))
        }
    }
}

/** What the Go Live screens, the phone page and the PC dashboard show. Listeners run on the main thread. */
object LiveState {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<() -> Unit>()
    @Volatile var running = false
    @Volatile var setup: LiveSetup? = null
    /** "starting", "connecting", "live", "reconnecting", "test" or "off". */
    @Volatile var status = "off"
    @Volatile var note = ""
    @Volatile var chatStatus = ""
    @Volatile var clipNote = ""
    @Volatile var startedAt = 0L
    @Volatile var kbps = 0
    @Volatile var fps = 0
    @Volatile var dropped = 0L
    @Volatile var battery = -1
    @Volatile var game = true
    @Volatile var mic = true
    @Volatile var tts = false
    @Volatile var outLabel = ""
    @Volatile var bitrateNow = 0
    @Volatile var overlayVersion = 0
    @Volatile var viewers = -1
    @Volatile var recording = false
    @Volatile var scene = "game"
    @Volatile var scenes: List<Scene> = Scene.defaults
    @Volatile var poll: Poll? = null
    @Volatile var dests: List<Pair<String, String>> = emptyList()
    @Volatile var canSend = false
    @Volatile var countdownEndsAt = 0L
    @Volatile var nowPlaying = ""
    @Volatile var selected: String? = null
    val chat = ArrayDeque<ChatMsg>()

    fun chatSnapshot(): List<ChatMsg> = synchronized(chat) { chat.toList() }
    fun listen(l: () -> Unit) { listeners.add(l) }
    fun unlisten(l: () -> Unit) { listeners.remove(l) }
    fun changed() { main.post { listeners.toList().forEach { it() } } }
}

/** Keeps a little audio between the recorder threads and the mixer. */
private class ShortRing(size: Int) {
    private val buf = ShortArray(size)
    private var r = 0
    private var w = 0
    private var n = 0

    @Synchronized fun write(src: ShortArray, len: Int) {
        for (i in 0 until len) {
            buf[w] = src[i]; w = (w + 1) % buf.size
            if (n < buf.size) n++ else r = (r + 1) % buf.size
        }
    }

    @Synchronized fun read(dst: ShortArray, len: Int, keep: Int) {
        while (n > len + keep) { r = (r + 1) % buf.size; n-- }
        val got = minOf(len, n)
        for (i in 0 until got) { dst[i] = buf[r]; r = (r + 1) % buf.size }
        n -= got
        for (i in got until len) dst[i] = 0
    }
}

/**
 * Go Live: captures the Quest view + game audio + mic, adds cameras, scenes and overlays, encodes
 * H.264 + AAC and streams it over RTMP to up to two platforms at once. No PC needed.
 */
class LiveService : Service() {
    private lateinit var prefs: Prefs
    private lateinit var setup: LiveSetup
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var comp: Compositor? = null
    private var venc: MediaCodec? = null
    private var encSurface: Surface? = null
    private var aenc: MediaCodec? = null
    @Volatile private var running = false
    @Volatile private var sps: ByteArray? = null
    @Volatile private var pps: ByteArray? = null
    @Volatile private var asc: ByteArray? = null
    private var clips: ClipBuffer? = null
    @Volatile private var recorder: StreamRecorder? = null
    private val chats = ArrayList<ChatSource>()
    private var speaker: Speaker? = null
    private val fx = FxMixer()
    private var painter: OverlayPainter? = null
    @Volatile private var overlayDirty = true
    private val alertQueue = ArrayDeque<ChatMsg>()
    @Volatile private var alert: ChatMsg? = null
    private var alertUntil = 0L
    private var lastDing = 0L
    private var outW = 0
    private var outH = 0
    private var outFps = 30
    private var outBitrate = 0
    private val main = Handler(Looper.getMainLooper())
    private val dests = ArrayList<Destination>()
    private val events = ArrayDeque<ChatMsg>()
    private val leaderboard = Leaderboard()
    private val hype = HypeMeter()
    private var commands = Commands(emptyMap())
    @Volatile private var command: Pair<String, String>? = null
    private var commandUntil = 0L
    private var filter = ChatFilter("")
    private val viewerCounts = HashMap<Int, Int>()
    @Volatile private var facecamAt = 0L
    @Volatile private var facecamAspect = 4f / 3f
    @Volatile private var pngAspect = 0f
    private var roomCam: RoomCam? = null
    @Volatile private var roomOn = false
    @Volatile private var micBeforeScene: Boolean? = null
    @Volatile private var autoClipAt = 0L
    private var pc: Panel? = null
    @Volatile private var pcUp = false
    @Volatile private var pcNowPlaying = ""
    private val soundCache = HashMap<String, ShortArray?>()

    override fun onBind(intent: Intent?): IBinder? = null

    // ================================================================ destinations
    private inner class Destination(val n: Int, val d: Dest, val target: RtmpTarget, val name: String) {
        @Volatile var publisher: RtmpPublisher? = null
        @Volatile var status = "connecting"
        @Volatile var ever = false

        fun start() = Thread({ loop() }, "casnt-live-dest$n").start()

        private fun loop() {
            val until = System.currentTimeMillis() + 4000
            while (running && (sps == null || asc == null) && System.currentTimeMillis() < until) Thread.sleep(50)
            var attempt = 0
            while (running) {
                val cur = publisher
                if (cur != null && cur.connected) { try { Thread.sleep(300) } catch (_: InterruptedException) { break }; continue }
                if (status != "failed") status = if (ever) "reconnecting" else "connecting"
                refreshStatus()
                val p = RtmpPublisher(target)
                p.setMeta(outW, outH, outFps, outBitrate, 160_000)
                val s = sps; val pp = pps
                if (s != null && pp != null) p.setVideoConfig(s, pp)
                asc?.let { p.setAudioConfig(it) }
                p.onNeedKeyFrame = { requestKeyFrame() }
                p.onDropped = { reason -> LiveState.note = "$name: $reason"; LiveState.changed() }
                val err = p.connect()
                if (!running) { p.close(); break }
                if (err == null) {
                    publisher = p
                    ever = true; attempt = 0
                    status = "live"
                    if (LiveState.startedAt == 0L) LiveState.startedAt = System.currentTimeMillis()
                    LiveState.note = ""
                    requestKeyFrame()
                    overlayDirty = true
                    refreshStatus()
                    continue
                }
                attempt++
                LiveState.note = "$name: $err"
                status = "error"
                refreshStatus()
                val refused = err.contains("refused", true)
                if (!ever && ((refused && attempt >= 2) || attempt >= 4)) {
                    status = "failed"
                    if (dests.all { it.status == "failed" }) { main.post { stopLive("$name: $err") }; break }
                    refreshStatus(); break
                }
                try { Thread.sleep(minOf(10_000L, 2000L * attempt)) } catch (_: InterruptedException) { break }
            }
        }

        fun close() { val p = publisher; publisher = null; Thread({ p?.close() }, "casnt-live-close").start() }
    }

    private fun refreshStatus() {
        if (setup.test) return
        LiveState.dests = dests.map { it.name to when (it.status) { "live" -> "LIVE"; "reconnecting" -> "reconnecting"; "failed" -> "failed"; "error" -> "retrying"; else -> "connecting" } }
        LiveState.status = when {
            dests.any { it.status == "live" } -> "live"
            dests.any { it.ever } -> "reconnecting"
            else -> "connecting"
        }
        LiveState.changed(); notifyStatus()
    }

    private fun publishers() = dests.mapNotNull { it.publisher }

    // ================================================================ start
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopLive(null); return START_NOT_STICKY }
            ACTION_CLIP -> { clip(); return START_NOT_STICKY }
            ACTION_REC -> { if (running) command("rec", "") else stopSelf(); return START_NOT_STICKY }
        }
        if (running) return START_NOT_STICKY
        prefs = Prefs(this)
        setup = LiveState.setup ?: run { stopSelf(); return START_NOT_STICKY }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        val micAllowed = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        startInForeground(micAllowed)
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = try { mpm.getMediaProjection(resultCode, data) } catch (_: Exception) { null }
        if (mp == null) { stopLive("Couldn't start the capture"); return START_NOT_STICKY }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopLive("The Quest stopped sharing") } }
        }, main)

        running = true
        current = this
        LiveState.running = true
        LiveState.status = "starting"
        LiveState.note = ""; LiveState.clipNote = ""; LiveState.chatStatus = ""
        LiveState.startedAt = 0L
        LiveState.kbps = 0; LiveState.fps = 0; LiveState.dropped = 0
        LiveState.game = prefs.liveGame
        LiveState.mic = prefs.liveMic
        LiveState.tts = prefs.chatTts
        LiveState.viewers = -1
        LiveState.recording = false
        LiveState.poll = null
        LiveState.scenes = Scene.listFrom(prefs.str("scenes"))
        LiveState.scene = "game"
        LiveState.countdownEndsAt = 0L
        LiveState.canSend = false
        LiveState.dests = emptyList()
        synchronized(LiveState.chat) { LiveState.chat.clear() }
        commands = Commands(Commands.parse(prefs.str("commands")))
        filter = ChatFilter(prefs.str("ttsBlocked"))
        LiveState.changed()

        clips = ClipBuffer(prefs.clipSeconds, setup.bitrate + 160_000)
        if (!startVideo(mp)) { stopLive("This Quest couldn't start the stream encoder"); return START_NOT_STICKY }
        LiveState.bitrateNow = outBitrate
        startAudio(mp, micAllowed)
        startChat()
        if (LiveState.tts || prefs.flag("viewerTts", false)) startSpeaker()
        startOverlay()
        startStats()
        applyLayers()
        PhoneHub.start(this)
        startPcLink()

        if (setup.test) {
            LiveState.status = "test"
            LiveState.startedAt = System.currentTimeMillis()
        } else {
            val count = setup.dests.groupingBy { it.platform }.eachCount()
            for ((i, d) in setup.dests.withIndex()) {
                val t = RtmpTarget.parse(d.server, d.key)
                if (t == null) {
                    if (i == 0) { stopLive("That server URL doesn't look right. It should start with rtmp:// or rtmps://"); return START_NOT_STICKY }
                    LiveState.note = "The second destination's server URL doesn't look right, so it was skipped."
                    continue
                }
                val name = LiveDefaults.name(d.platform) + if ((count[d.platform] ?: 0) > 1) " ${i + 1}" else ""
                dests.add(Destination(i + 1, d, t, name))
            }
            dests.forEach { it.start() }
            refreshStatus()
        }
        if (setup.record) main.postDelayed({ if (running && recorder == null) command("rec", "") }, 3000)
        LiveState.changed()
        notifyStatus()
        return START_NOT_STICKY
    }

    // ================================================================ video
    private fun videoFormat(w: Int, h: Int, fps: Int, br: Int, cbr: Boolean, high: Boolean) =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, br)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / fps)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (cbr) setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            if (high) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
            }
        }

    private fun configureVideo(w: Int, h: Int, fps: Int, br: Int): MediaCodec? {
        for ((cbr, high) in listOf(true to true, true to false, false to false)) {
            val codec = try { MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC) } catch (_: Exception) { return null }
            try {
                codec.configure(videoFormat(w, h, fps, br, cbr, high), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return codec
            } catch (_: Exception) { try { codec.release() } catch (_: Exception) { } }
        }
        return null
    }

    private fun startVideo(mp: MediaProjection): Boolean {
        val s = setup
        val tries = mutableListOf(Triple(s.outW, s.outH, s.fps))
        if (maxOf(s.outW, s.outH) > 1280) tries.add(if (s.portrait) Triple(720, 1280, s.fps) else Triple(1280, 720, s.fps))
        tries.add(if (s.portrait) Triple(720, 1280, 30) else Triple(1280, 720, 30))
        for ((w, h, fps) in tries.distinct()) {
            val br = if (w * h < s.outW * s.outH) minOf(s.bitrate, 4_500_000) else s.bitrate
            val codec = configureVideo(w, h, fps, br) ?: continue
            val surface = try { codec.createInputSurface().also { codec.start() } } catch (_: Exception) {
                try { codec.release() } catch (_: Exception) { }
                continue
            }
            val (capW, capH) = when {
                !s.portrait -> w to h
                s.fit -> h to (h * 9 / 16 / 2 * 2)
                else -> { val ch = minOf(h, 1440); (ch * 16 / 9 / 16 * 16) to ch }
            }
            val c = Compositor(w, h, capW, capH, fps, s.portrait && s.fit)
            val capSurface = c.start(surface)
            val vd = if (capSurface == null) null else try {
                mp.createVirtualDisplay("Casnt Live", capW, capH, resources.displayMetrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, capSurface, null, null)
            } catch (_: Exception) { null }
            if (vd == null) {
                c.release()
                try { codec.stop() } catch (_: Exception) { }
                try { codec.release() } catch (_: Exception) { }
                surface.release()
                return false
            }
            venc = codec; encSurface = surface; comp = c; display = vd
            outW = w; outH = h; outFps = fps; outBitrate = br
            LiveState.outLabel = "${minOf(w, h)}p$fps"
            painter = OverlayPainter(w, h, c.bandTop, c.bandBottom, s.portrait && s.fit)
            Thread({ drainVideo(codec) }, "casnt-live-video").start()
            return true
        }
        return false
    }

    private fun bytesOf(b: java.nio.ByteBuffer?): ByteArray? {
        b ?: return null
        val d = b.duplicate()
        d.position(0)
        return ByteArray(d.remaining()).also { d.get(it) }
    }

    private fun takeConfig(annexB: ByteArray) {
        var s: ByteArray? = null
        var p: ByteArray? = null
        for (n in H264.nals(annexB)) when (H264.type(n)) { 7 -> s = n; 8 -> p = n }
        val ns = s ?: return
        val np = p ?: return
        if (ns.contentEquals(sps) && np.contentEquals(pps)) return
        sps = ns; pps = np
        publishers().forEach { it.setVideoConfig(ns, np) }
    }

    private fun drainVideo(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val idx = try { codec.dequeueOutputBuffer(info, 20_000) } catch (_: Exception) { break }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = try { codec.outputFormat } catch (_: Exception) { null }
                if (f != null) {
                    clips?.videoFormat = f
                    val c0 = bytesOf(f.getByteBuffer("csd-0"))
                    val c1 = bytesOf(f.getByteBuffer("csd-1"))
                    if (c0 != null && c1 != null) takeConfig(c0 + c1)
                }
                continue
            }
            if (idx < 0) continue
            val buf = try { codec.getOutputBuffer(idx) } catch (_: Exception) { null }
            if (buf != null && info.size > 0) {
                val bytes = ByteArray(info.size)
                buf.position(info.offset); buf.get(bytes, 0, info.size)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) takeConfig(bytes)
                else {
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    if (key) takeConfig(bytes)
                    for (d in dests) d.publisher?.sendVideo(bytes, info.presentationTimeUs, key)
                    clips?.add(true, bytes, info.presentationTimeUs, key)
                    recorder?.write(true, bytes, info.presentationTimeUs, key)
                }
            }
            try { codec.releaseOutputBuffer(idx, false) } catch (_: Exception) { break }
        }
    }

    private fun requestKeyFrame() {
        try { venc?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Exception) { }
    }

    private fun setBitrate(bps: Int) {
        try { venc?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) }) } catch (_: Exception) { }
        LiveState.bitrateNow = bps
    }

    // ================================================================ audio
    private fun startAudio(mp: MediaProjection, allowed: Boolean) {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48_000, 2).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 160_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val codec = try {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also { it.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); it.start() }
        } catch (_: Exception) { null } ?: return
        aenc = codec
        Thread({ drainAudio(codec) }, "casnt-live-aac").start()

        val gameRing = ShortRing(48_000 * 2)
        val micRing = ShortRing(48_000)
        var haveGame = false
        var haveMic = false
        if (allowed) {
            try {
                val cfg = AudioPlaybackCaptureConfiguration.Builder(mp)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME).addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48_000).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
                val min = AudioRecord.getMinBufferSize(48_000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                @Suppress("MissingPermission")
                val rec = AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(maxOf(min, 3840 * 6)).setAudioPlaybackCaptureConfig(cfg).build()
                haveGame = recorder(rec, gameRing, 1920, "casnt-live-game")
            } catch (_: Exception) { }
            try {
                val min = AudioRecord.getMinBufferSize(48_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                @Suppress("MissingPermission")
                val rec = AudioRecord(MediaRecorder.AudioSource.MIC, 48_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 1920 * 6))
                haveMic = recorder(rec, micRing, 960, "casnt-live-mic")
            } catch (_: Exception) { }
        }
        if (!allowed) LiveState.note = "Mic permission is off, so the stream has no game or mic sound."

        Thread({
            val frames = 960
            val game = ShortArray(frames * 2)
            val mic = ShortArray(frames)
            val out = ShortArray(frames * 2)
            var next = System.nanoTime()
            var startUs = -1L
            var samples = 0L
            var talkUntil = 0L
            while (running) {
                next += 20_000_000L
                val wait = next - System.nanoTime()
                if (wait > 0) try { Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt()) } catch (_: InterruptedException) { break }
                else if (wait < -200_000_000L) next = System.nanoTime()
                if (haveGame) gameRing.read(game, frames * 2, 1920 * 2) else java.util.Arrays.fill(game, 0)
                if (haveMic) micRing.read(mic, frames, 1920) else java.util.Arrays.fill(mic, 0)
                val gg = if (LiveState.game) 1f else 0f
                val mg = if (LiveState.mic) prefs.liveMicVolume / 100f else 0f
                var energy = 0.0
                for (i in 0 until frames) {
                    val mv = mic[i] * mg
                    energy += mv * mv
                    out[i * 2] = (game[i * 2] * gg + mv).toInt().coerceIn(-32768, 32767).toShort()
                    out[i * 2 + 1] = (game[i * 2 + 1] * gg + mv).toInt().coerceIn(-32768, 32767).toShort()
                }
                fx.mix(out, frames)
                // PNGTuber: talking while the mic is loud enough (with a short hold)
                val rms = Math.sqrt(energy / frames)
                val nowMs = System.currentTimeMillis()
                if (rms > 900) talkUntil = nowMs + 250
                comp?.talking = nowMs < talkUntil
                val nowUs = System.nanoTime() / 1000
                if (startUs < 0) startUs = nowUs - 20_000L
                var pts = startUs + samples * 1_000_000L / 48_000
                if (Math.abs(pts - (nowUs - 20_000L)) > 250_000L) { startUs = nowUs - 20_000L - samples * 1_000_000L / 48_000; pts = nowUs - 20_000L }
                samples += frames
                feed(codec, out, frames * 2, pts)
            }
        }, "casnt-live-mixer").start()
    }

    private fun recorder(rec: AudioRecord, ring: ShortRing, chunk: Int, name: String): Boolean {
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return false }
        Thread({
            val b = ShortArray(chunk)
            try {
                rec.startRecording()
                while (running) {
                    val n = rec.read(b, 0, chunk)
                    if (n > 0) ring.write(b, n) else if (n < 0) break
                }
            } catch (_: Exception) {
            } finally {
                try { rec.stop() } catch (_: Exception) { }
                rec.release()
            }
        }, name).start()
        return true
    }

    private fun feed(codec: MediaCodec, pcm: ShortArray, count: Int, pts: Long) {
        var off = 0
        while (off < count && running) {
            val idx = try { codec.dequeueInputBuffer(10_000) } catch (_: Exception) { return }
            if (idx < 0) return
            val buf = try { codec.getInputBuffer(idx) } catch (_: Exception) { null } ?: return
            buf.clear()
            val n = minOf(count - off, buf.capacity() / 4 * 2)
            buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm, off, n)
            val p = pts + (off / 2) * 1_000_000L / 48_000
            try { codec.queueInputBuffer(idx, 0, n * 2, p, 0) } catch (_: Exception) { return }
            off += n
        }
    }

    private fun drainAudio(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running) {
            val idx = try { codec.dequeueOutputBuffer(info, 20_000) } catch (_: Exception) { break }
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = try { codec.outputFormat } catch (_: Exception) { null }
                if (f != null) {
                    clips?.audioFormat = f
                    bytesOf(f.getByteBuffer("csd-0"))?.let { if (asc == null) { asc = it; publishers().forEach { p -> p.setAudioConfig(it) } } }
                }
                continue
            }
            if (idx < 0) continue
            val buf = try { codec.getOutputBuffer(idx) } catch (_: Exception) { null }
            if (buf != null && info.size > 0) {
                val bytes = ByteArray(info.size)
                buf.position(info.offset); buf.get(bytes, 0, info.size)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) { asc = bytes; publishers().forEach { it.setAudioConfig(bytes) } }
                else {
                    for (d in dests) d.publisher?.sendAudio(bytes, info.presentationTimeUs)
                    clips?.add(false, bytes, info.presentationTimeUs, false)
                    recorder?.write(false, bytes, info.presentationTimeUs, false)
                }
            }
            try { codec.releaseOutputBuffer(idx, false) } catch (_: Exception) { break }
        }
    }

    fun setAudio(game: Boolean, mic: Boolean) {
        LiveState.game = game
        LiveState.mic = mic
        LiveState.changed()
    }

    // ================================================================ commands (Casnt, phone, PC)
    fun command(what: String, value: String) {
        main.post {
            if (!running) return@post
            when (what) {
                "clip" -> clip()
                "mic" -> setAudio(LiveState.game, !LiveState.mic)
                "game" -> setAudio(!LiveState.game, LiveState.mic)
                "tts" -> setTts(!LiveState.tts)
                "end" -> stopLive(null)
                "scene" -> setScene(value)
                "say" -> sendChat(value)
                "countdown" -> startCountdown()
                "rec" -> toggleRecording()
            }
        }
    }

    private fun toggleRecording() {
        val r = recorder
        if (r != null) {
            recorder = null
            LiveState.recording = false
            Thread({
                val secs = r.stop()
                LiveState.clipNote = "⏺ Saved a ${secs / 60}:${String.format("%02d", secs % 60)} recording to Movies/Casnt Recordings"
                LiveState.changed()
                notifyStatus()
            }, "casnt-rec-stop").start()
            return
        }
        val vf = clips?.videoFormat
        if (vf == null) { LiveState.clipNote = "Recording can start in a second, try again"; LiveState.changed(); return }
        val nr = StreamRecorder(applicationContext, vf, clips?.audioFormat)
        if (nr.start()) {
            recorder = nr
            requestKeyFrame()
            LiveState.recording = true
            LiveState.clipNote = "⏺ Recording to Movies/Casnt Recordings"
        } else LiveState.clipNote = "Couldn't start recording"
        LiveState.changed()
        notifyStatus()
    }

    fun setScene(id: String) {
        val s = LiveState.scenes.firstOrNull { it.id == id } ?: return
        LiveState.scene = id
        comp?.showGame = s.showGame
        if (s.muteMic) {
            if (micBeforeScene == null) micBeforeScene = LiveState.mic
            LiveState.mic = false
        } else micBeforeScene?.let { LiveState.mic = it; micBeforeScene = null }
        if (s.countdown && LiveState.countdownEndsAt < System.currentTimeMillis()) startCountdown()
        overlayDirty = true
        LiveState.changed()
    }

    fun scenesChanged() {
        LiveState.scenes = Scene.listFrom(prefs.str("scenes"))
        if (LiveState.scenes.none { it.id == LiveState.scene }) setScene("game") else setScene(LiveState.scene)
    }

    fun startCountdown() {
        LiveState.countdownEndsAt = System.currentTimeMillis() + prefs.overlay.countdownMinutes.coerceIn(1, 120) * 60_000L
        overlayDirty = true
        LiveState.changed()
    }

    fun resetCountdown() { LiveState.countdownEndsAt = 0L; overlayDirty = true; LiveState.changed() }

    // ================================================================ chat, TTS, alerts, polls
    private fun startChat() {
        val seen = HashSet<String>()
        for ((i, d) in setup.dests.withIndex()) {
            val key = d.platform + ":" + d.chat.lowercase()
            if (!seen.add(key)) continue
            val src = LiveChat.create(prefs, d.platform, d.chat, { m -> onChat(m) }, { st -> LiveState.chatStatus = st; LiveState.changed() },
                { v -> synchronized(viewerCounts) { viewerCounts[i] = v }; updateViewers() }) ?: continue
            chats.add(src)
            src.start()
        }
        if (chats.isEmpty()) LiveState.chatStatus = "No chat picked"
        LiveState.canSend = chats.any { it is TwitchChat && it.canSend }
        val tw = Twitch(prefs)
        val twIdx = setup.dests.indexOfFirst { it.platform == "twitch" }
        if (tw.loggedIn && twIdx >= 0) {
            Thread({ tw.followLoop({ name -> onChat(ChatMsg("twitch", name, "followed!", ChatColors.forName(name), "follow")) }, { !running },
                { st -> LiveState.chatStatus = st; LiveState.changed() }) }, "casnt-twitch-follows").start()
            Thread({
                while (running) {
                    val v = try { tw.viewers() } catch (_: Exception) { -1 }
                    if (v >= 0) { synchronized(viewerCounts) { viewerCounts[twIdx] = v }; updateViewers() }
                    try { Thread.sleep(60_000) } catch (_: InterruptedException) { break }
                }
            }, "casnt-twitch-viewers").start()
        }
    }

    private fun updateViewers() {
        LiveState.viewers = synchronized(viewerCounts) { if (viewerCounts.isEmpty()) -1 else viewerCounts.values.filter { it >= 0 }.sum() }
        overlayDirty = true
        LiveState.changed()
    }

    /** Sends a message to Twitch chat (needs the Twitch login). */
    fun sendChat(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val tc = chats.filterIsInstance<TwitchChat>().firstOrNull { it.canSend } ?: return false
        Thread({
            if (tc.send(t)) onChat(ChatMsg("twitch", Twitch(prefs).login.ifEmpty { "You" }, t, 0xFFFFE27A.toInt()))
        }, "casnt-chat-send").start()
        return true
    }

    private fun twitchSend(text: String) {
        val tc = chats.filterIsInstance<TwitchChat>().firstOrNull { it.canSend } ?: return
        Thread({ tc.send(text) }, "casnt-chat-send").start()
    }

    private fun onChat(m: ChatMsg) {
        synchronized(LiveState.chat) {
            LiveState.chat.addLast(m)
            while (LiveState.chat.size > 80) LiveState.chat.removeFirst()
        }
        PhoneHub.chat(m)
        if (pcUp) pc?.send(JSONObject().put("t", "live_chat").put("m", PhoneHub.chatJson(m)))
        val cfg = prefs.overlay
        if (m.isEvent) {
            synchronized(events) { events.addLast(m); while (events.size > 12) events.removeFirst() }
            if (m.kind == "gift" || m.kind == "superchat") leaderboard.add(m.name, m.amount)
            if (cfg.alertsOn) synchronized(alertQueue) { if (alertQueue.size < 20) alertQueue.addLast(m) }
            else alertSound(m.kind)
            if (cfg.goalOn && cfg.counts(m.kind)) prefs.goalCount = prefs.goalCount + 1
            if (prefs.flag("viewerTts", false) && (m.kind == "gift" || m.kind == "superchat" || m.kind == "sub" || m.kind == "raid")) {
                filter.forSpeech("${m.name} ${m.text}", true, true)?.let { line -> speaker?.clip(line.take(200)) { pcm -> pcm?.let { fx.play(it, 1f, queueIt = true) } } }
            }
            autoClipFor(m)
        } else {
            LiveState.poll?.let { if (it.vote(m.name, m.text)) overlayDirty = true }
            if (cfg.commandsOn) commands.match(m.text)?.let { (cmd, reply) ->
                command = cmd to reply
                commandUntil = System.currentTimeMillis() + 8000
                if (m.source == "twitch") twitchSend(reply)
            }
            if (prefs.chatDing) {
                val now = System.currentTimeMillis()
                if (now - lastDing > 1500) { lastDing = now; Sfx.blip(1046) }
            }
            if (prefs.flag("autoClip", true) && prefs.flag("autoClipHype", true) && hype.chat()) scheduleAutoClip("chat went wild")
        }
        if (LiveState.tts && (m.isEvent || !prefs.flag("ttsAlertsOnly", false))) {
            val raw = if (m.isEvent) "${m.name} ${m.text}" else m.text
            filter.forSpeech(raw, prefs.flag("ttsSkipLinks", true), prefs.flag("ttsSkipSpam", true))?.let { line ->
                speaker?.say((if (m.isEvent) line else "${m.name} says $line").take(200))
            }
        }
        overlayDirty = true
        LiveState.changed()
    }

    private fun alertSound(kind: String) {
        if (!prefs.flag("soundsOn", true)) return
        val key = when (kind) { "follow" -> "follow"; "sub", "member" -> "sub"; "raid" -> "raid"; "superchat" -> "superchat"; else -> "gift" }
        val choice = prefs.str("snd_$key", defaultSound(key))
        val vol = prefs.num("alertVolume", 80) / 100f
        Thread({
            val pcm = if (choice.startsWith("file:")) synchronized(soundCache) { soundCache.getOrPut(choice) { Sounds.decode(applicationContext, Uri.parse(choice.removePrefix("file:"))) } }
                else Sounds.builtIn(choice)
            pcm?.let { fx.play(it, vol) }
        }, "casnt-alert-sound").start()
    }

    private fun autoClipFor(m: ChatMsg) {
        if (!prefs.flag("autoClip", true)) return
        val big = when (m.kind) {
            "raid" -> prefs.flag("autoClipRaid", true)
            "gift" -> prefs.flag("autoClipGift", true) && m.amount >= 100
            "superchat" -> prefs.flag("autoClipGift", true) && m.amount >= 5
            else -> false
        }
        if (big) scheduleAutoClip(if (m.kind == "raid") "a raid" else "a big gift")
    }

    private fun scheduleAutoClip(why: String) {
        val now = System.currentTimeMillis()
        if (now - autoClipAt < 30_000L) return
        autoClipAt = now
        main.postDelayed({ if (running) { LiveState.clipNote = "Auto-clip: $why"; clip() } }, 8000)
    }

    private fun startSpeaker() {
        if (speaker != null) return
        speaker = Speaker(applicationContext) { msg -> LiveState.note = msg; LiveState.changed() }.also { sp ->
            main.postDelayed({ sp.configure(prefs.str("ttsVoice"), prefs.num("ttsRate", 100) / 100f) }, 1500)
        }
    }

    fun setTts(on: Boolean) {
        LiveState.tts = on
        prefs.chatTts = on
        if (on) startSpeaker() else speaker?.stopTalking()
        LiveState.changed()
    }

    /** TTS voice/speed or blocked words changed. */
    fun ttsChanged() {
        filter = ChatFilter(prefs.str("ttsBlocked"))
        speaker?.configure(prefs.str("ttsVoice"), prefs.num("ttsRate", 100) / 100f)
        if (prefs.flag("viewerTts", false)) startSpeaker()
    }

    fun commandsChanged() { commands = Commands(Commands.parse(prefs.str("commands"))) }

    fun startPoll(q: String, options: List<String>, secs: Int) {
        if (q.isBlank() || options.size < 2) return
        LiveState.poll = Poll(q.trim(), options.take(5).map { it.trim() }, System.currentTimeMillis() + secs.coerceIn(15, 900) * 1000L)
        twitchSend("📊 POLL: $q — vote " + options.take(5).mapIndexed { i, o -> "${i + 1} = $o" }.joinToString(", "))
        overlayDirty = true
        LiveState.changed()
    }

    fun endPoll() {
        val p = LiveState.poll ?: return
        if (p.closed) return
        p.close()
        p.winner()?.let { w -> twitchSend("📊 Poll result: ${p.options[w]} (${p.counts[w]} votes)") }
        overlayDirty = true
        LiveState.changed()
    }

    fun clearPoll() { LiveState.poll = null; overlayDirty = true; LiveState.changed() }

    // ================================================================ cameras + PNGTuber
    /** A JPEG frame from the phone facecam. */
    fun facecamFrame(jpeg: ByteArray) {
        if (!running || !prefs.overlay.facecamOn) return
        val b = PhoneHub.decodeJpeg(jpeg) ?: return
        facecamAspect = b.width.toFloat() / maxOf(1, b.height)
        val first = System.currentTimeMillis() - facecamAt > 5000
        facecamAt = System.currentTimeMillis()
        val c = comp
        if (c != null) c.setLayerBitmap("facecam", b) else b.recycle()
        if (first) overlayDirty = true
    }

    fun facecamOn(on: Boolean) {
        if (!on) { facecamAt = 0L; comp?.removeLayer("facecam"); overlayDirty = true }
    }

    private fun loadBitmap(uri: String, max: Int): Bitmap? {
        if (uri.isEmpty()) return null
        return try {
            val u = Uri.parse(uri)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, opts) }
            var sample = 1
            while (maxOf(opts.outWidth, opts.outHeight) / (sample * 2) >= max) sample *= 2
            contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
        } catch (_: Exception) { null }
    }

    /** Loads the PNGTuber pictures and starts/stops the room cam to match the overlay settings. */
    private fun applyLayers() {
        val cfg = prefs.overlay
        val c = comp ?: return
        Thread({
            if (cfg.pngOn && cfg.pngIdle.isNotEmpty()) {
                val idle = loadBitmap(cfg.pngIdle, 512)
                val talk = loadBitmap(cfg.pngTalk.ifEmpty { cfg.pngIdle }, 512)
                if (idle != null) { pngAspect = idle.width.toFloat() / maxOf(1, idle.height); c.setLayerBitmap("pngtuber", idle) }
                if (talk != null) c.setLayerBitmap("pngtuber_talk", talk)
            } else { pngAspect = 0f; c.removeLayer("pngtuber"); c.removeLayer("pngtuber_talk") }
            overlayDirty = true
        }, "casnt-png").start()
        val wantRoom = cfg.roomOn && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (wantRoom && !roomOn) {
            roomOn = true
            startInForeground(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            Thread({
                val surface = c.cameraLayer("roomcam", RoomCam.W, RoomCam.H)
                if (surface != null && running) roomCam = RoomCam(applicationContext) { st -> LiveState.note = st; LiveState.changed() }.also { it.open(surface) }
            }, "casnt-roomcam-start").start()
        } else if (!wantRoom && roomOn) {
            roomOn = false
            roomCam?.close(); roomCam = null
            c.removeLayer("roomcam")
        }
    }

    // ================================================================ overlay
    /** Called when the overlay settings change while live. */
    fun overlayChanged() { LiveState.overlayVersion++; overlayDirty = true; main.post { if (running) applyLayers() } }

    /** Repaint now (e.g. while dragging an item). */
    fun repaint() { overlayDirty = true }

    private fun startOverlay() {
        Thread({
            var version = -1
            var cfg = prefs.overlay
            var logo: Bitmap? = null
            var logoUri = ""
            var sceneImg: Bitmap? = null
            var sceneImgUri = ""
            var lastSecond = -1L
            var lastSlow = 0L
            var lastSelected: String? = null
            while (running) {
                if (version != LiveState.overlayVersion) {
                    version = LiveState.overlayVersion
                    cfg = prefs.overlay
                    if (cfg.logoUri != logoUri) { logoUri = cfg.logoUri; logo = loadBitmap(logoUri, 512) }
                    overlayDirty = true
                }
                val now = System.currentTimeMillis()
                if (alert != null && now > alertUntil) { alert = null; overlayDirty = true }
                if (alert == null) synchronized(alertQueue) { alertQueue.removeFirstOrNull() }?.let {
                    alert = it; alertUntil = now + 5500; overlayDirty = true; alertSound(it.kind)
                }
                if (command != null && now > commandUntil) { command = null; overlayDirty = true }
                LiveState.poll?.let { p -> if (!p.closed && now > p.endsAt) main.post { endPoll() } }
                val scene = LiveState.scenes.firstOrNull { it.id == LiveState.scene }
                if (scene != null && !scene.showGame && scene.imageUri != sceneImgUri) { sceneImgUri = scene.imageUri; sceneImg = loadBitmap(sceneImgUri, 1920) }
                val live = LiveState.status == "live" || LiveState.status == "reconnecting"
                val sec = if (LiveState.startedAt > 0) (now - LiveState.startedAt) / 1000 else -1
                val ticking = cfg.timerOn || (LiveState.countdownEndsAt > now - 2000)
                if (ticking && sec != lastSecond) { lastSecond = sec; overlayDirty = true }
                if (now - lastSlow > 3000) {
                    lastSlow = now
                    overlayDirty = true
                    if (cfg.nowPlayingOn) LiveState.nowPlaying = NowPlayingListener.current(applicationContext).ifEmpty { pcNowPlaying }
                }
                if (LiveState.selected != lastSelected) { lastSelected = LiveState.selected; overlayDirty = true }
                val pt = painter
                val c = comp
                if (overlayDirty && pt != null && c != null) {
                    overlayDirty = false
                    val layers = HashMap<String, Float>()
                    if (cfg.roomOn && roomOn) layers["roomcam"] = 4f / 3f
                    if (cfg.facecamOn && now - facecamAt < 5000) layers["facecam"] = facecamAspect
                    if (cfg.pngOn && pngAspect > 0f) layers["pngtuber"] = pngAspect
                    val frame = OverlayFrame(cfg, scene, if (scene?.showGame == false) sceneImg else null, logo, live, setup.test,
                        if (LiveState.startedAt > 0) now - LiveState.startedAt else 0, LiveState.chatSnapshot(), alert, prefs.goalCount,
                        LiveState.viewers, synchronized(events) { events.toList() }, leaderboard.top(3), LiveState.poll,
                        LiveState.countdownEndsAt, LiveState.nowPlaying, command, layers, LiveState.selected)
                    try {
                        c.setOverlay(pt.paint(frame), pt.lock)
                        c.setLayerRects(pt.rects.filterKeys { it in layers })
                    } catch (_: Exception) { }
                }
                try { Thread.sleep(150) } catch (_: InterruptedException) { break }
            }
        }, "casnt-live-overlay").start()
    }

    /** Where each overlay item was drawn (stream pixels), for dragging. */
    fun overlayRects(): Map<String, android.graphics.RectF> = painter?.rects ?: emptyMap()
    fun outSize() = outW to outH

    fun setPreview(surface: Surface?) { comp?.setPreview(surface) }
    fun clearPreview() { comp?.clearPreviewNow() }

    // ================================================================ PC dashboard
    private fun startPcLink() {
        val pcs = try { prefs.pcs() } catch (_: Exception) { emptyList() }
        val target = pcs.firstOrNull { it.pcId == prefs.lastPcId } ?: pcs.firstOrNull() ?: return
        Thread({
            while (running) {
                var down = false
                val p = Panel(prefs, { m -> onPcMsg(m) }, { down = true })
                val r = try { p.open(target) } catch (_: Exception) { Connector.Result.NotFound }
                if (r is Connector.Result.Ok) {
                    pc = p; pcUp = true
                    p.send(JSONObject().put("t", "live_hello"))
                    while (running && !down) {
                        p.send(JSONObject().put("t", "live_state").put("state", PhoneHub.stateJson()))
                        try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                    }
                    pcUp = false
                    if (pc === p) pc = null
                    if (running) p.close()
                }
                if (!running) break
                try { Thread.sleep(15_000) } catch (_: InterruptedException) { break }
            }
        }, "casnt-live-pc").start()
    }

    private fun onPcMsg(m: JSONObject) {
        when (m.optString("t")) {
            "live_cmd" -> command(m.optString("do"), m.optString("value"))
            "live_nowplaying" -> {
                val t = m.optString("title"); val a = m.optString("artist")
                pcNowPlaying = if (t.isEmpty()) "" else if (a.isEmpty()) t else "$t — $a"
            }
        }
    }

    // ================================================================ stats, auto quality, clips
    private fun startStats() {
        Thread({
            val lastBytes = HashMap<RtmpPublisher, Long>()
            var lastFrames = 0L
            var lastDropped = 0L
            var calm = 0
            var tick = 0
            while (running) {
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                val pubs = publishers().filter { it.connected }
                var kb = 0L
                for (p in pubs) { val b = p.bytesSent.get(); kb += b - (lastBytes[p] ?: b); lastBytes[p] = b }
                LiveState.kbps = (kb * 8 / 1000 / maxOf(1, pubs.size)).toInt()
                val f = comp?.framesOut ?: 0L
                LiveState.fps = (f - lastFrames).toInt()
                lastFrames = f
                val dropped = publishers().sumOf { it.congestionDrops.get() }
                LiveState.dropped = dropped
                // Auto quality: lower the bitrate when the Wi-Fi can't keep up, raise it again when it can
                if (setup.autoQuality && pubs.isNotEmpty()) {
                    val now = LiveState.bitrateNow.coerceAtLeast(1)
                    val backlogSec = pubs.maxOf { it.backlogBytes } * 8.0 / now
                    if (backlogSec > 0.8 || dropped > lastDropped) {
                        val nb = maxOf(1_000_000, maxOf(outBitrate * 3 / 10, (now * 0.75).toInt()))
                        if (nb < now) { setBitrate(nb); LiveState.note = "Wi-Fi is struggling: quality lowered to ${String.format("%.1f", nb / 1e6)} Mbps" }
                        calm = 0
                    } else if (backlogSec < 0.15) {
                        if (++calm >= 8 && now < outBitrate) {
                            setBitrate(minOf(outBitrate, (now * 1.15).toInt()))
                            if (LiveState.bitrateNow >= outBitrate) LiveState.note = ""
                            calm = 0
                        }
                    } else calm = 0
                }
                lastDropped = dropped
                if (tick++ % 10 == 0) {
                    val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                    LiveState.battery = try { bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) } catch (_: Exception) { -1 }
                }
                LiveState.changed()
            }
        }, "casnt-live-stats").start()
    }

    fun clip() {
        val c = clips
        if (!running || c == null) { if (!running) stopSelf(); return }
        LiveState.clipNote = "Saving clip…"
        LiveState.changed()
        c.save(applicationContext) { msg ->
            LiveState.clipNote = msg
            LiveState.changed()
            PhoneHub.note(msg)
            main.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show() }
        }
    }

    // ================================================================ lifecycle
    @Synchronized
    fun stopLive(reason: String?) {
        if (!running && projection == null) { stopSelf(); return }
        val wasLive = LiveState.startedAt > 0
        val secs = if (wasLive) (System.currentTimeMillis() - LiveState.startedAt) / 1000 else 0
        running = false
        if (current === this) current = null
        dests.forEach { it.close() }
        dests.clear()
        chats.forEach { it.stop() }
        chats.clear()
        speaker?.shutdown(); speaker = null
        recorder?.let { r -> recorder = null; Thread({ r.stop() }, "casnt-rec-stop").start() }
        roomCam?.close(); roomCam = null; roomOn = false
        val link = pc
        pc = null; pcUp = false
        if (link != null) Thread({ try { link.send(JSONObject().put("t", "live_bye")) } catch (_: Exception) { }; Thread.sleep(300); link.close() }, "casnt-pc-bye").start()
        try { display?.release() } catch (_: Exception) { }
        display = null
        comp?.release(); comp = null
        try { venc?.stop() } catch (_: Exception) { }
        try { venc?.release() } catch (_: Exception) { }
        venc = null
        try { encSurface?.release() } catch (_: Exception) { }
        encSurface = null
        try { aenc?.stop() } catch (_: Exception) { }
        try { aenc?.release() } catch (_: Exception) { }
        aenc = null
        val mp = projection
        projection = null
        try { mp?.stop() } catch (_: Exception) { }
        LiveState.running = false
        LiveState.status = "off"
        LiveState.recording = false
        LiveState.dests = emptyList()
        LiveState.selected = null
        LiveState.note = reason ?: if (wasLive) "Stream ended after ${String.format("%d:%02d", secs / 60, secs % 60)}." else ""
        LiveState.changed()
        PhoneHub.maybeStop()
        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running) stopLive(null)
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val stop = PendingIntent.getService(this, 11, Intent(this, LiveService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val clip = PendingIntent.getService(this, 12, Intent(this, LiveService::class.java).setAction(ACTION_CLIP), PendingIntent.FLAG_IMMUTABLE)
        val rec = PendingIntent.getService(this, 14, Intent(this, LiveService::class.java).setAction(ACTION_REC), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 13, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val where = LiveState.dests.joinToString(" + ") { it.first }.ifEmpty { if (::setup.isInitialized) LiveDefaults.name(setup.platform) else "Go Live" }
        val text = when (LiveState.status) {
            "live" -> "LIVE on $where"
            "test" -> "Test stream (not live)"
            "reconnecting" -> "Reconnecting to $where…"
            else -> "Connecting to $where…"
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Casnt Go Live")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "✂ Clip", clip).build())
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, if (LiveState.recording) "⏹ Stop rec" else "⏺ Record", rec).build())
            .addAction(Notification.Action.Builder(null as android.graphics.drawable.Icon?, "End stream", stop).build())
            .setOngoing(true)
            .build()
    }

    private fun notifyStatus() {
        if (!running) return
        try { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification()) } catch (_: Exception) { }
    }

    private fun startInForeground(withMic: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Go Live", NotificationManager.IMPORTANCE_LOW))
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (withMic && Build.VERSION.SDK_INT >= 30) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (roomOn && Build.VERSION.SDK_INT >= 30 && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        try { startForeground(NOTIFICATION_ID, buildNotification(), types) } catch (_: Exception) {
            startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        }
    }

    companion object {
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val ACTION_STOP = "com.calmchasm.casnt.LIVE_STOP"
        const val ACTION_CLIP = "com.calmchasm.casnt.LIVE_CLIP"
        const val ACTION_REC = "com.calmchasm.casnt.LIVE_REC"
        private const val CHANNEL = "casnt_live"
        private const val NOTIFICATION_ID = 8

        @Volatile var current: LiveService? = null

        fun defaultSound(key: String) = when (key) { "follow" -> "chime"; "sub" -> "fanfare"; "raid" -> "whoosh"; "superchat" -> "fanfare"; else -> "coins" }
    }
}
