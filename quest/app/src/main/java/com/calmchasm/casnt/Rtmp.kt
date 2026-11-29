package com.calmchasm.casnt

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

// Go Live: a small RTMP / RTMPS publisher (H.264 + AAC in FLV tags).
// No Android imports in this file, so it can be tested on a normal JVM.

/** Where a stream goes: rtmp(s)://host[:port]/app + stream key. */
data class RtmpTarget(val secure: Boolean, val host: String, val port: Int, val app: String, val tcUrl: String, val key: String) {
    companion object {
        private val URL = Regex("^(rtmps?)://([^/:?#\\s]+)(?::(\\d+))?(/[^\\s]*)?$", RegexOption.IGNORE_CASE)

        /** [url] is the server URL. If [key] is blank, the last part of the URL is used as the key. */
        fun parse(url: String, key: String): RtmpTarget? {
            val m = URL.find(url.trim()) ?: return null
            val secure = m.groupValues[1].equals("rtmps", true)
            val host = m.groupValues[2]
            val portText = m.groupValues[3]
            val port = portText.toIntOrNull() ?: if (secure) 443 else 1935
            var path = m.groupValues[4].trim('/')
            var k = key.trim()
            if (k.isEmpty()) {
                val i = path.lastIndexOf('/')
                if (i <= 0) return null
                k = path.substring(i + 1); path = path.substring(0, i)
            }
            if (path.isEmpty() || k.isEmpty()) return null
            val scheme = if (secure) "rtmps" else "rtmp"
            val tc = "$scheme://$host${if (portText.isNotEmpty()) ":$port" else ""}/$path"
            return RtmpTarget(secure, host, port, path, tc, k)
        }
    }
}

/** AMF0, the encoding RTMP commands use. Objects are ordered lists of pairs. */
object Amf {
    class Obj(val props: List<Pair<String, Any?>>)
    class Ecma(val props: List<Pair<String, Any?>>)

    fun write(o: ByteArrayOutputStream, v: Any?) {
        when (v) {
            null -> o.write(5)
            is Boolean -> { o.write(1); o.write(if (v) 1 else 0) }
            is Number -> { o.write(0); val b = java.lang.Double.doubleToLongBits(v.toDouble()); for (i in 7 downTo 0) o.write((b ushr (8 * i)).toInt() and 0xFF) }
            is String -> { val b = v.toByteArray(Charsets.UTF_8); o.write(2); o.write(b.size ushr 8 and 0xFF); o.write(b.size and 0xFF); o.write(b) }
            is Obj -> { o.write(3); props(o, v.props) }
            is Ecma -> { o.write(8); val n = v.props.size; for (i in 3 downTo 0) o.write(n ushr (8 * i) and 0xFF); props(o, v.props) }
            else -> write(o, v.toString())
        }
    }

    private fun props(o: ByteArrayOutputStream, p: List<Pair<String, Any?>>) {
        for ((k, v) in p) {
            val b = k.toByteArray(Charsets.UTF_8)
            o.write(b.size ushr 8 and 0xFF); o.write(b.size and 0xFF); o.write(b)
            write(o, v)
        }
        o.write(0); o.write(0); o.write(9)
    }

    fun encode(vararg values: Any?): ByteArray = ByteArrayOutputStream().also { o -> values.forEach { write(o, it) } }.toByteArray()

    /** Reads every value in [b]. Objects come back as Map<String, Any?>. */
    fun decodeAll(b: ByteArray): List<Any?> {
        val out = mutableListOf<Any?>()
        val p = intArrayOf(0)
        try { while (p[0] < b.size) out.add(read(b, p)) } catch (_: Exception) { }
        return out
    }

    private fun u16(b: ByteArray, p: IntArray): Int { val v = (b[p[0]].toInt() and 0xFF shl 8) or (b[p[0] + 1].toInt() and 0xFF); p[0] += 2; return v }
    private fun u32(b: ByteArray, p: IntArray): Long { var v = 0L; repeat(4) { v = (v shl 8) or (b[p[0]++].toLong() and 0xFF) }; return v }
    private fun str(b: ByteArray, p: IntArray, n: Int): String { val s = String(b, p[0], n, Charsets.UTF_8); p[0] += n; return s }

