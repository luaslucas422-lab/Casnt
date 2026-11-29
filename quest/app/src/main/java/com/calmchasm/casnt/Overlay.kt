package com.calmchasm.casnt

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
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
        "twitch" -> "Twitch: Creator Dashboard → Settings → Stream → Primary Stream key."
        "youtube" -> "YouTube Studio → Create → Go live → Stream → Stream key. YouTube can take ~20 s to show the stream."
        "tiktok" -> "TikTok gives you a Server URL and Stream key (LIVE Studio / LIVE Center) if your account is allowed to go LIVE with them."
        else -> "Paste the Server URL (rtmp:// or rtmps://) and Stream key from your platform, e.g. Kick or your own server."
    }

    fun chatHint(p: String) = when (p) {
        "twitch" -> "Your Twitch channel name"
        "youtube" -> "Your YouTube @handle (or the stream link)"
        "tiktok" -> ""
        else -> "Twitch name or YouTube @handle (optional)"
    }
}

/** What's drawn on top of the stream. Corners: "tl", "tr", "bl", "br", or "below" (under the game, portrait Fit only). */
data class OverlayConfig(
    val style: String = "gold",
    val timerOn: Boolean = true, val timerCorner: String = "tl",
    val badgeOn: Boolean = false, val badgeText: String = "", val badgeCorner: String = "tr",
    val logoUri: String = "", val logoCorner: String = "tr", val logoSize: String = "m",
    val chatOn: Boolean = true, val chatCorner: String = "bl", val chatFade: Boolean = true,
    val alertsOn: Boolean = true,
    val goalOn: Boolean = false, val goalLabel: String = "Follower goal", val goalTarget: Int = 10, val goalCounts: String = "follow", val goalCorner: String = "tr",
) {
    fun toJson(): JSONObject = JSONObject().put("style", style).put("timerOn", timerOn).put("timerCorner", timerCorner)
        .put("badgeOn", badgeOn).put("badgeText", badgeText).put("badgeCorner", badgeCorner)
        .put("logoUri", logoUri).put("logoCorner", logoCorner).put("logoSize", logoSize)
        .put("chatOn", chatOn).put("chatCorner", chatCorner).put("chatFade", chatFade).put("alertsOn", alertsOn)
        .put("goalOn", goalOn).put("goalLabel", goalLabel).put("goalTarget", goalTarget).put("goalCounts", goalCounts).put("goalCorner", goalCorner)

    /** Does an event of [kind] count towards the goal? */
    fun counts(kind: String) = when (goalCounts) {
        "follow" -> kind == "follow"
        "sub" -> kind == "sub" || kind == "member"
        "gift" -> kind == "gift" || kind == "superchat"
        else -> false
    }

    companion object {
        fun fromJson(o: JSONObject): OverlayConfig {
            val d = OverlayConfig()
            return OverlayConfig(
                o.optString("style", d.style), o.optBoolean("timerOn", d.timerOn), o.optString("timerCorner", d.timerCorner),
                o.optBoolean("badgeOn", d.badgeOn), o.optString("badgeText", d.badgeText), o.optString("badgeCorner", d.badgeCorner),
                o.optString("logoUri", d.logoUri), o.optString("logoCorner", d.logoCorner), o.optString("logoSize", d.logoSize),
                o.optBoolean("chatOn", d.chatOn), o.optString("chatCorner", d.chatCorner), o.optBoolean("chatFade", d.chatFade),
                o.optBoolean("alertsOn", d.alertsOn),
                o.optBoolean("goalOn", d.goalOn), o.optString("goalLabel", d.goalLabel), o.optInt("goalTarget", d.goalTarget).coerceAtLeast(1),
                o.optString("goalCounts", d.goalCounts), o.optString("goalCorner", d.goalCorner),
            )
        }
    }
}

/** Everything the overlay needs for one paint. */
class OverlayFrame(
    val cfg: OverlayConfig,
    val logo: Bitmap?,
    val live: Boolean,
    val test: Boolean,
    val elapsedMs: Long,
    val chat: List<ChatMsg>,
    val alert: ChatMsg?,
    val goalCount: Int,
)

/**
 * Paints the overlay (chat box, alerts, goal, logo, text badge, LIVE timer) into a bitmap the
 * size of the stream. [bandBottom] is where the game ends in portrait Fit (for "below" items).
 */
