package com.calmchasm.casnt

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * The Casnt phone page: a small HTTPS + WebSocket server on the Quest. A phone on the same Wi-Fi
 * opens it to use the remote, send its camera as a facecam, talk to chat and paste stream keys.
 * Phones only allow the camera on https pages, so Casnt makes its own certificate (the phone
 * shows a warning once; tap Advanced → Continue).
 */
class PhoneServer(
    private val page: String,
    private val token: String,
    private val keyStoreBytes: ByteArray?,
    private val saveKeyStore: (ByteArray) -> Unit,
    private val handler: Handler,
) {
    interface Handler {
        fun onOpen(c: WsConn)
        fun onText(c: WsConn, text: String)
        fun onBinary(c: WsConn, data: ByteArray)
        fun onClose(c: WsConn)
    }

    private var server: ServerSocket? = null
    @Volatile private var stopped = false
    val clients = CopyOnWriteArrayList<WsConn>()
    var port = -1
        private set

    /** Starts listening; returns the port or -1. */
    fun start(preferredPort: Int = 47851): Int {
        val ks = loadOrMakeKeyStore()
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, PASS)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, null, SecureRandom())
        val f = ctx.serverSocketFactory
        val s = try { f.createServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress(preferredPort)) } }
            catch (_: Exception) { try { f.createServerSocket(0) } catch (_: Exception) { return -1 } }
        server = s
        port = s.localPort
        Thread({
            while (!stopped) {
                val c = try { s.accept() } catch (_: Exception) { break }
                Thread({ handle(c) }, "casnt-phone-req").apply { isDaemon = true }.start()
            }
        }, "casnt-phone").apply { isDaemon = true }.start()
        return port
    }

    fun stop() {
        stopped = true
        try { server?.close() } catch (_: Exception) { }
        for (c in clients) c.close()
        clients.clear()
    }

    fun broadcast(text: String) { for (c in clients) c.send(text) }

    private fun loadOrMakeKeyStore(): KeyStore {
        if (keyStoreBytes != null) try {
            return KeyStore.getInstance("PKCS12").apply { load(ByteArrayInputStream(keyStoreBytes), PASS) }
        } catch (_: Exception) { }
        val ks = SelfSigned.keyStore("Casnt Quest", PASS)
        try { saveKeyStore(ByteArrayOutputStream().also { ks.store(it, PASS) }.toByteArray()) } catch (_: Exception) { }
        return ks
    }

    private fun handle(sock: Socket) {
        var upgraded = false
        try {
            sock.soTimeout = 15_000
            val inp = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            val head = Http.readHead(inp) ?: return
            val first = head.lineSequence().first().split(' ')
            if (first.size < 2) return
            val path = first[1].substringBefore('?').trimEnd('/')
            val wsKey = Http.header(head, "Sec-WebSocket-Key")
            if (path == "/$token/ws" && wsKey != null) {
                sock.soTimeout = 0
                val ws = WsConn.serverUpgrade(sock, inp, out, wsKey)
                upgraded = true
                clients.add(ws)
                handler.onOpen(ws)
                while (true) {
                    val m = ws.read() ?: break
                    if (m.text != null) handler.onText(ws, m.text) else if (m.data != null) handler.onBinary(ws, m.data)
                }
                clients.remove(ws)
                handler.onClose(ws)
                return
            }
            val (code, body) = if (path == "/$token") 200 to page
                else 404 to "<!doctype html><meta name=viewport content='width=device-width'><body style='font:18px sans-serif;background:#1B1408;color:#FFF7DC;padding:24px'><h2>Casnt</h2><p>Open the full address shown in Casnt on your Quest.</p></body>"
            val bytes = body.toByteArray(Charsets.UTF_8)
            out.write(("HTTP/1.1 $code ${if (code == 200) "OK" else "Not Found"}\r\nContent-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))
            out.write(bytes)
            out.flush()
        } catch (_: Exception) {
        } finally {
            if (!upgraded) try { sock.close() } catch (_: Exception) { }
        }
    }

    companion object {
        private val PASS = "casnt".toCharArray()

        fun newToken(): String = SecureRandom().let { r -> (1..8).map { "abcdefghjkmnpqrstuvwxyz23456789"[r.nextInt(31)] }.joinToString("") }

        /** The headset's address on the Wi-Fi, e.g. 192.168.1.23. */
        fun lanIp(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        } catch (_: Exception) { null }

        /** Decodes an application/x-www-form-urlencoded body. */
        fun parseForm(body: String): Map<String, String> = body.split('&').mapNotNull { kv ->
            if (kv.isEmpty()) return@mapNotNull null
            java.net.URLDecoder.decode(kv.substringBefore('='), "UTF-8") to java.net.URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8").trim()
        }.toMap()
    }
}

/** Makes a self-signed RSA certificate (DER built by hand, so no extra libraries). */
object SelfSigned {
    private fun len(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        n < 0x10000 -> byteArrayOf(0x82.toByte(), (n ushr 8).toByte(), n.toByte())
        else -> byteArrayOf(0x83.toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
    }

    private fun tlv(tag: Int, vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream().also { o -> parts.forEach { o.write(it) } }.toByteArray()
        return byteArrayOf(tag.toByte()) + len(body.size) + body
    }

    private fun seq(vararg p: ByteArray) = tlv(0x30, *p)
    private fun oid(vararg arcs: Long): ByteArray {
        val o = ByteArrayOutputStream()
        o.write((arcs[0] * 40 + arcs[1]).toInt())
        for (a in arcs.drop(2)) {
            val stack = ArrayList<Int>()
            var v = a
            stack.add((v and 0x7F).toInt()); v = v ushr 7
            while (v > 0) { stack.add(((v and 0x7F) or 0x80).toInt()); v = v ushr 7 }
            for (i in stack.indices.reversed()) o.write(stack[i])
        }
        return tlv(0x06, o.toByteArray())
    }

    private fun time(d: Date): ByteArray {
        val f = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return tlv(0x17, f.format(d).toByteArray(Charsets.US_ASCII))
    }

    fun create(cn: String): Pair<java.security.PrivateKey, X509Certificate> {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val sha256Rsa = seq(oid(1, 2, 840, 113549, 1, 1, 11), byteArrayOf(0x05, 0x00))
        val name = seq(tlv(0x31, seq(oid(2, 5, 4, 3), tlv(0x0C, cn.toByteArray(Charsets.UTF_8)))))
        val now = System.currentTimeMillis()
        val validity = seq(time(Date(now - 86_400_000L)), time(Date(now + 3650L * 86_400_000L)))
        val serial = BigInteger(63, SecureRandom()).add(BigInteger.ONE).toByteArray()
        val ipBytes = try { PhoneServer.lanIp()?.let { InetAddress.getByName(it).address } } catch (_: Exception) { null }
        val sanNames = ByteArrayOutputStream().apply {
            write(tlv(0x82, "casnt.local".toByteArray()))
            if (ipBytes != null) write(tlv(0x87, ipBytes))
        }.toByteArray()
        val san = seq(oid(2, 5, 29, 17), tlv(0x04, tlv(0x30, sanNames)))
        val tbs = seq(
            tlv(0xA0, tlv(0x02, byteArrayOf(2))),
            tlv(0x02, serial),
            sha256Rsa, name, validity, name,
            kp.public.encoded,
            tlv(0xA3, seq(san)),
        )
        val sig = Signature.getInstance("SHA256withRSA").apply { initSign(kp.private); update(tbs) }.sign()
        val der = seq(tbs, sha256Rsa, tlv(0x03, byteArrayOf(0) + sig))
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        return kp.private to cert
    }

    fun keyStore(cn: String, pass: CharArray): KeyStore {
        val (key, cert) = create(cn)
        return KeyStore.getInstance("PKCS12").apply {
            load(null, pass)
            setKeyEntry("casnt", key, pass, arrayOf(cert))
        }
    }
}