    private fun readProps(b: ByteArray, p: IntArray): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        while (p[0] + 3 <= b.size) {
            val n = u16(b, p)
            if (n == 0 && b[p[0]].toInt() == 9) { p[0]++; break }
            val k = str(b, p, n)
            m[k] = read(b, p)
        }
        return m
    }

    private fun read(b: ByteArray, p: IntArray): Any? {
        return when (val t = b[p[0]++].toInt() and 0xFF) {
            0 -> { var v = 0L; repeat(8) { v = (v shl 8) or (b[p[0]++].toLong() and 0xFF) }; java.lang.Double.longBitsToDouble(v) }
            1 -> b[p[0]++].toInt() != 0
            2 -> str(b, p, u16(b, p))
            3 -> readProps(b, p)
            5, 6 -> null
            8 -> { u32(b, p); readProps(b, p) }
            10 -> { val n = u32(b, p).toInt(); (0 until n).map { read(b, p) } }
            11 -> { p[0] += 10; null }
            12 -> str(b, p, u32(b, p).toInt())
            else -> throw IOException("AMF type $t")
        }
    }
}

/** Turns H.264 Annex B (00 00 01 start codes) into NAL units. */
object H264 {
    fun nals(b: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var i = 0
        var start = -1
        while (i + 2 < b.size) {
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                if (start >= 0) out.add(b.copyOfRange(start, trimZeros(b, start, i)))
                i += 3; start = i
            } else i++
        }
        if (start >= 0 && start < b.size) out.add(b.copyOfRange(start, b.size))
        else if (start < 0 && b.isNotEmpty()) out.add(b) // already a bare NAL
        return out.filter { it.isNotEmpty() }
    }

    private fun trimZeros(b: ByteArray, from: Int, to: Int): Int { var e = to; while (e > from && b[e - 1].toInt() == 0) e--; return e }

    fun type(nal: ByteArray) = nal[0].toInt() and 0x1F

    /** AVCDecoderConfigurationRecord from an SPS + PPS. */
    fun avcConfig(sps: ByteArray, pps: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        write(1); write(sps[1].toInt()); write(sps[2].toInt()); write(sps[3].toInt())
        write(0xFF); write(0xE1)
        write(sps.size ushr 8 and 0xFF); write(sps.size and 0xFF); write(sps)
        write(1)
        write(pps.size ushr 8 and 0xFF); write(pps.size and 0xFF); write(pps)
    }.toByteArray()
}

/**
 * One connection to an RTMP server. [connect] blocks until the server says the stream started
 * (or fails). After that, [sendVideo] / [sendAudio] queue frames; a writer thread sends them and
 * drops video until the next key frame when the connection falls behind.
 */
