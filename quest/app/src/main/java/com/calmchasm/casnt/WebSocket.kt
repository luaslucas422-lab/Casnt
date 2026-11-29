package com.calmchasm.casnt

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import javax.net.ssl.SSLSocketFactory

// A small WebSocket client + server connection, and a tiny protobuf reader/writer.
// No Android imports, so these can be tested on a normal JVM.

/** One open WebSocket. Server side sends unmasked frames; client side masks them. */
class WsConn(private val socket: Socket, inp: InputStream, private val out: OutputStream, private val clientSide: Boolean) {
    class Message(val text: String?, val data: ByteArray?)

    private val din = DataInputStream(inp)
    private val lock = Any()
    private val rnd = SecureRandom()
    @Volatile var open = true
        private set

    fun send(text: String) = frame(1, text.toByteArray(Charsets.UTF_8))
    fun send(data: ByteArray) = frame(2, data)
    fun ping() = frame(9, ByteArray(0))

    private fun frame(op: Int, payload: ByteArray): Boolean {
        if (!open) return false
        return try {
            synchronized(lock) {
                val h = ByteArrayOutputStream(14)
                h.write(0x80 or op)
                val m = if (clientSide) 0x80 else 0
                when {
                    payload.size < 126 -> h.write(m or payload.size)
                    payload.size < 65536 -> { h.write(m or 126); h.write(payload.size ushr 8); h.write(payload.size and 0xFF) }
                    else -> { h.write(m or 127); for (i in 7 downTo 0) h.write(((payload.size.toLong() ushr (8 * i)) and 0xFF).toInt()) }
                }
                if (clientSide) {
                    val key = ByteArray(4).also { rnd.nextBytes(it) }
                    h.write(key)
                    val masked = ByteArray(payload.size) { (payload[it].toInt() xor key[it and 3].toInt()).toByte() }
                    out.write(h.toByteArray()); out.write(masked)
                } else { out.write(h.toByteArray()); out.write(payload) }
                out.flush()
            }
            true
        } catch (_: Exception) { close(); false }
    }

    /** Blocks for the next text or binary message; null when the connection closes. */
    fun read(): Message? {
        val buf = ByteArrayOutputStream()
        var msgOp = 0
        try {
            while (open) {
                val b0 = din.readUnsignedByte()
                val b1 = din.readUnsignedByte()
                val fin = b0 and 0x80 != 0
                val op = b0 and 0x0F
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) len = din.readUnsignedShort().toLong()
                else if (len == 127L) len = din.readLong()
                if (len > 32L * 1024 * 1024) { close(); return null }
                val key = if (b1 and 0x80 != 0) ByteArray(4).also { din.readFully(it) } else null
                val p = ByteArray(len.toInt())
                din.readFully(p)
                if (key != null) for (i in p.indices) p[i] = (p[i].toInt() xor key[i and 3].toInt()).toByte()
                when (op) {
                    8 -> { frame(8, ByteArray(0)); close(); return null }
                    9 -> { frame(10, p); continue }
                    10 -> continue
                    0 -> buf.write(p)
                    else -> { msgOp = op; buf.reset(); buf.write(p) }
                }
                if (fin) {
                    val all = buf.toByteArray()
                    return if (msgOp == 1) Message(String(all, Charsets.UTF_8), null) else Message(null, all)
                }
            }
        } catch (_: Exception) { close() }
        return null
    }

    fun close() {
        if (!open) return
        open = false
        try { socket.close() } catch (_: Exception) { }
    }

    companion object {
        private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        fun accept(key: String): String = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key.trim() + GUID).toByteArray()))

        /** Finishes the server side of an upgrade request (headers already read). */
        fun serverUpgrade(socket: Socket, inp: InputStream, out: OutputStream, key: String): WsConn {
            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: ${accept(key)}\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
            out.flush()
            return WsConn(socket, inp, out, clientSide = false)
        }

        /** Connects to ws:// or wss:// [url]. Throws with a short reason when it can't. */
        fun connect(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 10_000): WsConn {
            val u = URI(url)
            val secure = u.scheme.equals("wss", true)
            val port = if (u.port > 0) u.port else if (secure) 443 else 80
            val s = if (secure) SSLSocketFactory.getDefault().createSocket() else Socket()
            s.connect(InetSocketAddress(u.host, port), timeoutMs)
            s.soTimeout = timeoutMs
            val out = s.getOutputStream()
            val inp = BufferedInputStream(s.getInputStream())
            val key = Base64.getEncoder().encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) })
            val path = (u.rawPath.ifEmpty { "/" }) + (u.rawQuery?.let { "?$it" } ?: "")
            val req = StringBuilder("GET $path HTTP/1.1\r\nHost: ${u.host}${if (u.port > 0) ":$port" else ""}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $key\r\nSec-WebSocket-Version: 13\r\n")
            for ((k, v) in headers) req.append("$k: $v\r\n")
            req.append("\r\n")
            out.write(req.toString().toByteArray(Charsets.UTF_8)); out.flush()
            val head = Http.readHead(inp) ?: throw java.io.IOException("No answer")
            val status = head.lineSequence().first()
            if (!status.contains(" 101")) throw java.io.IOException(status.trim())
            if (!head.contains(accept(key))) throw java.io.IOException("Bad WebSocket answer")
            s.soTimeout = 0
            return WsConn(s, inp, out, clientSide = true)
        }
    }
}

