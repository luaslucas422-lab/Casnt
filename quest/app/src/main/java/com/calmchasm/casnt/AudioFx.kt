package com.calmchasm.casnt

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Sounds that go into the stream: alert sounds (built-in or your own MP3s) and viewer TTS.
 * Everything is 48 kHz stereo 16-bit. Each sound is mixed into the stream's audio and also played
 * in your headset with a usage the capture skips, so it isn't heard twice.
 */
class FxMixer {
    private class Playing(val pcm: ShortArray, var pos: Int, val gain: Float)
    private val playing = ArrayList<Playing>()
    private val queue = ArrayDeque<Pair<ShortArray, Float>>()

    /** Queues a sound: alerts play at once, TTS lines wait their turn (queue = true). */
    @Synchronized fun play(pcm: ShortArray, gain: Float = 1f, queueIt: Boolean = false) {
        if (queueIt && playing.isNotEmpty()) { if (queue.size < 8) queue.addLast(pcm to gain); return }
        playing.add(Playing(pcm, 0, gain))
        local(pcm, gain)
    }

    /** Adds what's playing into [out] (interleaved stereo, [frames] frames). Called by the stream mixer. */
    @Synchronized fun mix(out: ShortArray, frames: Int) {
        if (playing.isEmpty()) return
        val it = playing.iterator()
        while (it.hasNext()) {
            val p = it.next()
            val n = minOf(frames * 2, p.pcm.size - p.pos)
            for (i in 0 until n) out[i] = (out[i] + p.pcm[p.pos + i] * p.gain).toInt().coerceIn(-32768, 32767).toShort()
            p.pos += n
            if (p.pos >= p.pcm.size) it.remove()
        }
        if (playing.isEmpty()) queue.removeFirstOrNull()?.let { (pcm, g) -> playing.add(Playing(pcm, 0, g)); local(pcm, g) }
    }

    private fun local(pcm: ShortArray, gain: Float) {
        Thread({
            try {
                val t = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48_000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build()
                t.write(pcm, 0, pcm.size)
                t.setVolume(gain.coerceIn(0f, 1f))
                t.play()
                Thread.sleep(pcm.size / 2 * 1000L / 48_000 + 300)
                t.release()
            } catch (_: Exception) { }
        }, "casnt-fx-local").start()
    }
}

object Sounds {
    /** Built-in alert sounds, made with a little synthesis (no files needed). */
    val BUILT_IN = listOf("chime" to "Chime", "fanfare" to "Fanfare", "coins" to "Coins", "whoosh" to "Whoosh", "pop" to "Pop", "none" to "No sound")

    private val cache = HashMap<String, ShortArray>()

    fun builtIn(id: String): ShortArray? = synchronized(cache) {
        if (id == "none") return null
        cache.getOrPut(id) { synth(id) }
    }

    private fun synth(id: String): ShortArray {
        val notes: List<Triple<Double, Double, Double>> = when (id) { // (freq Hz, start s, length s)
            "fanfare" -> listOf(Triple(523.25, 0.0, 0.16), Triple(659.25, 0.15, 0.16), Triple(783.99, 0.30, 0.16), Triple(1046.5, 0.45, 0.5))
            "coins" -> listOf(Triple(1318.5, 0.0, 0.1), Triple(1760.0, 0.08, 0.35), Triple(1318.5, 0.25, 0.1), Triple(1760.0, 0.33, 0.35))
            "whoosh" -> emptyList()
            "pop" -> listOf(Triple(880.0, 0.0, 0.08), Triple(1320.0, 0.05, 0.1))
            else -> listOf(Triple(880.0, 0.0, 0.5), Triple(1318.5, 0.12, 0.6)) // chime
        }
        val len = if (id == "whoosh") 0.7 else notes.maxOf { it.second + it.third } + 0.05
        val n = (len * 48_000).toInt()
        val out = ShortArray(n * 2)
        val rnd = java.util.Random(7)
        var lp = 0.0
        for (i in 0 until n) {
            val t = i / 48_000.0
            var v = 0.0
            if (id == "whoosh") {
                val env = Math.sin(Math.PI * t / len)
                val cutoff = 0.02 + 0.25 * env
                lp += (rnd.nextGaussian() - lp) * cutoff
                v = lp * env * 0.9
            } else for ((f, st, l) in notes) {
                if (t < st || t > st + l) continue
                val k = t - st
                val env = minOf(1.0, k / 0.005) * Math.exp(-k * 6.0)
                v += (Math.sin(2 * Math.PI * f * k) + 0.3 * Math.sin(4 * Math.PI * f * k)) * env * 0.35
            }
            val s = (v.coerceIn(-1.0, 1.0) * 26_000).toInt().toShort()
            out[i * 2] = s; out[i * 2 + 1] = s
        }
        return out
    }