class RtmpPublisher(
    private val target: RtmpTarget,
    private val socketFactory: SocketFactory? = null,
) {
    /** Called (from a background thread) when the connection drops after connecting. */
    @Volatile var onDropped: ((String) -> Unit)? = null
    /** Called when video was dropped and a fresh key frame would help. */
    @Volatile var onNeedKeyFrame: (() -> Unit)? = null

    private class Packet(val type: Int, val ts: Long, val data: ByteArray, val key: Boolean, val config: Boolean)

    private var socket: Socket? = null
    private lateinit var out: OutputStream
    private lateinit var inp: DataInputStream
    private val writeLock = Any()
    @Volatile private var closed = false
    @Volatile var connected = false
        private set
    private var outChunk = 128
    private var inChunk = 128
    private var streamId = 1
    private var windowAck = 2_500_000L
    private var received = 0L
    private var lastAck = 0L
    private val replies = LinkedBlockingDeque<List<Any?>>()

    private val queue = LinkedBlockingDeque<Packet>()
    private val queuedBytes = AtomicLong(0)
    private var maxQueueBytes = 3_000_000L
    @Volatile private var waitKey = true
    private var baseUs = Long.MIN_VALUE
    private var lastVideoTs = -1L
    private var lastAudioTs = -1L
    private var videoConfig: ByteArray? = null
    private var audioConfig: ByteArray? = null
    private var meta: List<Pair<String, Any?>>? = null

    val bytesSent = AtomicLong(0)
    /** Bytes waiting to be sent (grows when the Wi-Fi can't keep up). */
    val backlogBytes: Long get() = queuedBytes.get()
    val framesDropped = AtomicLong(0)
    /** Frames dropped because the connection fell behind (not the wait for the first key frame). */
    val congestionDrops = AtomicLong(0)

    // ---------------------------------------------------------------- setup
    fun setMeta(width: Int, height: Int, fps: Int, videoBps: Int, audioBps: Int) {
        meta = listOf("duration" to 0, "width" to width, "height" to height, "videodatarate" to videoBps / 1000.0,
            "framerate" to fps, "videocodecid" to 7, "audiodatarate" to audioBps / 1000.0, "audiosamplerate" to 48000,
            "audiosamplesize" to 16, "stereo" to true, "audiocodecid" to 10, "encoder" to "Casnt", "filesize" to 0)
        maxQueueBytes = maxOf(1_000_000L, (videoBps + audioBps) / 8L * 3) // ~3 seconds
    }

    /** SPS + PPS (raw NALs, no start codes). Can be set before or after connecting. */
    fun setVideoConfig(sps: ByteArray, pps: ByteArray) {
        val cfg = H264.avcConfig(sps, pps)
        val changed = videoConfig?.contentEquals(cfg) != true
        videoConfig = cfg
        if (connected && changed) enqueue(Packet(9, 0, videoHeader(cfg), key = true, config = true))
    }

    /** AAC AudioSpecificConfig (the encoder's codec-config buffer). */
    fun setAudioConfig(asc: ByteArray) {
        val changed = audioConfig?.contentEquals(asc) != true
        audioConfig = asc
        if (connected && changed) enqueue(Packet(8, 0, byteArrayOf(0xAF.toByte(), 0) + asc, key = true, config = true))
    }

    private fun videoHeader(cfg: ByteArray) = byteArrayOf(0x17, 0, 0, 0, 0) + cfg

    // ---------------------------------------------------------------- connect
    /** Returns null when the server accepted the stream, otherwise a short reason. */
    fun connect(timeoutMs: Int = 10_000): String? {
        try {
            val sf = socketFactory ?: if (target.secure) SSLSocketFactory.getDefault() else SocketFactory.getDefault()
            val s = sf.createSocket()
            s.connect(InetSocketAddress(target.host, target.port), timeoutMs)
            s.tcpNoDelay = true
            s.soTimeout = timeoutMs
            s.sendBufferSize = 512 * 1024
            if (s is SSLSocket) s.startHandshake()
            socket = s
            out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
            inp = DataInputStream(s.getInputStream())
            handshake()
            Thread({ readLoop() }, "casnt-rtmp-read").apply { isDaemon = true }.start()

            sendControl(1, u32(4096)); outChunk = 4096 // Set Chunk Size
            command("connect", 1.0, Amf.Obj(listOf(
                "app" to target.app, "type" to "nonprivate", "flashVer" to "FMLE/3.0 (compatible; Casnt)",
                "tcUrl" to target.tcUrl,
            )))
            val c = await(timeoutMs) { it.getOrNull(0) in setOf("_result", "_error") && it.getOrNull(1) == 1.0 }
                ?: return fail("The server didn't answer")
            if (c[0] == "_error") return fail("The server refused the connection${describe(c)}")

            command("releaseStream", 2.0, null, target.key)
            command("FCPublish", 3.0, null, target.key)
            command("createStream", 4.0, null)
            val cs = await(timeoutMs) { it.getOrNull(1) == 4.0 && it.getOrNull(0) in setOf("_result", "_error") }
                ?: return fail("The server didn't create the stream")
            if (cs[0] == "_error") return fail("The server refused the stream${describe(cs)}")
            streamId = (cs.getOrNull(3) as? Double)?.toInt() ?: 1

            command("publish", 5.0, null, target.key, "live", streamId = streamId, csid = 4)
            val p = await(timeoutMs) { it.getOrNull(0) == "onStatus" || (it.getOrNull(0) == "_error" && it.getOrNull(1) == 5.0) }
                ?: return fail("The server didn't start the stream. Check the stream key.")
            val code = statusCode(p)
            if (p[0] == "_error" || !code.contains("Publish.Start", true)) {
                return fail(if (code.contains("BadName", true) || code.contains("Rejected", true) || code.contains("Unauthorized", true))
                    "The server refused the stream key" else "The server refused the stream ($code)")
            }

            s.soTimeout = 0
            connected = true
            meta?.let { sendMessage(5, 18, 0, streamId, Amf.encode("@setDataFrame", "onMetaData", Amf.Ecma(it))) }
            videoConfig?.let { sendMessage(6, 9, 0, streamId, videoHeader(it)) }
            audioConfig?.let { sendMessage(4, 8, 0, streamId, byteArrayOf(0xAF.toByte(), 0) + it) }
            out.flush()
            Thread({ writeLoop() }, "casnt-rtmp-write").apply { isDaemon = true }.start()
            return null
        } catch (e: java.net.SocketTimeoutException) {
            return fail("Timed out talking to ${target.host}")
        } catch (e: java.net.UnknownHostException) {
            return fail("Couldn't find ${target.host}. Check the server URL and the Wi-Fi.")
        } catch (e: javax.net.ssl.SSLException) {
            return fail("Secure connection failed (${e.message ?: "TLS"})")
        } catch (e: Exception) {
            return fail("Couldn't connect: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun fail(reason: String): String { close(); return reason }

    private fun describe(r: List<Any?>): String {
        val c = statusCode(r)
        return if (c.isEmpty()) "" else " ($c)"
    }

    private fun statusCode(r: List<Any?>): String {
        for (v in r) if (v is Map<*, *>) {
            val code = v["code"] as? String
            val desc = v["description"] as? String
            if (code != null) return if (desc.isNullOrBlank()) code else "$code: $desc"
        }
        return ""
    }

    private fun await(timeoutMs: Int, match: (List<Any?>) -> Boolean): List<Any?>? {
        val end = System.currentTimeMillis() + timeoutMs
        while (!closed) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) return null
            val r = replies.poll(left, TimeUnit.MILLISECONDS) ?: return null
            if (match(r)) return r
        }
        return null
    }

    private fun handshake() {
        val c1 = ByteArray(1536)
        java.util.Random().nextBytes(c1)
        for (i in 0 until 8) c1[i] = 0 // time + zero
        out.write(3); out.write(c1); out.flush()
        val s0 = inp.readUnsignedByte()
        if (s0 != 3) throw IOException("Not an RTMP server (version $s0)")
        val s1 = ByteArray(1536); inp.readFully(s1)
        out.write(s1); out.flush() // C2 echoes S1
        val s2 = ByteArray(1536); inp.readFully(s2)
    }

    // ---------------------------------------------------------------- sending
    private fun u32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
    private fun u32(v: Int) = u32(v.toLong())

    private fun command(name: String, txn: Double, vararg args: Any?, streamId: Int = 0, csid: Int = 3) {
        sendMessage(csid, 20, 0, streamId, Amf.encode(name, txn, *args))
        out.flush()
    }

    private fun sendControl(type: Int, payload: ByteArray) { sendMessage(2, type, 0, 0, payload); out.flush() }

    /** Writes one RTMP message as chunks (type 0 header, then type 3 continuations). */
    private fun sendMessage(csid: Int, type: Int, ts: Long, sid: Int, data: ByteArray) = synchronized(writeLock) {
        val ext = ts >= 0xFFFFFF
        val t = if (ext) 0xFFFFFF else ts.toInt()
        val h = ByteArray(if (ext) 16 else 12)
        h[0] = (csid and 0x3F).toByte()
        h[1] = (t ushr 16).toByte(); h[2] = (t ushr 8).toByte(); h[3] = t.toByte()
        h[4] = (data.size ushr 16).toByte(); h[5] = (data.size ushr 8).toByte(); h[6] = data.size.toByte()
        h[7] = type.toByte()
        h[8] = sid.toByte(); h[9] = (sid ushr 8).toByte(); h[10] = (sid ushr 16).toByte(); h[11] = (sid ushr 24).toByte() // little endian
        if (ext) System.arraycopy(u32(ts), 0, h, 12, 4)
        out.write(h)
        var off = 0
        var sent = h.size
        while (true) {
            val n = minOf(outChunk, data.size - off)
            out.write(data, off, n)
            off += n; sent += n
            if (off >= data.size) break
            out.write(0xC0 or (csid and 0x3F))
            sent++
            if (ext) { out.write(u32(ts)); sent += 4 }
        }
        bytesSent.addAndGet(sent.toLong())
    }

    private fun enqueue(p: Packet) {
        if (closed) return
        queuedBytes.addAndGet(p.data.size.toLong())
        queue.offer(p)
    }

    private fun tsFor(ptsUs: Long): Long {
        if (baseUs == Long.MIN_VALUE) baseUs = ptsUs
        return maxOf(0L, (ptsUs - baseUs) / 1000)
    }

    /** One encoded H.264 access unit in Annex B form. */
    fun sendVideo(annexB: ByteArray, ptsUs: Long, key: Boolean) {
        if (!connected || closed) return
        if (waitKey && !key) { framesDropped.incrementAndGet(); return }
        if (!key && queuedBytes.get() > maxQueueBytes) {
            waitKey = true; framesDropped.incrementAndGet(); congestionDrops.incrementAndGet(); onNeedKeyFrame?.invoke(); return
        }
        waitKey = false
        val body = ByteArrayOutputStream(annexB.size + 32)
        body.write(if (key) 0x17 else 0x27); body.write(1); body.write(0); body.write(0); body.write(0)
        var any = false
        for (nal in H264.nals(annexB)) {
            val t = H264.type(nal)
            if (t == 7 || t == 8 || t == 9) continue // SPS/PPS go in the header; skip access unit delimiters
            body.write(u32(nal.size)); body.write(nal); any = true
        }
        if (!any) return
        val ts: Long
        synchronized(this) { ts = maxOf(tsFor(ptsUs), lastVideoTs); lastVideoTs = ts }
        enqueue(Packet(9, ts, body.toByteArray(), key, false))
    }

    /** One raw AAC frame. */
    fun sendAudio(aac: ByteArray, ptsUs: Long) {
        if (!connected || closed) return
        if (queuedBytes.get() > maxQueueBytes * 2) return // way behind: drop audio too
        val ts: Long
        synchronized(this) { ts = maxOf(tsFor(ptsUs), lastAudioTs); lastAudioTs = ts }
        enqueue(Packet(8, ts, byteArrayOf(0xAF.toByte(), 1) + aac, false, false))
    }

    private fun writeLoop() {
        try {
            while (!closed) {
                val p = queue.poll(500, TimeUnit.MILLISECONDS) ?: continue
                queuedBytes.addAndGet(-p.data.size.toLong())
                sendMessage(if (p.type == 9) 6 else 4, p.type, p.ts, streamId, p.data)
                if (queue.isEmpty()) out.flush()
            }
        } catch (e: Exception) {
            dropped("Connection lost (${e.message ?: "write failed"})")
        }
    }

    // ---------------------------------------------------------------- reading
    private class InState(var ts: Long = 0, var delta: Long = 0, var len: Int = 0, var type: Int = 0, var sid: Int = 0,
                          var buf: ByteArray? = null, var got: Int = 0, var ext: Boolean = false)

    private fun readLoop() {
        val states = HashMap<Int, InState>()
        try {
            while (!closed) {
                val b0 = inp.readUnsignedByte(); count(1)
                val fmt = b0 ushr 6
                var csid = b0 and 0x3F
                if (csid == 0) { csid = 64 + inp.readUnsignedByte(); count(1) }
                else if (csid == 1) { csid = 64 + inp.readUnsignedByte() + inp.readUnsignedByte() * 256; count(2) }
                val st = states.getOrPut(csid) { InState() }
                if (fmt <= 2) {
                    var t = read24().toLong()
                    if (fmt <= 1) { st.len = read24(); st.type = inp.readUnsignedByte(); count(1) }
                    if (fmt == 0) { st.sid = Integer.reverseBytes(inp.readInt()); count(4) }
                    st.ext = t == 0xFFFFFFL
                    if (st.ext) { t = inp.readInt().toLong() and 0xFFFFFFFFL; count(4) }
                    if (fmt == 0) { st.ts = t; st.delta = 0 } else { st.delta = t; st.ts += t }
                } else if (st.ext) { inp.readInt(); count(4) }
                if (st.buf == null) {
                    if (fmt == 3 && st.got == 0) st.ts += st.delta
                    st.buf = ByteArray(st.len); st.got = 0
                }
                val buf = st.buf!!
                val n = minOf(inChunk, buf.size - st.got)
                inp.readFully(buf, st.got, n); count(n)
                st.got += n
                if (st.got >= buf.size) {
                    st.buf = null; st.got = 0
                    onMessage(st.type, buf)
                }
            }
        } catch (e: Exception) {
            if (!closed) dropped("The server closed the connection")
        }
    }

    private fun read24(): Int { val v = (inp.readUnsignedByte() shl 16) or (inp.readUnsignedByte() shl 8) or inp.readUnsignedByte(); count(3); return v }

    private fun count(n: Int) {
        received += n
        if (received - lastAck >= windowAck && windowAck > 0) {
            lastAck = received
            try { sendControl(3, u32(received and 0xFFFFFFFFL)) } catch (_: Exception) { }
        }
    }

    private fun be32(b: ByteArray, o: Int = 0) = ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or
        ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)

    private fun onMessage(type: Int, b: ByteArray) {
        when (type) {
            1 -> if (b.size >= 4) inChunk = (be32(b) and 0x7FFFFFFF).toInt().coerceIn(1, 16 * 1024 * 1024)
            5 -> if (b.size >= 4) windowAck = be32(b)
            6 -> if (b.size >= 4) try { sendControl(5, u32(be32(b))) } catch (_: Exception) { }
            4 -> if (b.size >= 6 && b[1].toInt() == 6) { // ping request -> ping response
                try { sendControl(4, byteArrayOf(0, 7, b[2], b[3], b[4], b[5])) } catch (_: Exception) { }
            }
            20 -> replies.offer(Amf.decodeAll(b))
            17 -> if (b.isNotEmpty()) replies.offer(Amf.decodeAll(b.copyOfRange(1, b.size)))
        }
    }

    // ---------------------------------------------------------------- closing
    private fun dropped(reason: String) {
        if (closed) return
        val wasConnected = connected
        close()
        if (wasConnected) onDropped?.invoke(reason)
    }

    fun close() {
        if (closed) return
        closed = true
        connected = false
        try {
            if (::out.isInitialized && streamId > 0) {
                synchronized(writeLock) {
                    sendMessage(3, 20, 0, 0, Amf.encode("FCUnpublish", 6.0, null, target.key))
                    sendMessage(3, 20, 0, 0, Amf.encode("deleteStream", 7.0, null, streamId.toDouble()))
                    out.flush()
                }
            }
        } catch (_: Exception) { }
        try { socket?.close() } catch (_: Exception) { }
        queue.clear()
    }
}
