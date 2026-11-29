package com.calmchasm.casnt

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocketFactory

// Go Live chat: the parts with no Android imports (so they can be tested on a normal JVM).

/**
 * One chat line or event. [kind] is "chat", or an event: "follow", "sub", "gift", "raid",
 * "member", "superchat".
 */
data class ChatMsg(
    val source: String,
    val name: String,
    val text: String,
    val color: Int,
    val kind: String = "chat",
    /** Bits, diamonds or money for gifts (for the top gifter board). */
    val amount: Double = 0.0,
    val at: Long = System.currentTimeMillis(),
) {
    val isEvent get() = kind != "chat"
}

/** Something that reads a live chat. */
interface ChatSource {
    fun start()
    fun stop()
}

object ChatColors {
    private val palette = intArrayOf(0xFFFF6B6B.toInt(), 0xFF4FC3F7.toInt(), 0xFF81C784.toInt(), 0xFFFFD54F.toInt(),
        0xFFBA68C8.toInt(), 0xFFFF8A65.toInt(), 0xFF4DD0E1.toInt(), 0xFFF06292.toInt(), 0xFFAED581.toInt())

    fun forName(name: String) = palette[Math.floorMod(name.lowercase().hashCode(), palette.size)]

    /** "#RRGGBB" → ARGB, or null. */
    fun hex(s: String?): Int? {
        val h = s?.trim()?.removePrefix("#") ?: return null
        if (h.length != 6) return null
        return h.toLongOrNull(16)?.let { (0xFF000000 or it).toInt() }
    }
}

/** A parsed IRC line (with IRCv3 tags), as Twitch sends them. */
data class IrcLine(val tags: Map<String, String>, val prefix: String, val command: String, val params: List<String>) {
    val nick get() = prefix.substringBefore('!')
    val trailing get() = params.lastOrNull() ?: ""

    companion object {
        private fun unescape(v: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < v.length) {
                val c = v[i]
                if (c == '\\' && i + 1 < v.length) {
                    when (v[i + 1]) { 's' -> sb.append(' '); ':' -> sb.append(';'); '\\' -> sb.append('\\'); 'r' -> sb.append('\r'); 'n' -> sb.append('\n'); else -> sb.append(v[i + 1]) }
                    i += 2
                } else { sb.append(c); i++ }
            }
            return sb.toString()
        }

        fun parse(raw: String): IrcLine? {
            var rest = raw.trimEnd('\r', '\n')
            if (rest.isEmpty()) return null
            val tags = HashMap<String, String>()
            if (rest.startsWith("@")) {
                val sp = rest.indexOf(' ').takeIf { it > 0 } ?: return null
                for (t in rest.substring(1, sp).split(';')) {
                    val eq = t.indexOf('=')
                    if (eq < 0) tags[t] = "" else tags[t.substring(0, eq)] = unescape(t.substring(eq + 1))
                }
                rest = rest.substring(sp + 1).trimStart()
            }
            var prefix = ""
            if (rest.startsWith(":")) {
                val sp = rest.indexOf(' ').takeIf { it > 0 } ?: return null
                prefix = rest.substring(1, sp)
                rest = rest.substring(sp + 1).trimStart()
            }
            val params = mutableListOf<String>()
            val trailingAt = rest.indexOf(" :")
            val head = if (trailingAt >= 0) rest.substring(0, trailingAt) else rest
            val parts = head.split(' ').filter { it.isNotEmpty() }
            if (parts.isEmpty()) return null
            params.addAll(parts.drop(1))
            if (trailingAt >= 0) params.add(rest.substring(trailingAt + 2))
            return IrcLine(tags, prefix, parts[0].uppercase(), params)
        }
    }
}

/** Twitch chat: turns IRC lines into chat messages and events. */
object TwitchParse {
    fun toChat(l: IrcLine): ChatMsg? {
        val name = l.tags["display-name"]?.takeIf { it.isNotBlank() } ?: l.tags["login"] ?: l.nick
        val color = ChatColors.hex(l.tags["color"]) ?: ChatColors.forName(name)
        return when (l.command) {
            "PRIVMSG" -> {
                var text = l.trailing
                if (text.startsWith("\u0001ACTION ") && text.endsWith("\u0001")) text = text.substring(8, text.length - 1)
                val bits = l.tags["bits"]?.toIntOrNull()
                if (bits != null && bits > 0) ChatMsg("twitch", name, "cheered $bits bits${if (text.isNotBlank()) ": $text" else ""}", color, "gift", bits.toDouble())
                else ChatMsg("twitch", name, text, color)
            }
            "USERNOTICE" -> {
                val sys = l.tags["system-msg"]?.trim().orEmpty()
                val said = if (l.params.size >= 2) l.trailing else ""
                val kind = when (l.tags["msg-id"]) {
                    "sub", "resub", "subgift", "submysterygift", "giftpaidupgrade", "anongiftpaidupgrade", "primepaidupgrade" -> "sub"
                    "raid" -> "raid"
                    else -> return null
                }
                val text = (sys.ifEmpty { if (kind == "raid") "is raiding!" else "subscribed!" }) + if (said.isNotBlank()) " — $said" else ""
                ChatMsg("twitch", name, text.removePrefix("$name "), color, kind)
            }
            else -> null
        }
    }
}

