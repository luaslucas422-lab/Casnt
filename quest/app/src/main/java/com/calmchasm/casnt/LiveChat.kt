package com.calmchasm.casnt

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Picks the chat reader for a Go Live destination. */
object LiveChat {
    fun create(prefs: Prefs, platform: String, channel: String, onMsg: (ChatMsg) -> Unit, onStatus: (String) -> Unit,
               onViewers: (Int) -> Unit = {}): ChatSource? {
        val ch = channel.trim()
        fun twitch(name: String): TwitchChat {
            val tw = Twitch(prefs)
            return if (tw.loggedIn) TwitchChat(name.ifBlank { tw.login }, onMsg, onStatus, login = tw.login, token = prefs.str("twitchToken"))
            else TwitchChat(name, onMsg, onStatus)
        }
        return when (platform) {
            "twitch" -> twitch(ch)
            "youtube" -> YouTubeChat(ch, onMsg, onStatus, onViewers)
            "tiktok" -> if (prefs.tiktokDirect && ch.isNotBlank()) TikTokAuto(prefs, ch, onMsg, onStatus, onViewers) else TikTokPcChat(prefs, onMsg, onStatus)
            else -> when {
                ch.isEmpty() -> null
                ch.contains("youtu", true) || (ch.startsWith("@") && !ch.contains("tiktok", true)) -> YouTubeChat(ch, onMsg, onStatus, onViewers)
                ch.contains("tiktok", true) -> TikTokAuto(prefs, ch, onMsg, onStatus, onViewers)
                else -> twitch(ch)
            }
        }
    }
}

/** TikTok chat read on the Quest, switching to Casnt on the PC if direct mode stops working. */
class TikTokAuto(private val prefs: Prefs, user: String, private val onMsg: (ChatMsg) -> Unit, private val onStatus: (String) -> Unit,
                 onViewers: (Int) -> Unit) : ChatSource {
    @Volatile private var pc: TikTokPcChat? = null
    @Volatile private var stopped = false
    private val direct = TikTokDirect(user, prefs.str("eulerKey"), onMsg, onStatus, onViewers) { why ->
        if (stopped) return@TikTokDirect
        val p = TikTokPcChat(prefs, onMsg) { st -> onStatus("$why. $st") }
        pc = p
        p.start()
    }

    override fun start() = direct.start()
    override fun stop() { stopped = true; direct.stop(); pc?.stop() }
}

/**
 * Reads YouTube live chat the way the youtube.com chat popout does (no API key or login).
 * YouTube can change this at any time; if it does, chat stops but the stream keeps going.
 */
