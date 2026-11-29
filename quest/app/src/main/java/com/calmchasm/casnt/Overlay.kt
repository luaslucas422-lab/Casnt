package com.calmchasm.casnt

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import org.json.JSONArray
import org.json.JSONObject

/** Default servers and tips for each platform. */
object LiveDefaults {
    fun server(p: String) = when (p) {
        "twitch" -> "rtmp://live.twitch.tv/app"
        "youtube" -> "rtmp://a.rtmp.youtube.com/live2"
        else -> ""
    }

    fun name(p: String) = when (p) { "twitch" -> "Twitch"; "youtube" -> "YouTube"; "tiktok" -> "TikTok"; else -> "Custom RTMP" }

    fun keyTip(p: String) = when (p) {
        "twitch" -> "Twitch: log in below to fill the key in for you, or copy it from Creator Dashboard → Settings → Stream."
        "youtube" -> "YouTube Studio → Create → Go live → Stream → Stream key. YouTube can take ~20 s to show the stream."
        "tiktok" -> "TikTok gives you a Server URL and Stream key (LIVE Studio / LIVE Center) if your account is allowed to go LIVE with them."
        else -> "Paste the Server URL (rtmp:// or rtmps://) and Stream key from your platform, e.g. Kick or your own server."
    }

    fun chatHint(p: String) = when (p) {
        "twitch" -> "Your Twitch channel name"
        "youtube" -> "Your YouTube @handle (or the stream link)"
        "tiktok" -> "Your TikTok @username"
        else -> "Twitch name, YouTube @handle or TikTok @user"
    }
}

/** Where an overlay item sits: a corner, or a custom spot (x, y = top-left as a fraction of the stream). */
data class Place(val corner: String, val x: Float = -1f, val y: Float = -1f, val scale: Float = 1f) {
    val custom get() = x >= 0f && y >= 0f
    fun toJson(): JSONObject = JSONObject().put("c", corner).put("x", x.toDouble()).put("y", y.toDouble()).put("s", scale.toDouble())

    companion object {
        fun fromJson(o: JSONObject, def: String) = Place(o.optString("c", def), o.optDouble("x", -1.0).toFloat(), o.optDouble("y", -1.0).toFloat(),
            o.optDouble("s", 1.0).toFloat().coerceIn(0.4f, 3f))
    }
}

/** A scene: the game, or a full-screen card (Starting soon, BRB, Ending…) with your own text and image. */
data class Scene(
    val id: String, val name: String, val showGame: Boolean,
    val title: String = "", val subtitle: String = "", val imageUri: String = "",
    val muteMic: Boolean = false, val countdown: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("showGame", showGame).put("title", title)
        .put("subtitle", subtitle).put("imageUri", imageUri).put("muteMic", muteMic).put("countdown", countdown)

    companion object {
        fun fromJson(o: JSONObject) = Scene(o.optString("id"), o.optString("name", "Scene"), o.optBoolean("showGame", false),
            o.optString("title"), o.optString("subtitle"), o.optString("imageUri"), o.optBoolean("muteMic"), o.optBoolean("countdown"))

        val defaults = listOf(
            Scene("game", "🎮 Gameplay", true),
            Scene("starting", "⏳ Starting soon", false, "Starting soon", "Grab a snack, we're nearly ready!", countdown = true),
            Scene("brb", "☕ Be right back", false, "Be right back", "Don't go anywhere!", muteMic = true),
            Scene("ending", "👋 Ending", false, "Thanks for watching!", "See you next stream"),
        )

        fun listFrom(text: String): List<Scene> = try {
            val a = JSONArray(text)
            (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::fromJson) }.filter { it.id.isNotEmpty() }.ifEmpty { defaults }
        } catch (_: Exception) { defaults }

        fun listTo(list: List<Scene>): String = JSONArray().also { a -> list.forEach { a.put(it.toJson()) } }.toString()
    }
}