    /** Decodes an audio file (MP3, WAV, OGG, M4A…) to 48 kHz stereo, at most [maxSec] seconds. */
    fun decode(ctx: Context, uri: Uri, maxSec: Int = 12): ShortArray? {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, uri, null)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: return null
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            dec.configure(fmt, null, null, 0)
            dec.start()
            var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val pcm = java.io.ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inDone = false
            val limit = maxSec * rate * ch * 2L
            while (true) {
                if (!inDone) {
                    val i = dec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(dec.getInputBuffer(i)!!, 0)
                        if (n < 0) { dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    rate = dec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    ch = dec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (o >= 0) {
                    val b = dec.getOutputBuffer(o)!!
                    val bytes = ByteArray(info.size)
                    b.position(info.offset); b.get(bytes)
                    pcm.write(bytes)
                    dec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || pcm.size() >= limit) break
                }
            }
            dec.stop(); dec.release()
            val raw = pcm.toByteArray()
            val shorts = ShortArray(raw.size / 2)
            ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
            return toStereo48(shorts, rate, ch)
        } catch (_: Exception) {
            return null
        } finally { ex.release() }
    }

    /** Resamples interleaved PCM to 48 kHz stereo (linear; fine for alerts and speech). */
    fun toStereo48(src: ShortArray, rate: Int, ch: Int): ShortArray {
        val frames = src.size / maxOf(1, ch)
        val outFrames = (frames.toLong() * 48_000 / maxOf(1, rate)).toInt()
        val out = ShortArray(outFrames * 2)
        for (i in 0 until outFrames) {
            val pos = i.toDouble() * rate / 48_000
            val a = pos.toInt().coerceAtMost(frames - 1)
            val b = (a + 1).coerceAtMost(frames - 1)
            val f = pos - a
            for (c in 0 until 2) {
                val sc = if (ch == 1) 0 else c
                val v = src[a * ch + sc] * (1 - f) + src[b * ch + sc] * f
                out[i * 2 + c] = v.toInt().toShort()
            }
        }
        return out
    }

    /** Reads a 16-bit PCM WAV file. */
    fun wav(f: File): ShortArray? {
        val b = f.readBytes()
        if (b.size < 44 || String(b, 0, 4) != "RIFF") return null
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var p = 12
        var rate = 22_050
        var ch = 1
        while (p + 8 <= b.size) {
            val id = String(b, p, 4)
            val len = bb.getInt(p + 4)
            if (id == "fmt ") { ch = bb.getShort(p + 10).toInt(); rate = bb.getInt(p + 12) }
            if (id == "data") {
                val n = minOf(len, b.size - p - 8) / 2
                val s = ShortArray(n)
                ByteBuffer.wrap(b, p + 8, n * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(s)
                return toStereo48(s, rate, ch)
            }
            p += 8 + len + (len and 1)
        }
        return null
    }
}

/**
 * One text-to-speech engine for Go Live: chat read aloud in your headset (only you hear it) and
 * viewer TTS (gift/sub messages your viewers hear on stream).
 */
class Speaker(private val ctx: Context, private val onProblem: (String) -> Unit) {
    @Volatile var ready = false
        private set
    private var n = 0
    private val waiting = HashMap<String, (ShortArray?) -> Unit>()
    private val tts: TextToSpeech = TextToSpeech(ctx.applicationContext) { st ->
        ready = st == TextToSpeech.SUCCESS
        if (!ready) onProblem("This Quest has no text-to-speech voice, so chat can't be read aloud.")
    }

    init {
        tts.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { finish(id, true) }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { finish(id, false) }
        })
    }

    private fun finish(id: String?, ok: Boolean) {
        val cb = synchronized(waiting) { waiting.remove(id ?: return) } ?: return
        val f = File(ctx.cacheDir, "$id.wav")
        cb(if (ok) Sounds.wav(f) else null)
        f.delete()
    }

    fun voices(): List<Voice> = try { tts.voices?.filter { !it.isNetworkConnectionRequired }?.sortedBy { it.name } ?: emptyList() } catch (_: Exception) { emptyList() }

    fun configure(voiceName: String, rate: Float) {
        if (!ready) return
        try {
            voices().firstOrNull { it.name == voiceName }?.let { tts.voice = it } ?: tts.setLanguage(Locale.getDefault())
            tts.setSpeechRate(rate.coerceIn(0.5f, 2.5f))
        } catch (_: Exception) { }
    }

    /** Speaks in the headset only. */
    fun say(text: String) {
        if (!ready) return
        try { tts.speak(text, TextToSpeech.QUEUE_ADD, null, "h${n++}") } catch (_: Exception) { }
    }

    /** Makes a sound clip of [text] for the stream (viewers hear it). */
    fun clip(text: String, done: (ShortArray?) -> Unit) {
        if (!ready) { done(null); return }
        val id = "v${n++}"
        synchronized(waiting) { waiting[id] = done }
        val r = try { tts.synthesizeToFile(text, Bundle(), File(ctx.cacheDir, "$id.wav"), id) } catch (_: Exception) { TextToSpeech.ERROR }
        if (r != TextToSpeech.SUCCESS) finish(id, false)
    }

    fun stopTalking() { try { tts.stop() } catch (_: Exception) { } }
    fun shutdown() { try { tts.shutdown() } catch (_: Exception) { } }
}