/** Reads a Twitch channel's chat anonymously (no login needed). */
class TwitchChat(
    channel: String,
    private val onMsg: (ChatMsg) -> Unit,
    private val onStatus: (String) -> Unit,
    private val host: String = "irc.chat.twitch.tv",
    private val port: Int = 6697,
    private val secure: Boolean = true,
    /** With a Twitch login, chat can also be sent. */
    private val login: String = "",
    private val token: String = "",
) : ChatSource {
    @Volatile private var writer: OutputStreamWriter? = null
    val canSend get() = token.isNotEmpty() && login.isNotEmpty()

    /** Sends [text] to the channel's chat (needs the login). */
    fun send(text: String): Boolean {
        val w = writer ?: return false
        if (!canSend) return false
        val clean = text.replace('\r', ' ').replace('\n', ' ').trim().take(480)
        if (clean.isEmpty()) return false
        return try { synchronized(w) { w.write("PRIVMSG #$chan :$clean\r\n"); w.flush() }; true } catch (_: Exception) { false }
    }
    private val chan = channel.trim().removePrefix("#").removePrefix("@").substringAfterLast("twitch.tv/").substringBefore('/').lowercase()
    @Volatile private var stopped = false
    @Volatile private var socket: Socket? = null

    override fun start() {
        if (chan.isEmpty()) { onStatus("Type your Twitch channel name to see chat"); return }
        Thread({ loop() }, "casnt-twitch-chat").apply { isDaemon = true }.start()
    }

    override fun stop() {
        stopped = true
        val s = socket
        Thread({ try { s?.close() } catch (_: Exception) { } }, "casnt-twitch-close").start()
    }

    private fun loop() {
        var wait = 2000L
        while (!stopped) {
            try {
                onStatus("Connecting to Twitch chat…")
                val s = if (secure) SSLSocketFactory.getDefault().createSocket() else Socket()
                s.connect(InetSocketAddress(host, port), 8000)
                s.soTimeout = 6 * 60_000 // Twitch pings every ~5 minutes
                socket = s
                val w = OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8)
                fun send(line: String) { synchronized(w) { w.write(line + "\r\n"); w.flush() } }
                send("CAP REQ :twitch.tv/tags twitch.tv/commands")
                if (canSend) { send("PASS oauth:$token"); send("NICK ${login.lowercase()}") }
                else { send("PASS SCHMOOPIIE"); send("NICK justinfan${10000 + (Math.random() * 80000).toInt()}") }
                writer = w
                send("JOIN #$chan")
                val r = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                while (!stopped) {
                    val raw = r.readLine() ?: break
                    val l = IrcLine.parse(raw) ?: continue
                    when (l.command) {
                        "PING" -> send("PONG :${l.trailing}")
                        "JOIN" -> { onStatus("Reading chat for twitch.tv/$chan"); wait = 2000L }
                        "RECONNECT" -> break
                        "NOTICE" -> if (l.trailing.isNotBlank()) onStatus("Twitch: ${l.trailing}")
                        else -> TwitchParse.toChat(l)?.let(onMsg)
                    }
                }
            } catch (_: Exception) {
            }
            try { socket?.close() } catch (_: Exception) { }
            if (stopped) break
            onStatus("Twitch chat disconnected. Retrying…")
            try { Thread.sleep(wait) } catch (_: InterruptedException) { break }
            wait = minOf(wait * 2, 30_000L)
        }
    }
}

/** Works out a YouTube video id from a link, or the /live page to look it up from. */
object YouTubeLinks {
    private val ID = Regex("^[A-Za-z0-9_-]{11}$")
    private val IN_URL = Regex("(?:[?&]v=|youtu\\.be/|/live/|/shorts/|/embed/)([A-Za-z0-9_-]{11})")
    private val CANONICAL = Regex("<link rel=\"canonical\" href=\"https://www\\.youtube\\.com/watch\\?v=([A-Za-z0-9_-]{11})\"")

    /** A video id if [input] already names one. */
    fun videoId(input: String): String? {
        val s = input.trim()
        IN_URL.find(s)?.let { return it.groupValues[1] }
        if (ID.matches(s) && !s.startsWith("UC")) return s
        return null
    }

    /** The channel's /live page (it points at the current stream), or null. */
    fun livePage(input: String): String? {
        val s = input.trim().removeSuffix("/")
        if (s.isEmpty()) return null
        val handle = Regex("youtube\\.com/(@[^/?#]+|channel/UC[A-Za-z0-9_-]{22}|c/[^/?#]+|user/[^/?#]+)").find(s)?.groupValues?.get(1)
        return when {
            handle != null -> "https://www.youtube.com/$handle/live"
            s.startsWith("@") -> "https://www.youtube.com/${s.substringBefore(' ')}/live"
            s.startsWith("UC") && s.length == 24 -> "https://www.youtube.com/channel/$s/live"
            Regex("^[A-Za-z0-9_.-]{3,30}$").matches(s) -> "https://www.youtube.com/@$s/live"
            else -> null
        }
    }

    fun idFromLivePage(html: String): String? = CANONICAL.find(html)?.groupValues?.get(1)

    /** Cuts the JSON object that follows [marker] (like ytInitialData) out of a page. */
    fun jsonAfter(page: String, marker: String): String? {
        val m = page.indexOf(marker)
        if (m < 0) return null
        val start = page.indexOf('{', m)
        if (start < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until page.length) {
            val c = page[i]
            if (inStr) {
                if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false
            } else when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return page.substring(start, i + 1) }
            }
        }
        return null
    }

    fun find(page: String, key: String): String? = Regex("\"$key\"\\s*:\\s*\"([^\"]+)\"").find(page)?.groupValues?.get(1)
}