class YouTubeChat(private val input: String, private val onMsg: (ChatMsg) -> Unit, private val onStatus: (String) -> Unit,
                  private val onViewers: (Int) -> Unit = {}) : ChatSource {
    private var lastViewers = 0L

    private fun checkViewers(id: String) {
        if (System.currentTimeMillis() - lastViewers < 60_000L) return
        lastViewers = System.currentTimeMillis()
        try {
            val page = http("https://www.youtube.com/watch?v=$id")
            Regex("\"text\":\"([\\d,. ]+)\"\\},\\{\"text\":\" watching( now)?\"").find(page)?.groupValues?.get(1)
                ?.filter { it.isDigit() }?.toIntOrNull()?.let(onViewers)
        } catch (_: Exception) { }
    }
    @Volatile private var stopped = false

    override fun start() {
        if (input.isBlank()) { onStatus("Type your YouTube @handle or stream link to see chat"); return }
        Thread({ loop() }, "casnt-youtube-chat").apply { isDaemon = true }.start()
    }

    override fun stop() { stopped = true }

    private fun nap(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) { } }

    private fun http(url: String, post: String? = null): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36")
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        c.setRequestProperty("Cookie", "SOCS=CAI; CONSENT=YES+1") // skip the EU consent page
        if (post != null) {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(post.toByteArray(Charsets.UTF_8)) }
        }
        try {
            return c.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally { c.disconnect() }
    }

    private fun resolveVideo(): String? {
        YouTubeLinks.videoId(input)?.let { return it }
        val page = YouTubeLinks.livePage(input) ?: return null
        return try { YouTubeLinks.idFromLivePage(http(page)) } catch (_: Exception) { null }
    }

    private fun loop() {
        while (!stopped) {
            try {
                onStatus("Looking for your YouTube stream…")
                val id = resolveVideo()
                if (id == null) {
                    onStatus(if (YouTubeLinks.livePage(input) == null && YouTubeLinks.videoId(input) == null)
                        "That doesn't look like a YouTube @handle or link" else "Waiting for your YouTube stream to show up…")
                    nap(15_000); continue
                }
                val page = http("https://www.youtube.com/live_chat?is_popout=1&v=$id")
                val data = YouTubeLinks.jsonAfter(page, "ytInitialData")?.let { JSONObject(it) }
                val apiKey = YouTubeLinks.find(page, "INNERTUBE_API_KEY")
                val version = YouTubeLinks.find(page, "INNERTUBE_CONTEXT_CLIENT_VERSION") ?: "2.20241120.01.00"
                var cont = data?.optJSONObject("contents")?.optJSONObject("liveChatRenderer")?.optJSONArray("continuations")?.let { next(it) }?.first
                if (cont == null) { onStatus("Chat isn't on for this YouTube stream yet"); nap(15_000); continue }
                onStatus("Reading YouTube chat")
                val endpoint = "https://www.youtube.com/youtubei/v1/live_chat/get_live_chat?prettyPrint=false" + (apiKey?.let { "&key=$it" } ?: "")
                var fails = 0
                while (!stopped && cont != null) {
                    val body = JSONObject()
                        .put("context", JSONObject().put("client", JSONObject().put("clientName", "WEB").put("clientVersion", version).put("hl", "en")))
                        .put("continuation", cont)
                    val r = try { JSONObject(http(endpoint, body.toString())).also { fails = 0 } } catch (e: Exception) {
                        if (++fails >= 4) break
                        nap(3000); continue
                    }
                    val lc = r.optJSONObject("continuationContents")?.optJSONObject("liveChatContinuation") ?: break
                    lc.optJSONArray("actions")?.let { actions -> for (i in 0 until actions.length()) parseAction(actions.optJSONObject(i)) }
                    val n = lc.optJSONArray("continuations")?.let { next(it) } ?: break
                    cont = n.first
                    checkViewers(id)
                    nap(n.second.coerceIn(1000L, 6000L))
                }
                if (!stopped) { onStatus("YouTube chat ended. Checking again…"); nap(10_000) }
            } catch (_: Exception) {
                if (!stopped) { onStatus("Couldn't read YouTube chat. Retrying…"); nap(15_000) }
            }
        }
    }

    /** The next continuation token + how long YouTube asks us to wait. */
    private fun next(arr: JSONArray): Pair<String, Long>? {
        val o = arr.optJSONObject(0) ?: return null
        for (k in listOf("invalidationContinuationData", "timedContinuationData", "reloadContinuationData", "liveChatReplayContinuationData")) {
            val c = o.optJSONObject(k) ?: continue
            val token = c.optString("continuation").takeIf { it.isNotEmpty() } ?: continue
            return token to c.optLong("timeoutMs", 3000L)
        }
        return null
    }

    private fun runs(o: JSONObject?): String {
        val r = o?.optJSONArray("runs") ?: return o?.optString("simpleText").orEmpty()
        val sb = StringBuilder()
        for (i in 0 until r.length()) {
            val run = r.optJSONObject(i) ?: continue
            when {
                run.has("text") -> sb.append(run.optString("text"))
                run.has("emoji") -> {
                    val e = run.optJSONObject("emoji")
                    if (e?.optBoolean("isCustomEmoji") == true) sb.append(e.optJSONArray("shortcuts")?.optString(0) ?: "")
                    else sb.append(e?.optString("emojiId").orEmpty())
                }
            }
        }
        return sb.toString()
    }

    private fun parseAction(a: JSONObject?) {
        val item = a?.optJSONObject("addChatItemAction")?.optJSONObject("item") ?: return
        fun author(r: JSONObject) = r.optJSONObject("authorName")?.optString("simpleText").orEmpty().removePrefix("@").ifEmpty { "Someone" }
        item.optJSONObject("liveChatTextMessageRenderer")?.let { r ->
            val name = author(r)
            onMsg(ChatMsg("youtube", name, runs(r.optJSONObject("message")), ChatColors.forName(name)))
            return
        }
        item.optJSONObject("liveChatPaidMessageRenderer")?.let { r ->
            val name = author(r)
            val amount = r.optJSONObject("purchaseAmountText")?.optString("simpleText").orEmpty()
            val said = runs(r.optJSONObject("message"))
            onMsg(ChatMsg("youtube", name, "sent a $amount Super Chat" + if (said.isNotBlank()) ": $said" else "", ChatColors.forName(name), "superchat", Money.parse(amount)))
            return
        }
        item.optJSONObject("liveChatPaidStickerRenderer")?.let { r ->
            val name = author(r)
            val amount = r.optJSONObject("purchaseAmountText")?.optString("simpleText").orEmpty()
            onMsg(ChatMsg("youtube", name, "sent a $amount Super Sticker", ChatColors.forName(name), "superchat", Money.parse(amount)))
            return
        }
        item.optJSONObject("liveChatMembershipItemRenderer")?.let { r ->
            val name = author(r)
            val what = runs(r.optJSONObject("headerSubtext")).ifEmpty { "became a member!" }
            onMsg(ChatMsg("youtube", name, what, ChatColors.forName(name), "member"))
        }
    }
}

