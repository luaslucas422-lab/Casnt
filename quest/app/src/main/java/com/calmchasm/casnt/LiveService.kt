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
import android.speech.tts.TextToSpeech
import android.view.Surface
import android.widget.Toast
import java.nio.ByteOrder

/** One Go Live setup, read from Prefs when the user presses Go Live (or Test). */
data class LiveSetup(
    val platform: String, val server: String, val key: String, val chat: String,
    val outW: Int, val outH: Int, val fps: Int, val bitrate: Int,
    val portrait: Boolean, val fit: Boolean, val test: Boolean, val share: String,
) {
    val quality get() = "${minOf(outW, outH)}p$fps"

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

        fun from(prefs: Prefs, test: Boolean): LiveSetup {
            val p = prefs.livePlatform
            val q = quality(prefs.liveQuality)
            val portrait = prefs.liveLayout == "portrait"
            return LiveSetup(p, prefs.liveServer(p), prefs.liveKey(p), prefs.liveChat(p),
                if (portrait) q[1] else q[0], if (portrait) q[0] else q[1], q[2], bitrate(prefs),
                portrait, prefs.livePortrait == "fit", test, prefs.liveShare)
        }
    }
}

/** What the Go Live screens show. Listeners are called on the main thread. */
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
    @Volatile var overlayVersion = 0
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
            if (n < buf.size) n++ else r = (r + 1) % buf.size // full: drop the oldest
        }
    }

    /** Reads up to [len] samples into [dst] (the rest is silence) and drops any big backlog. */
    @Synchronized fun read(dst: ShortArray, len: Int, keep: Int) {
        while (n > len + keep) { r = (r + 1) % buf.size; n-- } // stay close to "now"
        val got = minOf(len, n)
        for (i in 0 until got) { dst[i] = buf[r]; r = (r + 1) % buf.size }
        n -= got
        for (i in got until len) dst[i] = 0
    }
}