/** Everything drawn on top of the stream. Saved as JSON in Prefs. */
data class OverlayConfig(
    val style: String = "gold",
    val timerOn: Boolean = true,
    val viewersOn: Boolean = true,
    val badgeOn: Boolean = false, val badgeText: String = "",
    val logoUri: String = "",
    val chatOn: Boolean = true, val chatFade: Boolean = true,
    val alertsOn: Boolean = true,
    val goalOn: Boolean = false, val goalLabel: String = "Follower goal", val goalTarget: Int = 10, val goalCounts: String = "follow",
    val tickerOn: Boolean = false,
    val countdownOn: Boolean = false, val countdownLabel: String = "Starting in", val countdownMinutes: Int = 5,
    val nowPlayingOn: Boolean = false, val nowPlayingText: String = "",
    val leaderboardOn: Boolean = false,
    val pollOn: Boolean = true,
    val commandsOn: Boolean = true,
    val facecamOn: Boolean = false,
    val pngOn: Boolean = false, val pngIdle: String = "", val pngTalk: String = "",
    val roomOn: Boolean = false,
    val places: Map<String, Place> = emptyMap(),
) {
    fun place(id: String): Place = places[id] ?: Place(DEFAULT_CORNERS[id] ?: "tl")
    fun withPlace(id: String, p: Place) = copy(places = places + (id to p))

    fun toJson(): JSONObject {
        val pl = JSONObject().also { o -> places.forEach { (k, v) -> o.put(k, v.toJson()) } }
        return JSONObject().put("style", style).put("timerOn", timerOn).put("viewersOn", viewersOn).put("badgeOn", badgeOn).put("badgeText", badgeText)
            .put("logoUri", logoUri).put("chatOn", chatOn).put("chatFade", chatFade).put("alertsOn", alertsOn)
            .put("goalOn", goalOn).put("goalLabel", goalLabel).put("goalTarget", goalTarget).put("goalCounts", goalCounts)
            .put("tickerOn", tickerOn).put("countdownOn", countdownOn).put("countdownLabel", countdownLabel).put("countdownMinutes", countdownMinutes)
            .put("nowPlayingOn", nowPlayingOn).put("nowPlayingText", nowPlayingText).put("leaderboardOn", leaderboardOn)
            .put("pollOn", pollOn).put("commandsOn", commandsOn).put("facecamOn", facecamOn)
            .put("pngOn", pngOn).put("pngIdle", pngIdle).put("pngTalk", pngTalk).put("roomOn", roomOn).put("places", pl)
    }

    /** Does an event of [kind] count towards the goal? */
    fun counts(kind: String) = when (goalCounts) {
        "follow" -> kind == "follow"
        "sub" -> kind == "sub" || kind == "member"
        "gift" -> kind == "gift" || kind == "superchat"
        else -> false
    }

    companion object {
        val DEFAULT_CORNERS = mapOf(
            "timer" to "tl", "viewers" to "tl", "badge" to "tr", "logo" to "tr", "goal" to "tr", "leaderboard" to "tr",
            "countdown" to "tc", "chat" to "bl", "nowplaying" to "bl", "ticker" to "bc", "poll" to "br",
            "facecam" to "br", "pngtuber" to "br", "roomcam" to "br",
        )
        val NAMES = mapOf(
            "timer" to "LIVE timer", "viewers" to "Viewer count", "badge" to "Text badge", "logo" to "Logo", "goal" to "Goal",
            "leaderboard" to "Top gifters", "countdown" to "Countdown", "chat" to "Chat", "nowplaying" to "Now playing",
            "ticker" to "Recent events", "poll" to "Poll", "facecam" to "Phone facecam", "pngtuber" to "PNGTuber", "roomcam" to "Room cam",
        )

        fun fromJson(o: JSONObject): OverlayConfig {
            val d = OverlayConfig()
            val places = HashMap<String, Place>()
            o.optJSONObject("places")?.let { p -> p.keys().forEach { k -> p.optJSONObject(k)?.let { places[k] = Place.fromJson(it, DEFAULT_CORNERS[k] ?: "tl") } } }
            // settings from 0.4.0 used one corner field per item
            for ((k, f) in listOf("timer" to "timerCorner", "badge" to "badgeCorner", "logo" to "logoCorner", "chat" to "chatCorner", "goal" to "goalCorner")) {
                if (!places.containsKey(k) && o.has(f)) places[k] = Place(o.optString(f, DEFAULT_CORNERS[k] ?: "tl"),
                    scale = if (k == "logo") when (o.optString("logoSize")) { "s" -> 0.65f; "l" -> 1.45f; else -> 1f } else 1f)
            }
            return OverlayConfig(
                o.optString("style", d.style), o.optBoolean("timerOn", d.timerOn), o.optBoolean("viewersOn", d.viewersOn),
                o.optBoolean("badgeOn", d.badgeOn), o.optString("badgeText", d.badgeText), o.optString("logoUri", d.logoUri),
                o.optBoolean("chatOn", d.chatOn), o.optBoolean("chatFade", d.chatFade), o.optBoolean("alertsOn", d.alertsOn),
                o.optBoolean("goalOn", d.goalOn), o.optString("goalLabel", d.goalLabel), o.optInt("goalTarget", d.goalTarget).coerceAtLeast(1),
                o.optString("goalCounts", d.goalCounts), o.optBoolean("tickerOn", d.tickerOn),
                o.optBoolean("countdownOn", d.countdownOn), o.optString("countdownLabel", d.countdownLabel), o.optInt("countdownMinutes", d.countdownMinutes),
                o.optBoolean("nowPlayingOn", d.nowPlayingOn), o.optString("nowPlayingText", d.nowPlayingText),
                o.optBoolean("leaderboardOn", d.leaderboardOn), o.optBoolean("pollOn", d.pollOn), o.optBoolean("commandsOn", d.commandsOn),
                o.optBoolean("facecamOn", d.facecamOn), o.optBoolean("pngOn", d.pngOn), o.optString("pngIdle"), o.optString("pngTalk"),
                o.optBoolean("roomOn", d.roomOn), places,
            )
        }
    }
}

