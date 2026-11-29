package com.calmchasm.casnt

import java.net.HttpURLConnection
import java.net.URL

/**
 * Reads TikTok LIVE chat, gifts, follows, subs and the viewer count right on the Quest.
 * TikTok has no public API for this: like the TikTok-Live-Connector library, it asks the
 * Euler Stream sign server for a signed connection, then reads TikTok's own WebSocket.
 * It's unofficial and can stop working when TikTok changes things; Casnt then falls back to the PC.
 */
class TikTokDirect(
    username: String,
    private val apiKey: String,
    private val onMsg: (ChatMsg) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onViewers: (Int) -> Unit,
    /** Called when direct mode can't work, so the caller can switch to the PC. */
    private val onGiveUp: (String) -> Unit,
) : ChatSource {
    private val user = username.trim().removePrefix("@").substringAfter("tiktok.com/@").substringBefore('/').substringBefore('?')
    @Volatile private var stopped = false
    @Volatile private var ws: WsConn? = null
    private val cookies = LinkedHashMap<String, String>()

    override fun start() {
        if (user.isEmpty()) { onGiveUp("Type your TikTok @username to read chat"); return }
        Thread({ loop() }, "casnt-tiktok-direct").apply { isDaemon = true }.start()
    }

    override fun stop() {
        stopped = true
        val w = ws
        Thread({ w?.close() }, "casnt-tiktok-close").start()
    }

    private fun nap(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) { } }

    private class Resp(val code: Int, val body: ByteArray, val headers: Map<String, List<String>>)

    private fun get(url: String, extra: Map<String, String> = emptyMap()): Resp {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", UA)
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        if (cookies.isNotEmpty()) c.setRequestProperty("Cookie", cookieHeader())
        for ((k, v) in extra) c.setRequestProperty(k, v)
        try {
            val code = c.responseCode
            val body = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes() } ?: ByteArray(0)
            c.headerFields["Set-Cookie"]?.forEach { takeCookie(it) }
            return Resp(code, body, c.headerFields.filterKeys { it != null }.mapKeys { it.key.lowercase() })
        } finally { c.disconnect() }
    }

    private fun takeCookie(setCookie: String) {
        val nv = setCookie.substringBefore(';')
        val k = nv.substringBefore('=').trim()
        if (k.isNotEmpty() && k != "sessionid") cookies[k] = nv.substringAfter('=', "").trim()
    }

    private fun cookieHeader() = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

    private fun loop() {
        var fails = 0
        while (!stopped) {
            try {
                onStatus("TikTok: finding @$user's LIVE…")
                val page = get("https://www.tiktok.com/@$user/live")
                val html = page.body.toString(Charsets.UTF_8)
                val roomId = Regex("\"roomId\":\"(\\d{6,})\"").find(html)?.groupValues?.get(1)
                    ?: Regex("room_id=(\\d{6,})").find(html)?.groupValues?.get(1)
                if (roomId == null) { onStatus("TikTok: waiting for @$user to go LIVE…"); nap(20_000); continue }

                val q = "client=ttlive-node&cursor=&user_agent=${Http.urlEncode(UA)}&client_enter=true&platform=web" +
                    if (apiKey.isNotBlank()) "&apiKey=${Http.urlEncode(apiKey)}" else ""
                val sign = get("https://api.eulerstream.com/webcast/rooms/$roomId/connect?$q",
                    if (apiKey.isNotBlank()) mapOf("x-api-key" to apiKey) else emptyMap())
                when (sign.code) {
                    200 -> {}
                    429 -> { onStatus("TikTok: the sign server is busy. Trying again in a minute…"); nap(60_000); continue }
                    402, 401, 403 -> { onGiveUp("TikTok direct needs a free Euler Stream API key (Settings) or Casnt on your PC"); return }
                    else -> throw java.io.IOException("sign server ${sign.code}")
                }
                sign.headers["x-set-tt-cookie"]?.forEach { takeCookie(it) }
                val room = sign.headers["x-room-id"]?.firstOrNull() ?: roomId
                val fetch = Pb(sign.body)
                handleFetch(fetch, initial = true)
                val cursor = fetch.str(2)
                val ext = fetch.str(5)
                val push = fetch.str(10)
                if (push.isEmpty()) throw java.io.IOException("no push server")
                val params = LinkedHashMap(WS_PARAMS)
                params["compress"] = "gzip"; params["room_id"] = room; params["internal_ext"] = ext; params["cursor"] = cursor
                for (e in fetch.all(7)) { val p = Pb(e); val k = p.str(1); val v = p.str(2); if (k.isNotEmpty() && v.isNotEmpty()) params[k] = v }
                val url = push + "?" + params.entries.joinToString("&") { "${it.key}=${Http.urlEncode(it.value)}" } + "&version_code=270000"
                val conn = WsConn.connect(url, mapOf("User-Agent" to UA, "Cookie" to cookieHeader(), "Origin" to "https://www.tiktok.com"))
                ws = conn
                fails = 0
                onStatus("TikTok chat for @$user (direct)")
                enterRoom(conn, room)
                val roomL = room.toLongOrNull() ?: 0L
                var seq = 1L
                val hb = Thread({
                    while (conn.open && !stopped) {
                        nap(10_000)
                        val beat = Pb.Writer().long(1, roomL).long(2, seq++).build()
                        conn.send(frame(payloadType = "hb", payload = beat))
                    }
                }, "casnt-tiktok-hb").apply { isDaemon = true }
                hb.start()
                while (!stopped) {
                    val m = conn.read() ?: break
                    m.data?.let { onFrame(conn, it) }
                }
                conn.close()
                if (!stopped) onStatus("TikTok: connection dropped. Reconnecting…")
            } catch (e: Exception) {
                if (stopped) return
                if (++fails >= 3) { onGiveUp("TikTok direct isn't working right now (${e.message ?: "error"})"); return }
                onStatus("TikTok: couldn't connect. Retrying…")
            }
            nap(5000)
        }
    }

    private fun frame(logId: Long = 0, payloadType: String, payload: ByteArray): ByteArray {
        val w = Pb.Writer()
        if (logId != 0L) w.long(2, logId)
        return w.str(6, "pb").str(7, payloadType).bytes(8, payload).build()
    }

    private fun enterRoom(conn: WsConn, room: String) {
        val enter = Pb.Writer().long(1, room.toLongOrNull() ?: 0L).str(2, "").str(3, "").long(4, 12).str(5, "audience")
            .str(6, "").long(7, 0).long(8, System.currentTimeMillis() * 1000 + (Math.random() * 1000).toLong()).str(9, "0").bool(10, false).build()
        conn.send(frame(payloadType = "im_enter_room", payload = enter))
    }

    private fun onFrame(conn: WsConn, data: ByteArray) {
        val f = Pb(data)
        if (f.str(7) != "msg") return
        var payload = f.bytes(8) ?: return
        if (payload.size > 2 && payload[0] == 0x1F.toByte() && payload[1] == 0x8B.toByte()) payload = Http.gunzip(payload)
        val r = Pb(payload)
        if (r.long(9) != 0L) {
            val ext = r.str(5)
            if (ext.isNotEmpty()) conn.send(frame(f.long(2), "ack", ext.toByteArray(Charsets.UTF_8)))
        }
        handleFetch(r, initial = false)
    }

    private fun name(u: Pb?): String = u?.str(3)?.ifBlank { null } ?: u?.str(38)?.ifBlank { null } ?: "Someone"

    private fun handleFetch(r: Pb, initial: Boolean) {
        for (raw in r.all(1)) {
            val m = Pb(raw)
            val p = m.bytes(2)?.let { Pb(it) } ?: continue
            if (initial && m.str(1) != "WebcastRoomUserSeqMessage") continue // skip old chat from before we joined
            when (m.str(1)) {
                "WebcastChatMessage" -> { val n = name(p.msg(2)); onMsg(ChatMsg("tiktok", n, p.str(3), ChatColors.forName(n))) }
                "WebcastGiftMessage" -> {
                    val g = p.msg(15)
                    val combo = g?.long(11) == 1L
                    if (combo && p.long(9) == 0L) continue // wait for the end of a combo
                    val n = name(p.msg(7))
                    val count = maxOf(1L, p.long(5))
                    val giftName = g?.str(16)?.ifBlank { null } ?: "a gift"
                    val diamonds = (g?.long(12) ?: 0L) * count
                    onMsg(ChatMsg("tiktok", n, "sent ${if (count > 1) "$count× " else ""}$giftName${if (diamonds > 0) " ($diamonds 💎)" else ""}", ChatColors.forName(n), "gift", amount = diamonds.toDouble()))
                }
                "WebcastSocialMessage" -> if (p.long(4) == 1L) { val n = name(p.msg(2)); onMsg(ChatMsg("tiktok", n, "followed!", ChatColors.forName(n), "follow")) }
                "WebcastSubNotifyMessage" -> { val n = name(p.msg(2)); onMsg(ChatMsg("tiktok", n, "subscribed!", ChatColors.forName(n), "sub")) }
                "WebcastRoomUserSeqMessage" -> onViewers(p.long(3).toInt())
            }
        }
    }

    companion object {
        const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val WS_PARAMS = linkedMapOf(
            "version_code" to "180800", "aid" to "1988", "app_language" to "en", "app_name" to "tiktok_web",
            "browser_platform" to "Win32", "browser_language" to "en-US", "browser_name" to "Mozilla",
            "browser_version" to UA.substringAfter("Mozilla/"), "browser_online" to "true", "cookie_enabled" to "true",
            "tz_name" to "Europe/London", "device_platform" to "web", "identity" to "audience", "live_id" to "12",
            "webcast_language" to "en", "ws_direct" to "0", "sup_ws_ds_opt" to "1", "update_version_code" to "2.0.0",
            "did_rule" to "3", "screen_height" to "1080", "screen_width" to "1920", "heartbeat_duration" to "0",
            "resp_content_type" to "protobuf", "history_comment_count" to "6", "client_enter" to "1",
            "last_rtt" to (100 + (Math.random() * 100).toInt()).toString(),
        )
    }
}