/**
 * Go Live: captures the Quest view + game audio + mic, draws overlays, encodes H.264 + AAC and
 * streams it over RTMP to Twitch / YouTube / TikTok / any server. No PC needed.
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
    @Volatile private var publisher: RtmpPublisher? = null
    private var target: RtmpTarget? = null
    @Volatile private var sps: ByteArray? = null
    @Volatile private var pps: ByteArray? = null
    @Volatile private var asc: ByteArray? = null
    private var clips: ClipBuffer? = null
    private var chat: ChatSource? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var ttsN = 0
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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopLive(null); return START_NOT_STICKY }
            ACTION_CLIP -> { clip(); return START_NOT_STICKY }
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
        LiveState.note = ""
        LiveState.clipNote = ""
        LiveState.chatStatus = ""
        LiveState.startedAt = 0L
        LiveState.kbps = 0; LiveState.fps = 0; LiveState.dropped = 0
        LiveState.game = prefs.liveGame
        LiveState.mic = prefs.liveMic
        LiveState.tts = prefs.chatTts
        synchronized(LiveState.chat) { LiveState.chat.clear() }
        LiveState.changed()

        clips = ClipBuffer(prefs.clipSeconds, setup.bitrate + 160_000)
        if (!startVideo(mp)) { stopLive("This Quest couldn't start the stream encoder"); return START_NOT_STICKY }
        startAudio(mp, micAllowed)
        startChat()
        if (LiveState.tts) startTts()
        startOverlay()
        startStats()

        if (setup.test) {
            LiveState.status = "test"
            LiveState.startedAt = System.currentTimeMillis()
        } else {
            target = RtmpTarget.parse(setup.server, setup.key)
            if (target == null) { stopLive("That server URL doesn't look right. It should start with rtmp:// or rtmps://"); return START_NOT_STICKY }
            startConnecting()
        }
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
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2) // Twitch and YouTube want a key frame every 2 s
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
            } catch (_: Exception) {
                try { codec.release() } catch (_: Exception) { }
            }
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
            // what the capture draws at (16:9); portrait Zoom captures bigger so the crop stays sharp
            val (capW, capH) = when {
                !s.portrait -> w to h
                s.fit -> h to (h * 9 / 16 / 2 * 2)
                else -> { val ch = minOf(h, 1440); (ch * 16 / 9 / 16 * 16) to ch }
            }
            val c = Compositor(w, h, capW, capH, fps, s.portrait && s.fit)
            val capSurface = c.start(surface)
            if (capSurface == null) {
                c.release()
                try { codec.stop() } catch (_: Exception) { }
                try { codec.release() } catch (_: Exception) { }
                surface.release()
                return false
            }
            val vd = try {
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
        publisher?.setVideoConfig(ns, np)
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
                    if (key) takeConfig(bytes) // some encoders repeat SPS/PPS on key frames
                    publisher?.sendVideo(bytes, info.presentationTimeUs, key)
                    clips?.add(true, bytes, info.presentationTimeUs, key)
                }
            }
            try { codec.releaseOutputBuffer(idx, false) } catch (_: Exception) { break }
        }
    }

    private fun requestKeyFrame() {
        try { venc?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Exception) { }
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
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48_000)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
                val min = AudioRecord.getMinBufferSize(48_000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                @Suppress("MissingPermission")
                val rec = AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(maxOf(min, 3840 * 6))
                    .setAudioPlaybackCaptureConfig(cfg).build()
                haveGame = recorder(rec, gameRing, 1920, "casnt-live-game")
            } catch (_: Exception) { }
            try {
                val min = AudioRecord.getMinBufferSize(48_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                @Suppress("MissingPermission")
                val rec = AudioRecord(MediaRecorder.AudioSource.MIC, 48_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 1920 * 6))
                haveMic = recorder(rec, micRing, 960, "casnt-live-mic")
            } catch (_: Exception) { }
        }
        if (!allowed) LiveState.note = "Mic permission is off, so the stream has no sound."

        // The mixer runs on its own 20 ms clock, so the stream always has audio (YouTube needs it).
        Thread({
            val frames = 960
            val game = ShortArray(frames * 2)
            val mic = ShortArray(frames)
            val out = ShortArray(frames * 2)
            var next = System.nanoTime()
            var startUs = -1L
            var samples = 0L
            while (running) {
                next += 20_000_000L
                val wait = next - System.nanoTime()
                if (wait > 0) try { Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt()) } catch (_: InterruptedException) { break }
                else if (wait < -200_000_000L) next = System.nanoTime() // fell way behind: catch up
                if (haveGame) gameRing.read(game, frames * 2, 1920 * 2) else java.util.Arrays.fill(game, 0)
                if (haveMic) micRing.read(mic, frames, 1920) else java.util.Arrays.fill(mic, 0)
                val gg = if (LiveState.game) 1f else 0f
                val mg = if (LiveState.mic) prefs.liveMicVolume / 100f else 0f
                for (i in 0 until frames) {
                    val m = mic[i] * mg
                    out[i * 2] = (game[i * 2] * gg + m).toInt().coerceIn(-32768, 32767).toShort()
                    out[i * 2 + 1] = (game[i * 2 + 1] * gg + m).toInt().coerceIn(-32768, 32767).toShort()
                }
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
            if (idx < 0) return // encoder busy: skip this bit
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
                    bytesOf(f.getByteBuffer("csd-0"))?.let { if (asc == null) { asc = it; publisher?.setAudioConfig(it) } }
                }
                continue
            }
            if (idx < 0) continue
            val buf = try { codec.getOutputBuffer(idx) } catch (_: Exception) { null }
            if (buf != null && info.size > 0) {
                val bytes = ByteArray(info.size)
                buf.position(info.offset); buf.get(bytes, 0, info.size)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) { asc = bytes; publisher?.setAudioConfig(bytes) }
                else {
                    publisher?.sendAudio(bytes, info.presentationTimeUs)
                    clips?.add(false, bytes, info.presentationTimeUs, false)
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

    // ================================================================ RTMP
    private fun startConnecting() {
        val t = target ?: return
        Thread({
            val until = System.currentTimeMillis() + 4000
            while (running && (sps == null || asc == null) && System.currentTimeMillis() < until) Thread.sleep(50)
            var ever = false
            var attempt = 0
            while (running) {
                val cur = publisher
                if (cur != null && cur.connected) { try { Thread.sleep(300) } catch (_: InterruptedException) { break }; continue }
                LiveState.status = if (ever) "reconnecting" else "connecting"
                LiveState.changed(); notifyStatus()
                val p = RtmpPublisher(t)
                p.setMeta(outW, outH, outFps, outBitrate, 160_000)
                val s = sps; val pp = pps
                if (s != null && pp != null) p.setVideoConfig(s, pp)
                asc?.let { p.setAudioConfig(it) }
                p.onNeedKeyFrame = { requestKeyFrame() }
                p.onDropped = { reason -> LiveState.note = reason; LiveState.changed() }
                val err = p.connect()
                if (!running) { p.close(); break }
                if (err == null) {
                    publisher = p
                    ever = true; attempt = 0
                    if (LiveState.startedAt == 0L) LiveState.startedAt = System.currentTimeMillis()
                    LiveState.status = "live"
                    LiveState.note = ""
                    requestKeyFrame()
                    overlayDirty = true
                    LiveState.changed(); notifyStatus()
                    continue
                }
                attempt++
                LiveState.note = err
                LiveState.changed()
                val refused = err.contains("refused", true)
                if (!ever && ((refused && attempt >= 2) || attempt >= 4)) { main.post { stopLive(err) }; break }
                try { Thread.sleep(minOf(10_000L, 2000L * attempt)) } catch (_: InterruptedException) { break }
            }
        }, "casnt-live-connect").start()
    }

    // ================================================================ chat, TTS, alerts
    private fun startChat() {
        val src = LiveChat.create(prefs, setup.platform, setup.chat, { m -> onChat(m) }, { st -> LiveState.chatStatus = st; LiveState.changed() })
        chat = src
        if (src == null) LiveState.chatStatus = "No chat picked" else src.start()
    }

    private fun onChat(m: ChatMsg) {
        synchronized(LiveState.chat) {
            LiveState.chat.addLast(m)
            while (LiveState.chat.size > 60) LiveState.chat.removeFirst()
        }
        val cfg = prefs.overlay
        if (m.isEvent) {
            if (cfg.alertsOn) synchronized(alertQueue) { if (alertQueue.size < 20) alertQueue.addLast(m) }
            if (cfg.goalOn && cfg.counts(m.kind)) prefs.goalCount = prefs.goalCount + 1
        } else if (prefs.chatDing) {
            val now = System.currentTimeMillis()
            if (now - lastDing > 1500) { lastDing = now; Sfx.blip(1046) }
        }
        if (LiveState.tts) speak(m)
        overlayDirty = true
        LiveState.changed()
    }

    private fun startTts() {
        if (tts != null) return
        tts = TextToSpeech(applicationContext) { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (!ttsReady) { LiveState.note = "This Quest has no text-to-speech voice, so chat can't be read aloud."; LiveState.changed() }
        }.apply {
            // Accessibility audio isn't captured, so only you hear it, not your viewers.
            setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        }
    }

    fun setTts(on: Boolean) {
        LiveState.tts = on
        prefs.chatTts = on
        if (on) startTts() else tts?.stop()
        LiveState.changed()
    }

    private fun speak(m: ChatMsg) {
        val t = tts ?: return
        if (!ttsReady) return
        val line = (if (m.isEvent) "${m.name} ${m.text}" else "${m.name} says ${m.text}").take(200)
        try { t.speak(line, TextToSpeech.QUEUE_ADD, null, "c${ttsN++}") } catch (_: Exception) { }
    }

    // ================================================================ overlay
    private fun loadLogo(uri: String): Bitmap? {
        if (uri.isEmpty()) return null
        return try {
            val u = Uri.parse(uri)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, opts) }
            var sample = 1
            while (maxOf(opts.outWidth, opts.outHeight) / (sample * 2) >= 512) sample *= 2
            contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
        } catch (_: Exception) { null }
    }

    /** Called when the overlay settings change while live. */
    fun overlayChanged() { LiveState.overlayVersion++; overlayDirty = true }

    private fun startOverlay() {
        Thread({
            var version = -1
            var cfg = prefs.overlay
            var logo: Bitmap? = null
            var logoUri = ""
            var lastSecond = -1L
            var lastFadeCheck = 0L
            while (running) {
                if (version != LiveState.overlayVersion) {
                    version = LiveState.overlayVersion
                    cfg = prefs.overlay
                    if (cfg.logoUri != logoUri) { logoUri = cfg.logoUri; logo = loadLogo(logoUri) }
                    overlayDirty = true
                }
                val now = System.currentTimeMillis()
                // next alert
                if (alert != null && now > alertUntil) { alert = null; overlayDirty = true }
                if (alert == null) synchronized(alertQueue) { alertQueue.removeFirstOrNull() }?.let { alert = it; alertUntil = now + 5500; overlayDirty = true }
                val live = LiveState.status == "live" || LiveState.status == "reconnecting"
                val sec = if (LiveState.startedAt > 0) (now - LiveState.startedAt) / 1000 else -1
                if (cfg.timerOn && sec != lastSecond) { lastSecond = sec; overlayDirty = true }
                if (cfg.chatFade && now - lastFadeCheck > 3000) { lastFadeCheck = now; overlayDirty = true }
                val pt = painter
                val c = comp
                if (overlayDirty && pt != null && c != null) {
                    overlayDirty = false
                    val frame = OverlayFrame(cfg, logo, live, setup.test, if (LiveState.startedAt > 0) now - LiveState.startedAt else 0,
                        LiveState.chatSnapshot(), alert, prefs.goalCount)
                    try { c.setOverlay(pt.paint(frame), pt.lock) } catch (_: Exception) { }
                }
                try { Thread.sleep(200) } catch (_: InterruptedException) { break }
            }
        }, "casnt-live-overlay").start()
    }

    fun setPreview(surface: Surface?) { comp?.setPreview(surface) }
    fun clearPreview() { comp?.clearPreviewNow() }

    // ================================================================ stats + clips
    private fun startStats() {
        Thread({
            var lastBytes = 0L
            var lastPub: RtmpPublisher? = null
            var lastFrames = 0L
            var tick = 0
            while (running) {
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                val p = publisher
                if (p !== lastPub) { lastPub = p; lastBytes = p?.bytesSent?.get() ?: 0L }
                val b = p?.bytesSent?.get() ?: 0L
                LiveState.kbps = if (p?.connected == true) ((b - lastBytes) * 8 / 1000).toInt() else 0
                lastBytes = b
                val f = comp?.framesOut ?: 0L
                LiveState.fps = (f - lastFrames).toInt()
                lastFrames = f
                LiveState.dropped = p?.framesDropped?.get() ?: 0L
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
        val pub = publisher
        publisher = null
        Thread({ pub?.close() }, "casnt-live-close").start() // it says goodbye to the server, which is network work
        chat?.stop(); chat = null
        try { tts?.shutdown() } catch (_: Exception) { }
        tts = null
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
        LiveState.note = reason ?: if (wasLive) "Stream ended after ${String.format("%d:%02d", secs / 60, secs % 60)}." else ""
        LiveState.changed()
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
        val open = PendingIntent.getActivity(this, 13, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val where = if (::setup.isInitialized) LiveDefaults.name(setup.platform) else "Go Live"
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
        startForeground(NOTIFICATION_ID, buildNotification(), types)
    }

    companion object {
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_RESULT_DATA = "resultData"
        const val ACTION_STOP = "com.calmchasm.casnt.LIVE_STOP"
        const val ACTION_CLIP = "com.calmchasm.casnt.LIVE_CLIP"
        private const val CHANNEL = "casnt_live"
        private const val NOTIFICATION_ID = 8

        @Volatile var current: LiveService? = null
    }
}
