package com.calmchasm.casnt

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom

/**
 * "Send from my phone": typing a long stream key on the Quest keyboard is painful, so Casnt
 * serves a tiny web page on the Wi-Fi. Open it on a phone, paste the key, press Send.
 * The page lives at a random path, and the server only runs while that Casnt screen is open.
 */
class KeyDrop(private val onReceive: (Map<String, String>) -> Unit) {
    val token: String = SecureRandom().let { r -> (1..6).map { "abcdefghjkmnpqrstuvwxyz23456789"[r.nextInt(31)] }.joinToString("") }
    private var server: ServerSocket? = null
    @Volatile private var stopped = false

    /** Starts listening and returns the port, or -1. */
    fun start(preferredPort: Int = 47850): Int {
        val s = try { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(preferredPort)) } }
            catch (_: Exception) { try { ServerSocket(0) } catch (_: Exception) { return -1 } }
        server = s
        Thread({
            while (!stopped) {
                val c = try { s.accept() } catch (_: Exception) { break }
                Thread({ handle(c) }, "casnt-keydrop-req").apply { isDaemon = true }.start()
            }
        }, "casnt-keydrop").apply { isDaemon = true }.start()
        return s.localPort
    }

    fun stop() {
        stopped = true
        try { server?.close() } catch (_: Exception) { }
    }

    private fun handle(c: Socket) {
        c.use { sock ->
            try {
                sock.soTimeout = 8000
                val inp = BufferedInputStream(sock.getInputStream())
                val head = readHead(inp) ?: return
                val lines = head.split("\r\n")
                val parts = lines[0].split(' ')
                if (parts.size < 2) return
                val method = parts[0]
                val path = parts[1].substringBefore('?').trimEnd('/')
                val len = lines.firstOrNull { it.startsWith("content-length:", true) }?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                if (path != "/$token") { reply(sock, 404, "<h1>Not here</h1><p>Use the address shown in Casnt on your Quest.</p>"); return }
                if (method == "POST") {
                    val body = ByteArray(len.coerceIn(0, 16 * 1024))
                    var got = 0
                    while (got < body.size) { val n = inp.read(body, got, body.size - got); if (n < 0) break; got += n }
                    val form = parseForm(String(body, 0, got, Charsets.UTF_8))
                    onReceive(form)
                    reply(sock, 200, page(sent = true))
                } else reply(sock, 200, page(sent = false))
            } catch (_: Exception) { }
        }
    }

    private fun readHead(inp: BufferedInputStream): String? {
        val b = ByteArrayOutputStream()
        var last4 = 0
        while (b.size() < 16 * 1024) {
            val x = inp.read()
            if (x < 0) return null
            b.write(x)
            last4 = (last4 shl 8) or x
            if (last4 == 0x0D0A0D0A) return String(b.toByteArray(), Charsets.ISO_8859_1)
        }
        return null
    }

    private fun reply(s: Socket, code: Int, html: String) {
        val body = html.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Not Found"}\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        s.getOutputStream().apply { write(head.toByteArray(Charsets.ISO_8859_1)); write(body); flush() }
    }

    private fun page(sent: Boolean): String = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Casnt · Go Live</title>
<style>
body{margin:0;background:#1B1408;color:#FFF7DC;font:17px system-ui,sans-serif;padding:22px}
h1{font:900 34px system-ui,sans-serif;color:#F5B82E;-webkit-text-stroke:2px #000;margin:0 0 4px}
p{color:#D7C48F;margin:6px 0 18px}
label{display:block;font-weight:700;margin:14px 0 6px}
input,select{width:100%;box-sizing:border-box;font-size:17px;padding:12px 14px;border:3px solid #000;border-radius:14px;background:#3A2A0E;color:#FFF7DC}
button{margin-top:22px;width:100%;font:900 22px system-ui,sans-serif;padding:15px;border:3px solid #000;border-radius:18px;
background:linear-gradient(#FFE27A,#F5B82E,#D98E10);box-shadow:0 6px 0 #000;color:#000}
.ok{font:900 26px system-ui,sans-serif;color:#7DFF6A}
small{color:#A99868;display:block;margin-top:18px}
</style></head><body>
<h1>Casnt Go Live</h1>
${if (sent) "<p class=\"ok\">Sent! Look at your Quest.</p><p>You can close this page, or send something else.</p>" else "<p>Paste your stream details here and they go straight to Casnt on your Quest.</p>"}
<form method="post">
<label>Platform</label>
<select name="platform"><option value="">Keep what's picked on the Quest</option><option value="twitch">Twitch</option><option value="youtube">YouTube</option><option value="tiktok">TikTok</option><option value="custom">Other (custom RTMP)</option></select>
<label>Server URL (leave empty for the default)</label>
<input name="server" placeholder="rtmp://…" autocomplete="off" autocapitalize="off">
<label>Stream key</label>
<input name="key" placeholder="Paste your stream key" autocomplete="off" autocapitalize="off" spellcheck="false">
<label>Chat channel (optional)</label>
<input name="chat" placeholder="Twitch name, or YouTube @handle / stream link" autocomplete="off" autocapitalize="off">
<button type="submit">Send to my Quest</button>
</form>
<small>This page only works while the "Send from my phone" screen is open in Casnt.</small>
</body></html>"""

    companion object {
        fun parseForm(body: String): Map<String, String> = body.split('&').mapNotNull { kv ->
            if (kv.isEmpty()) return@mapNotNull null
            val k = URLDecoder.decode(kv.substringBefore('='), "UTF-8")
            val v = URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8")
            k to v.trim()
        }.toMap()

        /** The headset's address on the Wi-Fi, e.g. 192.168.1.23. */
        fun lanIp(): String? = try {
            NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
        } catch (_: Exception) { null }
    }
}