/** TikTok chat comes from Casnt's TikTok LIVE tab on the PC (TikTok has no public chat feed). */
class TikTokPcChat(private val prefs: Prefs, private val onMsg: (ChatMsg) -> Unit, private val onStatus: (String) -> Unit) : ChatSource {
    @Volatile private var stopped = false
    @Volatile private var panel: Panel? = null

    override fun start() {
        Thread({ loop() }, "casnt-tiktok-chat").apply { isDaemon = true }.start()
    }

    override fun stop() {
        stopped = true
        panel?.close()
    }

    private fun loop() {
        while (!stopped) {
            val pcs = prefs.pcs()
            val pc = pcs.firstOrNull { it.pcId == prefs.lastPcId } ?: pcs.firstOrNull()
            if (pc == null) { onStatus("TikTok chat needs Casnt on a paired PC (TikTok LIVE tab)"); return }
            var down = false
            val p = Panel(prefs, { m -> onPcMsg(m) }, { down = true })
            val r = try { p.open(pc) } catch (_: Exception) { Connector.Result.NotFound }
            if (r is Connector.Result.Ok) {
                panel = p
                p.send(JSONObject().put("t", "tiktok_subscribe"))
                onStatus("TikTok chat via ${pc.pcName}")
                while (!stopped && !down) try { Thread.sleep(500) } catch (_: InterruptedException) { break }
                p.close()
                if (stopped) return
                onStatus("Lost ${pc.pcName}. TikTok chat will come back when it's reachable.")
            } else onStatus("For TikTok chat, open Casnt on ${pc.pcName} (TikTok LIVE tab)")
            try { Thread.sleep(10_000) } catch (_: InterruptedException) { return }
        }
    }

    private fun onPcMsg(m: JSONObject) {
        when (m.optString("t")) {
            "tiktok_status" -> {
                val st = m.optString("status")
                val user = m.optString("username")
                onStatus(when (st) {
                    "live" -> "TikTok chat for @$user"
                    "waiting" -> "Your PC is waiting for @$user to go LIVE"
                    "connecting" -> "Your PC is connecting to TikTok…"
                    else -> if (user.isBlank()) "Set your TikTok @username in Casnt on your PC (TikTok LIVE tab)" else "Connect TikTok LIVE in Casnt on your PC"
                })
            }
            "tiktok_feed" -> {
                val it = m.optJSONObject("item") ?: return
                val name = it.optString("name").ifEmpty { "Someone" }
                val color = ChatColors.forName(name)
                val msg = when (it.optString("type")) {
                    "chat" -> ChatMsg("tiktok", name, it.optString("text"), color)
                    "gift" -> ChatMsg("tiktok", name, "sent ${if (it.optInt("count") > 1) "${it.optInt("count")}× " else ""}${it.optString("gift")}", color, "gift")
                    "follow" -> ChatMsg("tiktok", name, "followed!", color, "follow")
                    "subscribe" -> ChatMsg("tiktok", name, "subscribed!", color, "sub")
                    else -> null
                }
                msg?.let(onMsg)
            }
        }
    }
}
