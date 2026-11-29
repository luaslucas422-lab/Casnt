package com.calmchasm.casnt

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Twitch login (device code: you type a short code at twitch.tv/activate on your phone), then:
 * fetch your stream key, set the stream title, read the viewer count, send chat, get follow alerts.
 * Needs a Client ID from a free app at dev.twitch.tv (client type: Public).
 */
class Twitch(private val prefs: Prefs) {
    class Device(val deviceCode: String, val userCode: String, val uri: String, val interval: Int, val expiresAt: Long)

    val clientId get() = prefs.str("twitchClientId").trim()
    val loggedIn get() = prefs.str("twitchToken").isNotEmpty() && clientId.isNotEmpty()
    val login get() = prefs.str("twitchLogin")
    val userId get() = prefs.str("twitchUserId")

    private fun http(method: String, url: String, body: String? = null, form: Boolean = false, auth: Boolean = true): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        if (auth) {
            c.setRequestProperty("Client-Id", clientId)
            c.setRequestProperty("Authorization", "Bearer ${prefs.str("twitchToken")}")
        }
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", if (form) "application/x-www-form-urlencoded" else "application/json")
            c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        try {
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            return code to text
        } finally { c.disconnect() }
    }

    /** Calls Helix, refreshing the login once if it expired. */
    private fun helix(method: String, path: String, body: String? = null): JSONObject? {
        var r = http(method, "https://api.twitch.tv/helix$path", body)
        if (r.first == 401 && refresh()) r = http(method, "https://api.twitch.tv/helix$path", body)
        if (r.first == 204) return JSONObject()
        if (r.first !in 200..299) return null
        return try { JSONObject(r.second) } catch (_: Exception) { JSONObject() }
    }

    fun startLogin(): Device? {
        if (clientId.isEmpty()) return null
        val r = http("POST", "https://id.twitch.tv/oauth2/device", "client_id=${Http.urlEncode(clientId)}&scopes=${Http.urlEncode(SCOPES)}", form = true, auth = false)
        if (r.first != 200) return null
        val o = JSONObject(r.second)
        return Device(o.getString("device_code"), o.getString("user_code"), o.optString("verification_uri", "https://www.twitch.tv/activate"),
            o.optInt("interval", 5), System.currentTimeMillis() + o.optLong("expires_in", 1800) * 1000)
    }

    /** "ok", "pending", "slow" or an error. */
    fun pollLogin(d: Device): String {
        val r = http("POST", "https://id.twitch.tv/oauth2/token",
            "client_id=${Http.urlEncode(clientId)}&scopes=${Http.urlEncode(SCOPES)}&device_code=${Http.urlEncode(d.deviceCode)}" +
                "&grant_type=urn:ietf:params:oauth:grant-type:device_code", form = true, auth = false)
        val o = try { JSONObject(r.second) } catch (_: Exception) { JSONObject() }
        if (r.first == 200 && o.has("access_token")) {
            prefs.setStr("twitchToken", o.getString("access_token"))
            prefs.setStr("twitchRefresh", o.optString("refresh_token"))
            return if (fetchMe()) "ok" else "Logged in, but couldn't read your Twitch account"
        }
        val msg = o.optString("message")
        return when {
            msg.contains("authorization_pending") -> "pending"
            msg.contains("slow_down") -> "slow"
            msg.contains("expired") -> "The code expired. Try again."
            msg.contains("denied") -> "Login was cancelled."
            else -> msg.ifEmpty { "Login failed (${r.first})" }
        }
    }

    private fun refresh(): Boolean {
        val rt = prefs.str("twitchRefresh")
        if (rt.isEmpty()) return false
        val r = http("POST", "https://id.twitch.tv/oauth2/token",
            "client_id=${Http.urlEncode(clientId)}&grant_type=refresh_token&refresh_token=${Http.urlEncode(rt)}", form = true, auth = false)
        if (r.first != 200) { logout(); return false }
        val o = JSONObject(r.second)
        prefs.setStr("twitchToken", o.getString("access_token"))
        if (o.optString("refresh_token").isNotEmpty()) prefs.setStr("twitchRefresh", o.getString("refresh_token"))
        return true
    }

    private fun fetchMe(): Boolean {
        val d = helix("GET", "/users")?.optJSONArray("data")?.optJSONObject(0) ?: return false
        prefs.setStr("twitchUserId", d.optString("id"))
        prefs.setStr("twitchLogin", d.optString("login"))
        prefs.setStr("twitchName", d.optString("display_name"))
        return true
    }

    fun logout() {
        for (k in listOf("twitchToken", "twitchRefresh", "twitchUserId", "twitchLogin", "twitchName")) prefs.setStr(k, "")
    }

    fun streamKey(): String? = helix("GET", "/streams/key?broadcaster_id=$userId")?.optJSONArray("data")?.optJSONObject(0)?.optString("stream_key")?.ifEmpty { null }

    fun channelTitle(): String? = helix("GET", "/channels?broadcaster_id=$userId")?.optJSONArray("data")?.optJSONObject(0)?.optString("title")

    fun setTitle(title: String): Boolean = helix("PATCH", "/channels?broadcaster_id=$userId", JSONObject().put("title", title).toString()) != null

    /** Viewers now, or -1 when offline / unknown. */
    fun viewers(): Int {
        val d = helix("GET", "/streams?user_id=$userId")?.optJSONArray("data") ?: return -1
        return d.optJSONObject(0)?.optInt("viewer_count", -1) ?: -1
    }

    /** Follow alerts through EventSub (needs the login). Runs until [stopped] returns true. */
    fun followLoop(onFollow: (String) -> Unit, stopped: () -> Boolean, onStatus: (String) -> Unit) {
        var url = "wss://eventsub.wss.twitch.tv/ws"
        while (!stopped()) {
            try {
                val ws = WsConn.connect(url)
                var reconnectTo: String? = null
                while (!stopped()) {
                    val m = ws.read() ?: break
                    val o = try { JSONObject(m.text ?: continue) } catch (_: Exception) { continue }
                    val type = o.optJSONObject("metadata")?.optString("message_type")
                    val payload = o.optJSONObject("payload") ?: continue
                    when (type) {
                        "session_welcome" -> {
                            val sid = payload.optJSONObject("session")?.optString("id") ?: continue
                            if (reconnectTo == null && url.endsWith("/ws")) {
                                val sub = JSONObject().put("type", "channel.follow").put("version", "2")
                                    .put("condition", JSONObject().put("broadcaster_user_id", userId).put("moderator_user_id", userId))
                                    .put("transport", JSONObject().put("method", "websocket").put("session_id", sid))
                                if (helix("POST", "/eventsub/subscriptions", sub.toString()) == null) onStatus("Twitch follow alerts need you to log in again")
                            }
                        }
                        "session_reconnect" -> { reconnectTo = payload.optJSONObject("session")?.optString("reconnect_url"); break }
                        "notification" -> payload.optJSONObject("event")?.optString("user_name")?.takeIf { it.isNotEmpty() }?.let(onFollow)
                    }
                }
                Thread { ws.close() }.start()
                url = reconnectTo ?: "wss://eventsub.wss.twitch.tv/ws"
                if (reconnectTo != null) continue
            } catch (_: Exception) { }
            if (stopped()) break
            try { Thread.sleep(10_000) } catch (_: InterruptedException) { break }
            url = "wss://eventsub.wss.twitch.tv/ws"
        }
    }

    companion object {
        const val SCOPES = "channel:read:stream_key channel:manage:broadcast chat:read chat:edit moderator:read:followers"
    }
}
