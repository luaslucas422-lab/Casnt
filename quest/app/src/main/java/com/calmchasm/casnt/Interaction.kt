package com.calmchasm.casnt

// Viewer interaction for Go Live: polls, !commands, top gifters, the events ticker, spam filtering
// and spotting hype moments for auto-clips. No Android imports, so it's testable on a JVM.

object Money {
    /** "$5.00" / "€2,50" / "₹100" → 5.0 / 2.5 / 100.0 */
    fun parse(s: String): Double {
        val digits = s.filter { it.isDigit() || it == '.' || it == ',' }
        if (digits.isEmpty()) return 0.0
        val norm = if (digits.contains(',') && !digits.contains('.') && digits.substringAfterLast(',').length == 2) digits.replace(',', '.') else digits.replace(",", "")
        return norm.toDoubleOrNull() ?: 0.0
    }
}

/** A chat poll: viewers vote by typing 1, 2, 3… (or the option's text). One vote each. */
class Poll(val question: String, val options: List<String>, val endsAt: Long) {
    private val votes = HashMap<String, Int>()
    val counts = IntArray(options.size)
    var closed = false
        private set

    val total get() = counts.sum()
    val open get() = !closed && System.currentTimeMillis() < endsAt

    /** Counts [text] from [user] if it's a vote. Returns true if it was. */
    @Synchronized fun vote(user: String, text: String): Boolean {
        if (!open) return false
        val t = text.trim().removePrefix("!").removePrefix("#").lowercase()
        var idx = t.toIntOrNull()?.minus(1) ?: options.indexOfFirst { it.lowercase() == t }
        if (idx !in options.indices) {
            if (t.length == 1 && t[0] in 'a'..'z') idx = t[0] - 'a' else return false
            if (idx !in options.indices) return false
        }
        val key = user.lowercase()
        if (votes.containsKey(key)) return false
        votes[key] = idx
        counts[idx]++
        return true
    }

    fun close() { closed = true }

    fun winner(): Int? = if (total == 0) null else counts.indices.maxByOrNull { counts[it] }

    fun toJson(): String {
        val opts = options.indices.joinToString(",") { "{\"text\":${q(options[it])},\"votes\":${counts[it]}}" }
        return "{\"question\":${q(question)},\"options\":[$opts],\"endsAt\":$endsAt,\"open\":$open}"
    }

    companion object {
        fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").map { if (it < ' ') ' ' else it }.joinToString("") + "\""
    }
}

/** !commands: "!discord" → "discord.gg/abc". */
class Commands(entries: Map<String, String>) {
    private val map = entries.mapKeys { "!" + it.key.trim().removePrefix("!").lowercase() }.filterKeys { it.length > 1 }
    private val lastUsed = HashMap<String, Long>()

    /** The reply for a chat line, or null. Each command has a 15 s cooldown so chat can't spam it. */
    @Synchronized fun match(text: String, now: Long = System.currentTimeMillis()): Pair<String, String>? {
        val word = text.trim().substringBefore(' ').lowercase()
        if (!word.startsWith("!")) return null
        val reply = map[word] ?: return null
        if (now - (lastUsed[word] ?: 0L) < 15_000L) return null
        lastUsed[word] = now
        return word to reply
    }

    companion object {
        /** "!discord = discord.gg/x" lines → map. */
        fun parse(text: String): Map<String, String> = text.lines().mapNotNull { line ->
            val i = line.indexOfAny(charArrayOf('=', ':'))
            if (i <= 0) null else line.substring(0, i).trim().removePrefix("!") to line.substring(i + 1).trim()
        }.filter { it.first.isNotEmpty() && it.second.isNotEmpty() }.toMap()
    }
}

/** Who gave the most this stream (bits, diamonds or Super Chat money; otherwise gift count). */
class Leaderboard {
    private val totals = LinkedHashMap<String, Double>()

    @Synchronized fun add(name: String, amount: Double) {
        totals[name] = (totals[name] ?: 0.0) + if (amount > 0) amount else 1.0
    }

    @Synchronized fun top(n: Int = 3): List<Pair<String, Double>> = totals.entries.sortedByDescending { it.value }.take(n).map { it.key to it.value }

    @Synchronized fun clear() = totals.clear()
}

/** Decides what not to read aloud. */
class ChatFilter(blocked: String) {
    private val words = blocked.split(',', '\n').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    private val link = Regex("\\S*(https?://|www\\.)\\S*|\\b[a-z0-9-]+\\.(com|net|gg|tv|ly|io|xyz|co|org)\\b\\S*", RegexOption.IGNORE_CASE)

    fun hasLink(t: String) = link.containsMatchIn(t)
    fun blocked(t: String): Boolean { val l = t.lowercase(); return words.any { l.contains(it) } }

    /** Long, repeated or shouty spam. */
    fun spammy(t: String): Boolean {
        if (t.length > 220) return true
        if (Regex("(.)\\1{9,}").containsMatchIn(t)) return true
        val letters = t.filter { it.isLetter() }
        if (letters.length >= 16 && letters.count { it.isUpperCase() } > letters.length * 0.85) return true
        val w = t.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return w.size >= 6 && w.toSet().size <= 2
    }

    /** Cleans a line for text-to-speech, or null to skip it. */
    fun forSpeech(t: String, skipLinks: Boolean, skipSpam: Boolean): String? {
        if (blocked(t)) return null
        if (skipSpam && spammy(t)) return null
        var s = t
        if (skipLinks && hasLink(s)) {
            if (link.replace(s, "").trim().length < 4) return null // just a link
            s = link.replace(s, " a link ")
        }
        s = s.replace(Regex("\\s+"), " ").trim()
        return s.ifEmpty { null }
    }
}

/** Notices when chat suddenly gets busy, for auto-clips. */
class HypeMeter {
    private val times = ArrayDeque<Long>()
    private var lastTrigger = 0L

    /** Call for each chat line; true when chat is going crazy (at most once a minute). */
    @Synchronized fun chat(now: Long = System.currentTimeMillis()): Boolean {
        times.addLast(now)
        while (times.isNotEmpty() && now - times.first() > 120_000L) times.removeFirst()
        val last10 = times.count { now - it <= 10_000L }
        val before = times.count { now - it > 10_000L }
        val usual = before / 11.0 // lines per 10 s over the 110 s before
        val hot = last10 >= 8 && last10 >= usual * 3 + 4
        if (hot && now - lastTrigger > 60_000L) { lastTrigger = now; return true }
        return false
    }
}