class OverlayPainter(val w: Int, val h: Int, private val bandTop: Float, private val bandBottom: Float, private val belowOk: Boolean) {
    private val bitmaps = arrayOf(Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888), Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888))
    private var next = 0
    private val u = minOf(w, h) / 720f
    private val m = 22 * u
    private val black = Typeface.create("sans-serif-black", Typeface.BOLD)
    private val bold = Typeface.create("sans-serif", Typeface.BOLD)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val offsets = HashMap<String, Float>()

    /** Lock this while reading the bitmap returned by [paint]. */
    val lock = Any()

    fun paint(f: OverlayFrame): Bitmap {
        val bmp = bitmaps[next]
        next = 1 - next
        synchronized(lock) {
            val c = Canvas(bmp)
            c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            offsets.clear()
            val gold = f.cfg.style == "gold"
            if (f.cfg.timerOn) timer(c, f, gold)
            if (f.cfg.badgeOn && f.cfg.badgeText.isNotBlank()) pill(c, corner(f.cfg.badgeCorner), f.cfg.badgeText, gold, 26 * u)
            f.logo?.let { logo(c, it, f.cfg) }
            if (f.cfg.goalOn) goal(c, f, gold)
            if (f.cfg.chatOn) chat(c, f, gold)
            if (f.cfg.alertsOn) f.alert?.let { alert(c, it, gold) }
        }
        return bmp
    }

    private fun corner(c: String) = if (c == "below" && !belowOk) "bl" else c

    /** Places a box of [bw]×[bh] in [corner], stacking boxes that share a corner. */
    private fun place(corner: String, bw: Float, bh: Float): RectF {
        val off = offsets[corner] ?: 0f
        offsets[corner] = off + bh + 12 * u
        val r = when (corner) {
            "tr" -> RectF(w - m - bw, m + off, w - m, m + off + bh)
            "bl" -> RectF(m, h - m - off - bh, m + bw, h - m - off)
            "br" -> RectF(w - m - bw, h - m - off - bh, w - m, h - m - off)
            "below" -> RectF((w - bw) / 2, bandBottom + m + off, (w + bw) / 2, bandBottom + m + off + bh)
            else -> RectF(m, m + off, m + bw, m + off + bh)
        }
        return r
    }

    private fun box(c: Canvas, r: RectF, gold: Boolean, radius: Float, fillGold: Boolean = false) {
        val rad = radius
        if (gold) {
            p.style = Paint.Style.FILL
            p.shader = null
            p.color = Color.BLACK
            c.drawRoundRect(RectF(r.left, r.top + 5 * u, r.right, r.bottom + 5 * u), rad, rad, p) // drop shadow
            if (fillGold) p.shader = LinearGradient(0f, r.top, 0f, r.bottom, intArrayOf(0xFFFFE27A.toInt(), 0xFFF5B82E.toInt(), 0xFFD98E10.toInt()), null, Shader.TileMode.CLAMP)
            else p.color = 0xE63A2A0E.toInt()
            c.drawRoundRect(r, rad, rad, p)
            p.shader = null
            p.style = Paint.Style.STROKE
            p.strokeWidth = 3.5f * u
            p.color = Color.BLACK
            c.drawRoundRect(r, rad, rad, p)
            p.style = Paint.Style.FILL
        } else {
            p.shader = null
            p.style = Paint.Style.FILL
            p.color = if (fillGold) 0xF0F5B82E.toInt() else 0xB3101114.toInt()
            c.drawRoundRect(r, rad, rad, p)
        }
    }

    private fun pill(c: Canvas, corner: String, text: String, gold: Boolean, size: Float, dot: Int = 0) {
        tp.typeface = black; tp.textSize = size; tp.color = if (gold) Color.BLACK else Color.WHITE
        val t = TextUtils.ellipsize(text, tp, w * 0.45f, TextUtils.TruncateAt.END).toString()
        val dotW = if (dot != 0) size * 0.9f else 0f
        val bw = tp.measureText(t) + dotW + 32 * u
        val bh = size * 1.55f
        val r = place(corner, bw, bh)
        box(c, r, gold, bh / 2, fillGold = gold)
        if (dot != 0) { p.color = dot; c.drawCircle(r.left + 16 * u + size * 0.32f, r.centerY(), size * 0.3f, p) }
        c.drawText(t, r.left + 16 * u + dotW, r.centerY() - (tp.ascent() + tp.descent()) / 2, tp)
    }

    private fun timer(c: Canvas, f: OverlayFrame, gold: Boolean) {
        if (f.test) { pill(c, corner(f.cfg.timerCorner), "TEST", gold, 24 * u, 0xFF7A808A.toInt()); return }
        if (!f.live) return
        val s = f.elapsedMs / 1000
        val t = if (s >= 3600) String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) else String.format("%d:%02d", s / 60, s % 60)
        pill(c, corner(f.cfg.timerCorner), "LIVE  $t", gold, 24 * u, 0xFFE0234F.toInt())
    }

    private fun logo(c: Canvas, b: Bitmap, cfg: OverlayConfig) {
        val lh = when (cfg.logoSize) { "s" -> 70f; "l" -> 160f; else -> 110f } * u
        val lw = lh * b.width / maxOf(1, b.height)
        val r = place(corner(cfg.logoCorner), lw, lh)
        p.shader = null
        c.drawBitmap(b, null, r, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
    }

    private fun goal(c: Canvas, f: OverlayFrame, gold: Boolean) {
        val bw = minOf(330 * u, w - 2 * m)
        val bh = 82 * u
        val r = place(corner(f.cfg.goalCorner), bw, bh)
        box(c, r, gold, 18 * u)
        tp.typeface = bold; tp.textSize = 20 * u; tp.color = if (gold) 0xFFFFF7DC.toInt() else Color.WHITE
        val label = TextUtils.ellipsize(f.cfg.goalLabel.ifBlank { "Goal" }, tp, bw * 0.62f, TextUtils.TruncateAt.END).toString()
        c.drawText(label, r.left + 16 * u, r.top + 31 * u, tp)
        val count = "${f.goalCount} / ${f.cfg.goalTarget}"
        tp.typeface = black
        c.drawText(count, r.right - 16 * u - tp.measureText(count), r.top + 31 * u, tp)
        val bar = RectF(r.left + 16 * u, r.top + 46 * u, r.right - 16 * u, r.top + 66 * u)
        p.color = if (gold) 0xFF1B1408.toInt() else 0x55FFFFFF
        c.drawRoundRect(bar, 10 * u, 10 * u, p)
        val frac = (f.goalCount.toFloat() / f.cfg.goalTarget).coerceIn(0f, 1f)
        if (frac > 0f) {
            val fill = RectF(bar.left, bar.top, bar.left + maxOf(bar.height(), bar.width() * frac), bar.bottom)
            p.shader = LinearGradient(fill.left, 0f, fill.right, 0f, 0xFFFFE27A.toInt(), 0xFFD98E10.toInt(), Shader.TileMode.CLAMP)
            c.drawRoundRect(fill, 10 * u, 10 * u, p)
            p.shader = null
        }
        if (gold) { p.style = Paint.Style.STROKE; p.strokeWidth = 2.5f * u; p.color = Color.BLACK; c.drawRoundRect(bar, 10 * u, 10 * u, p); p.style = Paint.Style.FILL }
    }

    private fun chat(c: Canvas, f: OverlayFrame, gold: Boolean) {
        val now = System.currentTimeMillis()
        val msgs = f.chat.filter { !f.cfg.chatFade || now - it.at < 45_000 }.takeLast(8)
        if (msgs.isEmpty()) return
        val corner = corner(f.cfg.chatCorner)
        val portrait = h > w
        val bw = if (corner == "below" || portrait) w - 2 * m else minOf(400 * u, w * 0.36f)
        val pad = 14 * u
        tp.typeface = Typeface.DEFAULT; tp.textSize = 20 * u; tp.color = if (gold) 0xFFFFF7DC.toInt() else Color.WHITE
        val maxH = when (corner) {
            "below" -> h - bandBottom - 2 * m - (offsets["below"] ?: 0f)
            else -> h * (if (portrait) 0.3f else 0.5f)
        }
        val layouts = ArrayList<StaticLayout>()
        var total = pad
        for (msg in msgs.reversed()) { // newest first, until it's full
            val sb = SpannableStringBuilder()
            val icon = when (msg.kind) { "chat" -> ""; "follow" -> "➕ "; "sub", "member" -> "⭐ "; "raid" -> "🚀 "; else -> "🎁 " }
            sb.append(icon)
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
        val r = place(corner, bw, total + pad - 6 * u)
        box(c, r, gold, 18 * u)
        var y = r.top + pad
        for (sl in layouts) {
            c.save(); c.translate(r.left + pad, y); sl.draw(c); c.restore()
            y += sl.height + 6 * u
        }
    }

    private fun alert(c: Canvas, a: ChatMsg, gold: Boolean) {
        val title = when (a.kind) {
            "follow" -> "New follower!"; "sub" -> "New sub!"; "member" -> "New member!"; "raid" -> "Raid!"
            "superchat" -> "Super Chat!"; else -> "Gift!"
        }
        val bw = minOf(w - 2 * m, 560 * u)
        tp.typeface = black; tp.textSize = 34 * u
        val big = TextUtils.ellipsize("${a.name}", tp, bw - 40 * u, TextUtils.TruncateAt.END).toString()
        val bh = 130 * u
        val top = if (belowOk) maxOf(m, bandTop - bh - m).takeIf { bandTop > bh + 2 * m } ?: (h * 0.12f) else h * 0.14f
        val r = RectF((w - bw) / 2, top, (w + bw) / 2, top + bh)
        box(c, r, gold, 26 * u, fillGold = true)
        val ink = if (gold) Color.BLACK else 0xFF1B1408.toInt()
        tp.color = ink; tp.typeface = black; tp.textSize = 22 * u
        c.drawText(title, r.centerX() - tp.measureText(title) / 2, r.top + 34 * u, tp)
        tp.textSize = 34 * u
        c.drawText(big, r.centerX() - tp.measureText(big) / 2, r.top + 74 * u, tp)
        tp.typeface = bold; tp.textSize = 19 * u
        val sub = TextUtils.ellipsize(a.text, tp, bw - 40 * u, TextUtils.TruncateAt.END).toString()
        c.drawText(sub, r.centerX() - tp.measureText(sub) / 2, r.top + 106 * u, tp)
    }
}