/** Everything the overlay needs for one paint. */
class OverlayFrame(
    val cfg: OverlayConfig,
    val scene: Scene?,
    val sceneImage: Bitmap?,
    val logo: Bitmap?,
    val live: Boolean,
    val test: Boolean,
    val elapsedMs: Long,
    val chat: List<ChatMsg>,
    val alert: ChatMsg?,
    val goalCount: Int,
    val viewers: Int,
    val events: List<ChatMsg>,
    val top: List<Pair<String, Double>>,
    val poll: Poll?,
    val countdownEndsAt: Long,
    val nowPlaying: String,
    val command: Pair<String, String>?,
    /** Aspect (w/h) of camera layers that are showing, by id: "facecam", "pngtuber", "roomcam". */
    val layers: Map<String, Float>,
    /** Highlight this item (when dragging it in Casnt). */
    val selected: String?,
)

/**
 * Paints the overlay (chat, alerts, widgets, scenes…) into a bitmap the size of the stream, in one
 * of five styles. Remembers where each item went, for dragging and for the camera layers.
 */
class OverlayPainter(val w: Int, val h: Int, private val bandTop: Float, private val bandBottom: Float, private val belowOk: Boolean) {
    private val bitmaps = arrayOf(Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888), Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888))
    private var next = 0
    private val u = minOf(w, h) / 720f
    private val m = 22 * u
    private val black = Typeface.create("sans-serif-black", Typeface.BOLD)
    private val bold = Typeface.create("sans-serif", Typeface.BOLD)
    private val mono = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val offsets = HashMap<String, Float>()
    private var style = "gold"
    private var cfg = OverlayConfig()
    private val rectsNow = HashMap<String, RectF>()

    /** Lock this while reading the bitmap returned by [paint]. */
    val lock = Any()

    /** Where each item was drawn last time, in stream pixels. */
    @Volatile var rects: Map<String, RectF> = emptyMap()
        private set

    // ---------------------------------------------------------------- style
    private val ink get() = when (style) { "gold" -> 0xFFFFF7DC.toInt(); "clean" -> Color.WHITE; "pixel" -> 0xFFE8F0FF.toInt(); else -> Color.WHITE }
    private val inkOnAccent get() = when (style) { "gold" -> Color.BLACK; "neon" -> Color.BLACK; "pixel" -> Color.BLACK; "glass" -> Color.WHITE; else -> 0xFF1B1408.toInt() }
    private val accent get() = when (style) { "neon" -> 0xFF22E5FF.toInt(); "pixel" -> 0xFF7DFF6A.toInt(); "glass" -> 0x66FFFFFF; else -> 0xFFF5B82E.toInt() }
    private val accent2 get() = when (style) { "neon" -> 0xFFFF2BD6.toInt(); "pixel" -> 0xFFFFD23F.toInt(); "glass" -> 0xFFFFFFFF.toInt(); else -> 0xFFD98E10.toInt() }
    private val heavy get() = if (style == "pixel") mono else black
    private val body get() = if (style == "pixel") mono else Typeface.DEFAULT
    private fun radius(r: Float) = when (style) { "pixel" -> 0f; "glass" -> r * 1.2f; else -> r }

    private fun box(c: Canvas, r: RectF, rad0: Float, fillAccent: Boolean = false) {
        val rad = radius(rad0)
        p.shader = null; p.maskFilter = null; p.style = Paint.Style.FILL
        when (style) {
            "gold" -> {
                p.color = Color.BLACK
                c.drawRoundRect(RectF(r.left, r.top + 5 * u, r.right, r.bottom + 5 * u), rad, rad, p)
                if (fillAccent) p.shader = LinearGradient(0f, r.top, 0f, r.bottom, intArrayOf(0xFFFFE27A.toInt(), 0xFFF5B82E.toInt(), 0xFFD98E10.toInt()), null, Shader.TileMode.CLAMP)
                else p.color = 0xE63A2A0E.toInt()
                c.drawRoundRect(r, rad, rad, p)
                p.shader = null
                stroke(c, r, rad, Color.BLACK, 3.5f * u)
            }
            "neon" -> {
                p.color = if (fillAccent) 0xF022E5FF.toInt() else 0xD80A0A1E.toInt()
                c.drawRoundRect(r, rad, rad, p)
                p.maskFilter = BlurMaskFilter(10 * u, BlurMaskFilter.Blur.NORMAL)
                stroke(c, r, rad, if (fillAccent) 0xAAFF2BD6.toInt() else 0xAA22E5FF.toInt(), 6 * u)
                p.maskFilter = null
                stroke(c, r, rad, if (fillAccent) 0xFFFF2BD6.toInt() else 0xFF22E5FF.toInt(), 2.5f * u)
            }
            "pixel" -> {
                p.color = Color.BLACK
                c.drawRect(r.left + 6 * u, r.top + 6 * u, r.right + 6 * u, r.bottom + 6 * u, p)
                p.color = if (fillAccent) 0xFF7DFF6A.toInt() else 0xF0202048.toInt()
                c.drawRect(r, p)
                stroke(c, r, 0f, Color.BLACK, 4 * u)
                stroke(c, RectF(r.left + 5 * u, r.top + 5 * u, r.right - 5 * u, r.bottom - 5 * u), 0f, if (fillAccent) 0x66FFFFFF else 0x55FFFFFF, 2 * u)
            }
            "glass" -> {
                p.color = if (fillAccent) 0x66FFFFFF else 0x3DFFFFFF
                c.drawRoundRect(r, rad, rad, p)
                p.shader = LinearGradient(0f, r.top, 0f, r.top + r.height() * 0.5f, 0x33FFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP)
                c.drawRoundRect(r, rad, rad, p)
                p.shader = null
                stroke(c, r, rad, 0x99FFFFFF.toInt(), 2 * u)
            }
            else -> { // clean
                p.color = if (fillAccent) 0xF0F5B82E.toInt() else 0xB3101114.toInt()
                c.drawRoundRect(r, rad, rad, p)
            }
        }
        p.style = Paint.Style.FILL
    }

    private fun stroke(c: Canvas, r: RectF, rad: Float, color: Int, width: Float) {
        p.style = Paint.Style.STROKE; p.strokeWidth = width; p.color = color
        if (rad > 0) c.drawRoundRect(r, rad, rad, p) else c.drawRect(r, p)
        p.style = Paint.Style.FILL
    }

    private fun text(t: String, size: Float, face: Typeface, color: Int) {
        tp.typeface = face; tp.textSize = size; tp.color = color
        if (style == "glass" || style == "neon") tp.setShadowLayer(3 * u, 0f, u, 0xAA000000.toInt()) else tp.clearShadowLayer()
    }

    // ---------------------------------------------------------------- layout
    private fun corner(c: String) = if (c == "below" && !belowOk) "bl" else c

    /** Places a box of [bw]×[bh] for item [id], stacking boxes that share a corner. */
    private fun place(id: String, bw: Float, bh: Float): RectF {
        val pl = cfg.place(id)
        val r = if (pl.custom) {
            val x = (pl.x * w).coerceIn(0f, maxOf(0f, w - bw))
            val y = (pl.y * h).coerceIn(0f, maxOf(0f, h - bh))
            RectF(x, y, x + bw, y + bh)
        } else {
            val cn = corner(pl.corner)
            val off = offsets[cn] ?: 0f
            offsets[cn] = off + bh + 12 * u
            when (cn) {
                "tr" -> RectF(w - m - bw, m + off, w - m, m + off + bh)
                "bl" -> RectF(m, h - m - off - bh, m + bw, h - m - off)
                "br" -> RectF(w - m - bw, h - m - off - bh, w - m, h - m - off)
                "tc" -> RectF((w - bw) / 2, m + off, (w + bw) / 2, m + off + bh)
                "bc" -> RectF((w - bw) / 2, h - m - off - bh, (w + bw) / 2, h - m - off)
                "below" -> RectF((w - bw) / 2, bandBottom + m + off, (w + bw) / 2, bandBottom + m + off + bh)
                else -> RectF(m, m + off, m + bw, m + off + bh)
            }
        }
        rectsNow[id] = RectF(r)
        return r
    }

    private fun scaleOf(id: String) = cfg.place(id).scale

    fun paint(f: OverlayFrame): Bitmap {
        val bmp = bitmaps[next]
        next = 1 - next
        synchronized(lock) {
            val c = Canvas(bmp)
            c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            offsets.clear(); rectsNow.clear()
            cfg = f.cfg; style = f.cfg.style
            f.scene?.takeIf { !it.showGame }?.let { sceneCard(c, it, f) }
            if (cfg.timerOn) timer(c, f)
            if (cfg.viewersOn && f.viewers >= 0) pill(c, "viewers", "👀 ${f.viewers}", 24 * u)
            if (cfg.countdownOn && f.countdownEndsAt > 0 && f.scene?.countdown != true) countdown(c, f)
            if (cfg.badgeOn && cfg.badgeText.isNotBlank()) pill(c, "badge", cfg.badgeText, 26 * u, fill = true)
            f.logo?.let { logo(c, it) }
            if (cfg.goalOn) goal(c, f)
            if (cfg.leaderboardOn && f.top.isNotEmpty()) leaderboard(c, f)
            for ((id, aspect) in f.layers) layerFrame(c, id, aspect)
            if (cfg.pollOn) f.poll?.let { poll(c, it) }
            if (cfg.nowPlayingOn) (f.nowPlaying.ifBlank { cfg.nowPlayingText }).takeIf { it.isNotBlank() }?.let { pill(c, "nowplaying", "🎵 $it", 21 * u) }
            if (cfg.tickerOn && f.events.isNotEmpty()) ticker(c, f)
            if (cfg.chatOn) chat(c, f)
            if (cfg.commandsOn) f.command?.let { command(c, it) }
            if (cfg.alertsOn) f.alert?.let { alert(c, it) }
            f.selected?.let { id -> rectsNow[id]?.let { r -> stroke(c, RectF(r.left - 6 * u, r.top - 6 * u, r.right + 6 * u, r.bottom + 6 * u), 10 * u, 0xFF7DFF6A.toInt(), 4 * u) } }
            rects = HashMap(rectsNow)
        }
        return bmp
    }

    // ---------------------------------------------------------------- items
    private fun pill(c: Canvas, id: String, t0: String, size0: Float, fill: Boolean = false, dot: Int = 0) {
        val size = size0 * scaleOf(id)
        text("", size, heavy, if (fill) inkOnAccent else ink)
        val t = TextUtils.ellipsize(t0, tp, w * 0.45f, TextUtils.TruncateAt.END).toString()
        val dotW = if (dot != 0) size * 0.9f else 0f
        val bw = tp.measureText(t) + dotW + 32 * u
        val bh = size * 1.55f
        val r = place(id, bw, bh)
        box(c, r, bh / 2, fillAccent = fill)
        if (dot != 0) { p.color = dot; c.drawCircle(r.left + 16 * u + size * 0.32f, r.centerY(), size * 0.3f, p) }
        text("", size, heavy, if (fill) inkOnAccent else ink)
        c.drawText(t, r.left + 16 * u + dotW, r.centerY() - (tp.ascent() + tp.descent()) / 2, tp)
    }

    private fun clock(ms: Long): String {
        val s = maxOf(0L, ms / 1000)
        return if (s >= 3600) String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) else String.format("%d:%02d", s / 60, s % 60)
    }

    private fun timer(c: Canvas, f: OverlayFrame) {
        if (f.test) { pill(c, "timer", "TEST", 24 * u, dot = 0xFF7A808A.toInt()); return }
        if (!f.live) return
        pill(c, "timer", "LIVE  ${clock(f.elapsedMs)}", 24 * u, dot = 0xFFE0234F.toInt())
    }

    private fun countdown(c: Canvas, f: OverlayFrame) {
        val left = f.countdownEndsAt - System.currentTimeMillis()
        pill(c, "countdown", if (left > 0) "${cfg.countdownLabel.ifBlank { "Starting in" }} ${clock(left + 999)}" else "Starting now!", 28 * u, fill = true)
    }

    private fun logo(c: Canvas, b: Bitmap) {
        val lh = 110f * u * scaleOf("logo")
        val lw = lh * b.width / maxOf(1, b.height)
        val r = place("logo", lw, lh)
        c.drawBitmap(b, null, r, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
    }

    private fun goal(c: Canvas, f: OverlayFrame) {
        val s = scaleOf("goal")
        val bw = minOf(330 * u * s, w - 2 * m)
        val bh = 82 * u * s
        val r = place("goal", bw, bh)
        box(c, r, 18 * u)
        text("", 20 * u * s, if (style == "pixel") mono else bold, ink)
        val label = TextUtils.ellipsize(cfg.goalLabel.ifBlank { "Goal" }, tp, bw * 0.62f, TextUtils.TruncateAt.END).toString()
        c.drawText(label, r.left + 16 * u * s, r.top + 31 * u * s, tp)
        val count = "${f.goalCount} / ${cfg.goalTarget}"
        tp.typeface = heavy
        c.drawText(count, r.right - 16 * u * s - tp.measureText(count), r.top + 31 * u * s, tp)
        val bar = RectF(r.left + 16 * u * s, r.top + 46 * u * s, r.right - 16 * u * s, r.top + 66 * u * s)
        val br = radius(10 * u * s)
        p.color = 0x66000000
        c.drawRoundRect(bar, br, br, p)
        val frac = (f.goalCount.toFloat() / cfg.goalTarget).coerceIn(0f, 1f)
        if (frac > 0f) {
            val fill = RectF(bar.left, bar.top, bar.left + maxOf(bar.height(), bar.width() * frac), bar.bottom)
            p.shader = LinearGradient(fill.left, 0f, fill.right, 0f, if (style == "gold" || style == "clean") 0xFFFFE27A.toInt() else accent, accent2, Shader.TileMode.CLAMP)
            c.drawRoundRect(fill, br, br, p)
            p.shader = null
        }
    }

    private fun leaderboard(c: Canvas, f: OverlayFrame) {
        val s = scaleOf("leaderboard")
        val rows = f.top.take(3)
        val bw = 300 * u * s
        val bh = (44 + rows.size * 30) * u * s
        val r = place("leaderboard", bw, bh)
        box(c, r, 18 * u)
        text("", 19 * u * s, heavy, ink)
        c.drawText("🏆 Top gifters", r.left + 14 * u * s, r.top + 30 * u * s, tp)
        val medals = listOf("🥇", "🥈", "🥉")
        rows.forEachIndexed { i, (name, amt) ->
            text("", 18 * u * s, body, ink)
            val y = r.top + (60 + i * 30) * u * s
            val a = if (amt == Math.floor(amt)) amt.toLong().toString() else String.format("%.2f", amt)
            val nm = TextUtils.ellipsize("${medals[i]} $name", tp, bw * 0.66f, TextUtils.TruncateAt.END).toString()
            c.drawText(nm, r.left + 14 * u * s, y, tp)
            c.drawText(a, r.right - 14 * u * s - tp.measureText(a), y, tp)
        }
    }

    private fun layerFrame(c: Canvas, id: String, aspect: Float) {
        val s = scaleOf(id)
        val base = when (id) { "roomcam" -> 360f; "pngtuber" -> 230f; else -> 300f } * u * s
        val bw = if (aspect >= 1f) base else base * aspect
        val bh = if (aspect >= 1f) base / aspect else base
        val r = place(id, bw, bh)
        if (id != "pngtuber") stroke(c, RectF(r.left - 2 * u, r.top - 2 * u, r.right + 2 * u, r.bottom + 2 * u), radius(16 * u),
            when (style) { "gold" -> Color.BLACK; "neon" -> 0xFF22E5FF.toInt(); "pixel" -> Color.BLACK; else -> 0xCCFFFFFF.toInt() }, 5 * u)
    }

    private fun poll(c: Canvas, poll: Poll) {
        val s = scaleOf("poll")
        val n = poll.options.size
        val bw = minOf(360 * u * s, w - 2 * m)
        val bh = (60 + n * 46) * u * s
        val r = place("poll", bw, bh)
        box(c, r, 18 * u)
        text("", 20 * u * s, heavy, ink)
        val q = TextUtils.ellipsize("📊 " + poll.question, tp, bw - 28 * u * s, TextUtils.TruncateAt.END).toString()
        c.drawText(q, r.left + 14 * u * s, r.top + 32 * u * s, tp)
        val total = maxOf(1, poll.total)
        val win = if (!poll.open) poll.winner() else null
        poll.options.forEachIndexed { i, opt ->
            val top = r.top + (48 + i * 46) * u * s
            val bar = RectF(r.left + 14 * u * s, top, r.right - 14 * u * s, top + 36 * u * s)
            p.color = 0x55000000
            c.drawRoundRect(bar, radius(10 * u), radius(10 * u), p)
            val frac = poll.counts[i].toFloat() / total
            if (frac > 0) {
                p.color = if (win == i) 0xFF7DFF6A.toInt() else if (style == "gold" || style == "clean") 0xFFF5B82E.toInt() else accent
                c.drawRoundRect(RectF(bar.left, bar.top, bar.left + bar.width() * frac, bar.bottom), radius(10 * u), radius(10 * u), p)
            }
            text("", 17 * u * s, bold, if (frac > 0.5f && style != "glass") inkOnAccent else ink)
            val label = TextUtils.ellipsize("${i + 1}. $opt", tp, bar.width() * 0.7f, TextUtils.TruncateAt.END).toString()
            c.drawText(label, bar.left + 10 * u, bar.centerY() + 6 * u * s, tp)
            val pct = "${poll.counts[i] * 100 / total}%"
            c.drawText(pct, bar.right - 10 * u - tp.measureText(pct), bar.centerY() + 6 * u * s, tp)
        }
    }

    private fun ticker(c: Canvas, f: OverlayFrame) {
        val s = scaleOf("ticker")
        val bw = w - 2 * m
        val bh = 44 * u * s
        val r = place("ticker", bw, bh)
        box(c, r, bh / 2)
        text("", 18 * u * s, bold, ink)
        val line = f.events.takeLast(6).reversed().joinToString("   •   ") { "${icon(it.kind)}${it.name} ${short(it)}" }
        val t = TextUtils.ellipsize("Recent:  $line", tp, bw - 32 * u, TextUtils.TruncateAt.END).toString()
        c.drawText(t, r.left + 16 * u, r.centerY() - (tp.ascent() + tp.descent()) / 2, tp)
    }

    private fun short(e: ChatMsg) = when (e.kind) {
        "follow" -> "followed"; "sub" -> "subscribed"; "member" -> "joined"; "raid" -> "raided"
        else -> e.text.take(28)
    }

    private fun icon(kind: String) = when (kind) { "chat" -> ""; "follow" -> "➕ "; "sub", "member" -> "⭐ "; "raid" -> "🚀 "; else -> "🎁 " }

    private fun chat(c: Canvas, f: OverlayFrame) {
        val now = System.currentTimeMillis()
        val msgs = f.chat.filter { !cfg.chatFade || now - it.at < 45_000 }.takeLast(8)
        if (msgs.isEmpty()) return
        val pl = cfg.place("chat")
        val cn = corner(pl.corner)
        val s = pl.scale
        val portrait = h > w
        val bw = if (!pl.custom && (cn == "below" || portrait)) w - 2 * m else minOf(400 * u * s, w * 0.6f)
        val pad = 14 * u
        text("", 20 * u * s, body, ink)
        val maxH = if (!pl.custom && cn == "below") h - bandBottom - 2 * m - (offsets["below"] ?: 0f) else h * (if (portrait) 0.3f else 0.5f)
        val layouts = ArrayList<StaticLayout>()
        var total = pad
        for (msg in msgs.reversed()) {
            val sb = SpannableStringBuilder()
            sb.append(icon(msg.kind))
            val s0 = sb.length
            sb.append(msg.name)
            sb.setSpan(ForegroundColorSpan(msg.color), s0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(StyleSpan(Typeface.BOLD), s0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.append(if (msg.isEvent) " " else ": ")
            sb.append(msg.text)
            val sl = StaticLayout.Builder.obtain(sb, 0, sb.length, tp, (bw - 2 * pad).toInt().coerceAtLeast(50))
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setMaxLines(3).setEllipsize(TextUtils.TruncateAt.END)
                .setLineSpacing(0f, 1.05f).build()
            if (total + sl.height + 6 * u > maxH && layouts.isNotEmpty()) break
            layouts.add(0, sl)
            total += sl.height + 6 * u
        }
        val r = place("chat", bw, total + pad - 6 * u)
        box(c, r, 18 * u)
        var y = r.top + pad
        for (sl in layouts) {
            c.save(); c.translate(r.left + pad, y); sl.draw(c); c.restore()
            y += sl.height + 6 * u
        }
    }

    private fun command(c: Canvas, cmd: Pair<String, String>) {
        val bw = minOf(w - 2 * m, 560 * u)
        text("", 21 * u, body, ink)
        val sl = StaticLayout.Builder.obtain(cmd.second, 0, cmd.second.length, tp, (bw - 32 * u).toInt())
            .setMaxLines(3).setEllipsize(TextUtils.TruncateAt.END).build()
        val bh = 56 * u + sl.height
        val r = RectF((w - bw) / 2, h * 0.62f, (w + bw) / 2, h * 0.62f + bh)
        box(c, r, 20 * u)
        text("", 22 * u, heavy, if (style == "gold" || style == "clean") 0xFFFFE27A.toInt() else accent)
        c.drawText(cmd.first, r.left + 16 * u, r.top + 34 * u, tp)
        text("", 21 * u, body, ink)
        c.save(); c.translate(r.left + 16 * u, r.top + 46 * u); sl.draw(c); c.restore()
    }

    private fun alert(c: Canvas, a: ChatMsg) {
        val title = when (a.kind) {
            "follow" -> "New follower!"; "sub" -> "New sub!"; "member" -> "New member!"; "raid" -> "Raid!"
            "superchat" -> "Super Chat!"; else -> "Gift!"
        }
        val bw = minOf(w - 2 * m, 560 * u)
        val bh = 130 * u
        val top = if (belowOk && bandTop > bh + 2 * m) maxOf(m, bandTop - bh - m) else h * 0.14f
        val r = RectF((w - bw) / 2, top, (w + bw) / 2, top + bh)
        box(c, r, 26 * u, fillAccent = true)
        text("", 22 * u, heavy, inkOnAccent)
        c.drawText(title, r.centerX() - tp.measureText(title) / 2, r.top + 34 * u, tp)
        text("", 34 * u, heavy, inkOnAccent)
        val big = TextUtils.ellipsize(a.name, tp, bw - 40 * u, TextUtils.TruncateAt.END).toString()
        c.drawText(big, r.centerX() - tp.measureText(big) / 2, r.top + 74 * u, tp)
        text("", 19 * u, if (style == "pixel") mono else bold, inkOnAccent)
        val sub = TextUtils.ellipsize(a.text, tp, bw - 40 * u, TextUtils.TruncateAt.END).toString()
        c.drawText(sub, r.centerX() - tp.measureText(sub) / 2, r.top + 106 * u, tp)
    }

    private fun sceneCard(c: Canvas, s: Scene, f: OverlayFrame) {
        val img = f.sceneImage
        if (img != null) {
            // center-crop the picture to fill the stream
            val scale = maxOf(w.toFloat() / img.width, h.toFloat() / img.height)
            val sw = (w / scale).toInt(); val sh = (h / scale).toInt()
            val sx = (img.width - sw) / 2; val sy = (img.height - sh) / 2
            c.drawBitmap(img, Rect(sx, sy, sx + sw, sy + sh), RectF(0f, 0f, w.toFloat(), h.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
            p.color = 0x66000000
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        } else {
            val (a, b) = when (style) {
                "neon" -> 0xFF0A0A1E.toInt() to 0xFF2A0838.toInt()
                "pixel" -> 0xFF202048.toInt() to 0xFF101024.toInt()
                "glass" -> 0xFF3A5A7A.toInt() to 0xFF1A2A3A.toInt()
                "clean" -> 0xFF1C1E24.toInt() to 0xFF0C0D10.toInt()
                else -> 0xFF3A2A0E.toInt() to 0xFF120D04.toInt()
            }
            p.shader = LinearGradient(0f, 0f, w * 0.3f, h.toFloat(), a, b, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
            p.shader = null
        }
        val cy = h * 0.42f
        text("", 76 * u, heavy, if (style == "gold") 0xFFFFE27A.toInt() else if (style == "neon") accent else ink)
        if (style == "gold") { tp.style = Paint.Style.STROKE; tp.strokeWidth = 10 * u; tp.color = Color.BLACK }
        val title = TextUtils.ellipsize(s.title.ifBlank { s.name }, tp, w - 2 * m, TextUtils.TruncateAt.END).toString()
        val tx = (w - tp.measureText(title)) / 2
        c.drawText(title, tx, cy, tp)
        if (style == "gold") { tp.style = Paint.Style.FILL; tp.color = 0xFFFFE27A.toInt(); c.drawText(title, tx, cy, tp) }
        if (s.subtitle.isNotBlank()) {
            text("", 30 * u, bold, ink)
            val sub = TextUtils.ellipsize(s.subtitle, tp, w - 2 * m, TextUtils.TruncateAt.END).toString()
            c.drawText(sub, (w - tp.measureText(sub)) / 2, cy + 60 * u, tp)
        }
        if (s.countdown && f.countdownEndsAt > 0) {
            val left = f.countdownEndsAt - System.currentTimeMillis()
            text("", 64 * u, heavy, if (style == "gold") 0xFFFFE27A.toInt() else accent2)
            val t = if (left > 0) clock(left + 999) else "Any second now…"
            c.drawText(t, (w - tp.measureText(t)) / 2, cy + 150 * u, tp)
        }
        tp.style = Paint.Style.FILL
    }
}