object Http {
    /** Reads HTTP headers up to the blank line. */
    fun readHead(inp: InputStream): String? {
        val b = ByteArrayOutputStream()
        var last4 = 0
        while (b.size() < 32 * 1024) {
            val x = inp.read()
            if (x < 0) return null
            b.write(x)
            last4 = (last4 shl 8) or x
            if (last4 == 0x0D0A0D0A) return String(b.toByteArray(), Charsets.ISO_8859_1)
        }
        return null
    }

    fun header(head: String, name: String): String? = head.split("\r\n").firstOrNull { it.startsWith("$name:", true) }?.substringAfter(':')?.trim()

    fun gunzip(b: ByteArray): ByteArray = GZIPInputStream(b.inputStream()).use { it.readBytes() }

    fun urlEncode(s: String): String = java.net.URLEncoder.encode(s, "UTF-8")
}

/** Just enough protobuf to read TikTok LIVE messages (Proto is the cast protocol). */
class Pb(private val b: ByteArray) {
    private val fields = HashMap<Int, MutableList<Any>>()

    init {
        var p = 0
        try {
            while (p < b.size) {
                var shift = 0
                var tag = 0L
                while (true) { val x = b[p++].toInt() and 0xFF; tag = tag or ((x and 0x7F).toLong() shl shift); if (x < 0x80) break; shift += 7 }
                val f = (tag ushr 3).toInt()
                val v: Any = when ((tag and 7).toInt()) {
                    0 -> { var r = 0L; shift = 0; while (true) { val x = b[p++].toInt() and 0xFF; r = r or ((x and 0x7F).toLong() shl shift); if (x < 0x80) break; shift += 7 }; r }
                    1 -> { var r = 0L; for (i in 0 until 8) r = r or ((b[p++].toLong() and 0xFF) shl (8 * i)); r }
                    2 -> {
                        var n = 0L; shift = 0
                        while (true) { val x = b[p++].toInt() and 0xFF; n = n or ((x and 0x7F).toLong() shl shift); if (x < 0x80) break; shift += 7 }
                        val bytes = b.copyOfRange(p, p + n.toInt()); p += n.toInt(); bytes
                    }
                    5 -> { var r = 0L; for (i in 0 until 4) r = r or ((b[p++].toLong() and 0xFF) shl (8 * i)); r }
                    else -> break
                }
                fields.getOrPut(f) { mutableListOf() }.add(v)
            }
        } catch (_: Exception) { }
    }

    fun long(f: Int): Long = fields[f]?.firstOrNull() as? Long ?: 0L
    fun bytes(f: Int): ByteArray? = fields[f]?.firstOrNull() as? ByteArray
    fun str(f: Int): String = bytes(f)?.toString(Charsets.UTF_8) ?: ""
    fun msg(f: Int): Pb? = bytes(f)?.let { Pb(it) }
    fun all(f: Int): List<ByteArray> = fields[f]?.filterIsInstance<ByteArray>() ?: emptyList()

    class Writer {
        private val o = ByteArrayOutputStream()
        private fun varint(v: Long) { var x = v; while (true) { if (x and 0x7FL.inv() == 0L) { o.write(x.toInt()); return }; o.write(((x and 0x7F) or 0x80).toInt()); x = x ushr 7 } }
        fun long(f: Int, v: Long) = apply { varint((f shl 3).toLong()); varint(v) }
        fun bytes(f: Int, v: ByteArray) = apply { varint(((f shl 3) or 2).toLong()); varint(v.size.toLong()); o.write(v) }
        fun str(f: Int, v: String) = bytes(f, v.toByteArray(Charsets.UTF_8))
        fun bool(f: Int, v: Boolean) = long(f, if (v) 1 else 0)
        fun build(): ByteArray = o.toByteArray()
    }
}
