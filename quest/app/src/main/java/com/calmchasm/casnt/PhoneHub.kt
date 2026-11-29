package com.calmchasm.casnt

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Runs the Casnt phone page (remote, facecam, talk, keys) and keeps every open phone up to date.
 * Lives while the Casnt app or a stream is running.
 */
object PhoneHub {
    private var server: PhoneServer? = null
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    @Volatile var activityAlive = false
    /** Set by the app: start a stream (true = test) when a phone asks. */
    @Volatile var onStartRequest: ((Boolean) -> Unit)? = null
    /** Set by the app: repaint after a phone sent settings. */
    @Volatile var onPrefsChanged: (() -> Unit)? = null
    private var lastState = ""
    private val listener: () -> Unit = { pushState() }

    val running get() = server != null
    var url: String? = null
        private set

    fun start(ctx: Context) {
        if (server != null) return
        val c = ctx.applicationContext
        appCtx = c
        val prefs = Prefs(c)
        var token = prefs.str("phoneToken")
        if (token.isEmpty()) { token = PhoneServer.newToken(); prefs.setStr("phoneToken", token) }
        val ks = prefs.str("phoneKeystore").takeIf { it.isNotEmpty() }?.let { try { Base64.decode(it, Base64.NO_WRAP) } catch (_: Exception) { null } }
        val page = try { c.assets.open("phone.html").use { it.readBytes().toString(Charsets.UTF_8) } } catch (_: Exception) { return }
        val s = PhoneServer(page, token, ks, { prefs.setStr("phoneKeystore", Base64.encodeToString(it, Base64.NO_WRAP)) }, object : PhoneServer.Handler {
            override fun onOpen(c: WsConn) {
                c.send(stateJson().toString())
                val log = JSONArray()
                LiveState.chatSnapshot().takeLast(60).forEach { log.put(chatJson(it)) }
                c.send(JSONObject().put("t", "chatlog").put("list", log).toString())
            }
            override fun onText(c: WsConn, text: String) { main.post { handle(c, text) } }
            override fun onBinary(c: WsConn, data: ByteArray) { LiveService.current?.facecamFrame(data) }
            override fun onClose(c: WsConn) {}
        })
        io.execute {
            val port = try { s.start() } catch (_: Exception) { -1 }
            if (port > 0) {
                server = s
                url = PhoneServer.lanIp()?.let { "https://$it:$port/$token" }
                main.post { LiveState.listen(listener); onPrefsChanged?.invoke() }
            }
        }
    }

    fun stop() {
        val s = server ?: return
        server = null
        url = null
        main.post { LiveState.unlisten(listener) }
        io.execute { s.stop() }
    }

    /** Stops unless something still needs it. */
    fun maybeStop() { if (!activityAlive && !LiveState.running) stop() }

    fun send(o: JSONObject) {
        val s = server ?: return
        val t = o.toString()
        io.execute { s.broadcast(t) }
    }

    fun note(text: String) = send(JSONObject().put("t", "note").put("text", text))

    fun chat(m: ChatMsg) = send(JSONObject().put("t", "chat").put("m", chatJson(m)))

    fun chatJson(m: ChatMsg): JSONObject = JSONObject().put("name", m.name).put("text", m.text).put("kind", m.kind)
        .put("color", String.format("#%06X", m.color and 0xFFFFFF)).put("source", m.source)

    private fun pushState() {
        if (server == null) return
        val j = stateJson().toString()
        if (j == lastState) return
        lastState = j
        val s = server ?: return
        io.execute { s.broadcast(j) }
    }

    fun stateJson(): JSONObject {
        val st = JSONObject().put("t", "state").put("running", LiveState.running).put("status", LiveState.status)
            .put("startedAt", LiveState.startedAt).put("kbps", LiveState.kbps).put("fps", LiveState.fps).put("quality", LiveState.outLabel)
            .put("viewers", LiveState.viewers).put("mic", LiveState.mic).put("game", LiveState.game).put("tts", LiveState.tts)
            .put("recording", LiveState.recording).put("scene", LiveState.scene).put("battery", LiveState.battery)
            .put("canSend", LiveState.canSend)
        val sc = JSONArray()
        LiveState.scenes.forEach { sc.put(JSONObject().put("id", it.id).put("name", it.name)) }
        st.put("scenes", sc)
        val ds = JSONArray()
        LiveState.dests.forEach { (n, s) -> ds.put(JSONObject().put("name", n).put("status", s)) }
        st.put("dests", ds)
        LiveState.poll?.let { try { st.put("poll", JSONObject(it.toJson())) } catch (_: Exception) { } }
        return st
    }

    private fun handle(c: WsConn, text: String) {
        val m = try { JSONObject(text) } catch (_: Exception) { return }
        val ctx = appCtx ?: return
        val svc = LiveService.current
        when (m.optString("t")) {
            "hello" -> {}
            "cmd" -> {
                val d = m.optString("do")
                if (d == "golive" || d == "test") {
                    val start = onStartRequest
                    if (LiveState.running) return
                    if (start == null || !activityAlive) note("Open Casnt on your Quest to start the stream.")
                    else { start(d == "test"); note("Confirm the share prompt in your headset.") }
                } else svc?.command(d, m.optString("value")) ?: note("Not live right now.")
            }
            "poll" -> {
                val opts = m.optJSONArray("options")?.let { a -> (0 until a.length()).map { a.optString(it) } }?.filter { it.isNotBlank() } ?: emptyList()
                svc?.startPoll(m.optString("q"), opts, m.optInt("secs", 60)) ?: note("Polls work while you're live.")
            }
            "poll_end" -> svc?.endPoll()
            "poll_clear" -> svc?.clearPoll()
            "say" -> {
                val ok = svc?.sendChat(m.optString("text")) ?: false
                if (!ok) note(if (svc == null) "Not live right now." else "Couldn't send. Log in with Twitch in Casnt first.")
            }
            "cam" -> svc?.facecamOn(m.optBoolean("on"))
            "setup" -> {
                val prefs = Prefs(ctx)
                m.optString("twitchClient").takeIf { it.isNotBlank() }?.let { prefs.setStr("twitchClientId", it.trim()) }
                val dest = m.optInt("dest", 1)
                val plat = m.optString("platform").takeIf { it in setOf("twitch", "youtube", "tiktok", "custom") }
                if (dest == 2) {
                    if (plat != null) prefs.setStr("d2Platform", plat)
                    m.optString("server").takeIf { it.isNotBlank() }?.let { prefs.setStr("d2Server", it) }
                    m.optString("key").takeIf { it.isNotBlank() }?.let { prefs.setStr("d2Key", it); prefs.setFlag("d2On", true) }
                    m.optString("chat").takeIf { it.isNotBlank() }?.let { prefs.setStr("d2Chat", it) }
                } else if (m.has("platform") || m.has("key")) {
                    if (plat != null) prefs.livePlatform = plat
                    val p = prefs.livePlatform
                    m.optString("server").takeIf { it.isNotBlank() }?.let { prefs.setLiveServer(p, it) }
                    m.optString("key").takeIf { it.isNotBlank() }?.let { prefs.setLiveKey(p, it) }
                    m.optString("chat").takeIf { it.isNotBlank() }?.let { prefs.setLiveChat(p, it) }
                }
                onPrefsChanged?.invoke()
                note("✔ Saved on your Quest")
            }
        }
    }

    /** Decodes a facecam JPEG (on the calling thread). */
    fun decodeJpeg(data: ByteArray) = try { BitmapFactory.decodeByteArray(data, 0, data.size) } catch (_: Exception) { null }
}
