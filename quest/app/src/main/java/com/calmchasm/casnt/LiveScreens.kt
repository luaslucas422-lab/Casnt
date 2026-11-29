package com.calmchasm.casnt

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.speech.RecognizerIntent
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Go Live (Casnt 1.0 "The Big Update"): tabs for Stream, Chat, Overlays, Scenes and Clips,
 * plus Twitch login, the phone remote address and the clip player/editor.
 */
class LiveScreens(private val a: MainActivity) {
    private val prefs get() = a.prefs
    private val kit get() = a.kit
    private var tab = "stream"
    private var note: String? = null
    private var showKey = false
    private val v = mutableMapOf<String, TextView>()
    private var saveFields: () -> Unit = {}
    private var previewSurface: Surface? = null
    private var previewOn: LiveService? = null
    private var pickTarget = ""
    private var twitchBusy = false
    private var testSpeaker: Speaker? = null
    private var clipBusy: String? = null
    /** The overlay item picked in the preview (for Bigger / Smaller). */
    private var picked: String? = null

    private fun dp(x: Int) = a.dp(x)
    private val running get() = LiveState.running
    private val goodColor = 0xFF7DFF6A.toInt()
    private val badColor = 0xFFFF8A7A.toInt()

    fun stopKeyDrop() {} // the phone page now lives in PhoneHub

    /** The home screen's GO LIVE button. */
    fun open() {
        when {
            CastState.running -> a.showHome("Stop casting to your PC first, then go live.")
            else -> { if (running) tab = "stream"; show() }
        }
    }

    fun showLive() { tab = "stream"; show() }
    fun showSetup() = show()

    // ================================================================ helpers
    private fun rowIn(card: LinearLayout, title: String, sub: String, control: View?) {
        val r = kit.row()
        val texts = kit.column().apply { gravity = Gravity.START }
        texts.add(kit.label(title, 18f, kit.look.text, bold = true).apply { gravity = Gravity.START })
        if (sub.isNotEmpty()) texts.add(kit.label(sub, 13f, kit.look.faint).apply { gravity = Gravity.START; maxWidth = dp(330) })
        r.add(texts, 0, weight = 1f)
        if (control != null) { r.add(kit.hspace(12)); r.add(control) }
        card.add(r, LinearLayout.LayoutParams.MATCH_PARENT, top = 10)
    }

    private fun section(c: LinearLayout, title: String, width: Int = 900): LinearLayout {
        val card = kit.card(pad = 20)
        card.add(kit.heading(title, 22f).apply { gravity = Gravity.START }, LinearLayout.LayoutParams.MATCH_PARENT)
        c.add(card, dp(width), top = 14)
        return card
    }

    private fun hint(card: LinearLayout, text: String) =
        card.add(kit.label(text, 13f, kit.look.faint).apply { gravity = Gravity.START }, LinearLayout.LayoutParams.MATCH_PARENT, top = 8)

    private fun field(value: String, hint: String, width: Int = 420, secret: Boolean = false, text: Boolean = false): EditText = a.input(value, hint).apply {
        textSize = 16f
        minWidth = dp(width); maxWidth = dp(width)
        inputType = InputType.TYPE_CLASS_TEXT or when {
            secret && !showKey -> InputType.TYPE_TEXT_VARIATION_PASSWORD
            secret -> InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            text -> InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            else -> InputType.TYPE_TEXT_VARIATION_URI
        }
    }

    private fun btn(t: String, kind: Kit.Kind = Kit.Kind.DARK, size: Float = 15f, go: () -> Unit) = kit.button(t, kind, size, 9, 14, go)

    private fun rowOf(vararg views: View): LinearLayout {
        val r = kit.row()
        views.forEachIndexed { i, x -> if (i > 0) r.add(kit.hspace(8)); r.add(x) }
        return r
    }

    private fun toggle(key: String, def: Boolean, after: () -> Unit = {}) = kit.toggle(prefs.flag(key, def)) { prefs.setFlag(key, it); after() }

    private fun svc() = LiveService.current

    private fun overlay(change: (OverlayConfig) -> OverlayConfig, layers: Boolean = false, rerender: Boolean = true) {
        prefs.overlay = change(prefs.overlay)
        LiveState.overlayVersion++
        if (layers) svc()?.overlayChanged() else svc()?.repaint()
        if (rerender) show()
    }

    private fun corners(id: String, cfg: OverlayConfig): View {
        val belowOk = (LiveState.setup?.let { it.portrait && it.fit } ?: false) || (prefs.liveLayout == "portrait" && prefs.livePortrait == "fit")
        val pl = cfg.place(id)
        val cur = if (pl.custom) "custom" else pl.corner
        val opts = mutableListOf("tl" to "↖", "tc" to "⬆", "tr" to "↗", "bl" to "↙", "bc" to "⬇", "br" to "↘")
        if (belowOk) opts.add("below" to "Below")
        if (pl.custom) opts.add("custom" to "✋")
        return a.seg(opts, cur, 14f) { k -> if (k != "custom") overlay({ it.withPlace(id, Place(k, scale = pl.scale)) }) }
    }

    // ================================================================ frame + tabs
    fun show() {
        saveFields = {}
        val c = a.begin("live")
        v.clear()
        val head = kit.row()
        head.add(kit.title("Go Live", 46f))
        head.add(kit.hspace(16))
        val badge = kit.label("", 17f, 0xFFFFFFFF.toInt(), bold = true).apply { setPadding(dp(12), dp(4), dp(12), dp(4)) }
        v["badge"] = badge
        head.add(badge)
        head.add(kit.hspace(16))
        head.add(btn("📱 Phone") { saveFields(); showPhone() })
        c.add(head)
        note?.let { c.add(kit.label(it, 16f, if (it.startsWith("✔")) goodColor else badColor, bold = true).apply { maxWidth = dp(860) }, top = 6) }
        note = null
        c.add(a.seg(listOf("stream" to "📡 Stream", "chat" to "💬 Chat", "overlays" to "🎨 Overlays", "scenes" to "🎬 Scenes", "clips" to "✂ Clips"), tab, 18f) {
            saveFields(); tab = it; show()
        }, top = 10)
        when (tab) {
            "chat" -> chatTab(c)
            "overlays" -> overlaysTab(c)
            "scenes" -> scenesTab(c)
            "clips" -> clipsTab(c)
            else -> if (running) liveTab(c) else setupTab(c)
        }
        c.add(btn("Back") { saveFields(); back() }, top = 18)
        a.place(c, scroll = true)
        paintLive()
    }

    // ================================================================ STREAM: setup
    private fun setupTab(c: LinearLayout) {
        val p = prefs.livePlatform
        val d1 = section(c, "Main destination")
        d1.add(a.seg(listOf("twitch" to "Twitch", "youtube" to "YouTube", "tiktok" to "TikTok", "custom" to "Custom"), p, 18f) {
            saveFields(); prefs.livePlatform = it; show()
        }, top = 8)
        val server = field(prefs.liveServer(p), if (p == "tiktok") "Server URL from TikTok" else "rtmp://…")
        val sr = rowOf(server)
        if (LiveDefaults.server(p).isNotEmpty()) { sr.add(kit.hspace(8)); sr.add(btn("Default") { saveFields(); prefs.setLiveServer(p, LiveDefaults.server(p)); show() }) }
        rowIn(d1, "Server URL", if (p == "twitch" || p == "youtube") "The default works for most people" else "rtmp:// or rtmps://", sr)
        val key = field(prefs.liveKey(p), "Stream key", secret = true)
        rowIn(d1, "Stream key", "Saved only on this Quest", rowOf(key, btn(if (showKey) "Hide" else "Show") { saveFields(); showKey = !showKey; show() }))
        val chat = field(prefs.liveChat(p), LiveDefaults.chatHint(p))
        rowIn(d1, "Chat", when (p) {
            "youtube" -> "Read from youtube.com, no login"
            "tiktok" -> if (prefs.tiktokDirect) "Read on the Quest (falls back to Casnt on your PC)" else "Comes from Casnt on your PC"
            else -> "Shown in Casnt, your phone and on stream"
        }, chat)
        hint(d1, LiveDefaults.keyTip(p))
        if (p == "twitch") twitchCard(d1)

        val d2on = prefs.flag("d2On", false)
        val d2 = section(c, "Second destination (multistream)")
        rowIn(d2, "Stream to a second platform too", "Uses about twice the Wi-Fi upload", kit.toggle(d2on) { saveFields(); prefs.setFlag("d2On", it); show() })
        var s2: EditText? = null; var k2: EditText? = null; var c2: EditText? = null
        if (d2on) {
            val p2 = prefs.str("d2Platform", "youtube")
            d2.add(a.seg(listOf("twitch" to "Twitch", "youtube" to "YouTube", "tiktok" to "TikTok", "custom" to "Custom"), p2, 16f) {
                saveFields(); prefs.setStr("d2Platform", it); prefs.setStr("d2Server", ""); show()
            }, top = 8)
            s2 = field(prefs.str("d2Server").ifBlank { LiveDefaults.server(p2) }, "rtmp://…")
            rowIn(d2, "Server URL", "", s2)
            k2 = field(prefs.str("d2Key"), "Stream key", secret = true)
            rowIn(d2, "Stream key", "", k2)
            c2 = field(prefs.str("d2Chat"), LiveDefaults.chatHint(p2))
            rowIn(d2, "Chat", "Both chats are merged", c2)
        }

        saveFields = {
            prefs.setLiveServer(p, server.text.toString())
            prefs.setLiveKey(p, key.text.toString())
            prefs.setLiveChat(p, chat.text.toString())
            s2?.let { prefs.setStr("d2Server", it.text.toString().trim()) }
            k2?.let { prefs.setStr("d2Key", it.text.toString().trim()) }
            c2?.let { prefs.setStr("d2Chat", it.text.toString().trim()) }
        }

        val st = section(c, "Stream")
        rowIn(st, "Layout", "Portrait is 9:16 for TikTok and Shorts",
            a.seg(listOf("landscape" to "Landscape", "portrait" to "Portrait"), prefs.liveLayout, 15f) { saveFields(); prefs.liveLayout = it; show() })
        if (prefs.liveLayout == "portrait") rowIn(st, "Portrait style", "Fit = whole game in the middle, room for chat",
            a.seg(listOf("fit" to "Fit", "fill" to "Zoom"), prefs.livePortrait, 15f) { saveFields(); prefs.livePortrait = it; show() })
        rowIn(st, "Quality", "720p60 suits most Wi-Fi",
            a.seg(listOf("720p30" to "720p30", "720p60" to "720p60", "1080p30" to "1080p30", "1080p60" to "1080p60"), prefs.liveQuality, 14f) { saveFields(); prefs.liveQuality = it; show() })
        rowIn(st, "Bitrate: ${String.format("%.1f", LiveSetup.bitrate(prefs) / 1e6)} Mbps", "Twitch caps at about 6 Mbps",
            a.seg(listOf("low" to "Low", "normal" to "Normal", "high" to "High"), prefs.liveBitrate, 14f) { saveFields(); prefs.liveBitrate = it; show() })
        rowIn(st, "Auto quality", "Lowers the bitrate when Wi-Fi struggles, raises it again after", toggle("autoQuality", true))
        val appOk = Build.VERSION.SDK_INT >= 34
        rowIn(st, "What to share", if (appOk) "Just an app hides your Meta menus" else "Just an app needs a newer Horizon OS",
            a.seg(if (appOk) listOf("everything" to "Everything", "app" to "Just an app") else listOf("everything" to "Everything"),
                if (appOk) prefs.liveShare else "everything", 14f) { saveFields(); prefs.liveShare = it; show() })
        rowIn(st, "Game audio", "", kit.toggle(prefs.liveGame) { prefs.liveGame = it })
        rowIn(st, "Mic", "", kit.toggle(prefs.liveMic) { prefs.liveMic = it })
        rowIn(st, "Mic volume", "", a.seg(listOf("50" to "50%", "100" to "100%", "150" to "150%", "200" to "200%"), prefs.liveMicVolume.toString(), 14f) {
            saveFields(); prefs.liveMicVolume = it.toInt(); show()
        })
        rowIn(st, "Record the whole stream", "Saves to Movies/Casnt Recordings (you can also start it while live)", toggle("recordAuto", false))

        val b = kit.row()
        b.add(kit.button("Test", Kit.Kind.DARK, 20f, 12, 26) { saveFields(); start(test = true) })
        b.add(kit.hspace(14))
        b.add(kit.button("●  GO LIVE", Kit.Kind.RED, 30f, 16, 50) { saveFields(); start(test = false) })
        c.add(b, top = 20)
        c.add(kit.label("Test runs everything (cameras, overlays, chat, clips) without going live.", 13f, kit.look.faint), top = 6)
    }

    private fun twitchCard(card: LinearLayout) {
        val tw = Twitch(prefs)
        if (tw.clientId.isEmpty()) {
            val cid = field("", "Twitch Client ID", 300)
            rowIn(card, "Log in with Twitch", "Make a free app at dev.twitch.tv/console (Client type: Public), then paste its Client ID here or from 📱 Phone → Keys",
                rowOf(cid, btn("Save", Kit.Kind.GOLD) { prefs.setStr("twitchClientId", cid.text.toString().trim()); show() }))
            return
        }
        if (!tw.loggedIn) {
            rowIn(card, "Log in with Twitch", "Fills in your key, sets your title, lets you send chat, gets follow alerts and viewer counts",
                btn("Log in", Kit.Kind.GOLD) { saveFields(); twitchLogin() })
            return
        }
        rowIn(card, "Logged in as ${prefs.str("twitchName").ifEmpty { tw.login }}", "",
            rowOf(btn("Fill in my key", Kit.Kind.GOLD) { saveFields(); twitchFillKey() }, btn("Log out") { tw.logout(); show() }))
        val title = field(prefs.str("twitchTitle"), "Stream title", 360, text = true)
        rowIn(card, "Title", "", rowOf(title, btn("Set") {
            val t = title.text.toString().trim()
            prefs.setStr("twitchTitle", t)
            a.bg { val ok = tw.setTitle(t); a.ui { note = if (ok) "✔ Title set on Twitch" else "Couldn't set the title"; show() } }
        }))
    }

    private fun twitchFillKey() {
        val tw = Twitch(prefs)
        a.bg {
            val k = tw.streamKey()
            a.ui {
                if (k != null) {
                    prefs.setLiveKey("twitch", k)
                    if (prefs.liveChat("twitch").isBlank()) prefs.setLiveChat("twitch", tw.login)
                    note = "✔ Got your Twitch stream key"
                } else note = "Couldn't get the key. Log out and in again."
                show()
            }
        }
    }

    private fun twitchLogin() {
        if (twitchBusy) return
        twitchBusy = true
        val tw = Twitch(prefs)
        val c = a.begin("twitchlogin")
        c.add(kit.heading("Log in with Twitch", 34f))
        val status = kit.label("Asking Twitch for a code…", 18f, kit.look.muted)
        c.add(status, top = 12)
        val code = kit.label("", 54f, kit.look.gold[1], bold = true)
        c.add(code, top = 10)
        c.add(btn("Cancel") { twitchBusy = false; show() }, top = 18)
        a.place(c)
        a.bg {
            val d = try { tw.startLogin() } catch (_: Exception) { null }
            if (d == null) { a.ui { twitchBusy = false; note = "Twitch didn't give a code. Check the Client ID (Client type must be Public)."; show() }; return@bg }
            a.ui { status.text = "On your phone or PC, open ${d.uri.removePrefix("https://")} and type this code:"; code.text = d.userCode }
            var wait = d.interval * 1000L
            while (twitchBusy && System.currentTimeMillis() < d.expiresAt) {
                Thread.sleep(wait)
                val r = try { tw.pollLogin(d) } catch (e: Exception) { e.message ?: "error" }
                when (r) {
                    "pending" -> continue
                    "slow" -> { wait += 2000; continue }
                    "ok" -> {
                        val k = tw.streamKey()
                        a.ui {
                            twitchBusy = false
                            if (k != null) prefs.setLiveKey("twitch", k)
                            prefs.setLiveChat("twitch", tw.login)
                            prefs.livePlatform = "twitch"
                            note = "✔ Logged in as ${tw.login}" + if (k != null) " and your stream key is filled in" else ""
                            tab = "stream"; show()
                        }
                        return@bg
                    }
                    else -> { a.ui { twitchBusy = false; note = r; show() }; return@bg }
                }
            }
            a.ui { if (twitchBusy) { twitchBusy = false; note = "The code expired. Try again."; show() } }
        }
    }

    // ================================================================ start
    private fun start(test: Boolean) {
        val p = prefs.livePlatform
        if (CastState.running) { note = "Stop casting to your PC first."; show(); return }
        if (!test) {
            if (prefs.liveServer(p).isBlank()) { note = if (p == "tiktok") "Paste the Server URL from TikTok first." else "Add the server URL first."; show(); return }
            if (prefs.liveKey(p).isBlank()) { note = "Add your stream key first (or use 📱 Phone to paste it)."; show(); return }
            if (RtmpTarget.parse(prefs.liveServer(p), prefs.liveKey(p)) == null) { note = "That server URL doesn't look right. It should start with rtmp:// or rtmps://"; show(); return }
        }
        LiveState.setup = LiveSetup.from(prefs, test)
        if (a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            a.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MainActivity.REQ_LIVE_AUDIO)
            return
        }
        launch()
    }

    /** A phone asked to start. */
    fun startFromPhone(test: Boolean) { tab = "stream"; start(test) }

    fun launch() {
        val s = LiveState.setup ?: return
        a.showWaiting("Confirm the share prompt…")
        val mpm = a.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(if (s.share == "app") MediaProjectionConfig.createConfigForUserChoice()
                else MediaProjectionConfig.createConfigForDefaultDisplay())
        } else mpm.createScreenCaptureIntent()
        @Suppress("DEPRECATION")
        a.startActivityForResult(intent, MainActivity.REQ_LIVE_PROJECTION)
    }

    fun onProjection(resultCode: Int, data: Intent?) {
        if (resultCode == android.app.Activity.RESULT_OK && data != null) {
            val svc = Intent(a, LiveService::class.java)
                .putExtra(LiveService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(LiveService.EXTRA_RESULT_DATA, data)
            a.startForegroundService(svc)
            LiveState.status = "starting"
            LiveState.running = true
            tab = "stream"
            show()
        } else {
            note = "Go Live cancelled."
            show()
        }
    }

    // ================================================================ STREAM: live
    private fun liveTab(c: LinearLayout) {
        val s = LiveState.setup
        v["stats"] = kit.label("", 15f, kit.look.faint).also { c.add(it, top = 8) }
        v["note"] = kit.label("", 15f, 0xFFFFC870.toInt()).apply { maxWidth = dp(900) }.also { c.add(it, top = 2) }
        val two = kit.row()
        val left = kit.column()
        left.add(preview(s?.portrait == true, drag = false))
        left.add(kit.label("What your viewers see", 13f, kit.look.faint), top = 4)
        left.add(rowOf(
            kit.button("✂ Clip ${prefs.clipSeconds} s", Kit.Kind.GOLD, 17f, 10, 16) { svc()?.clip() },
            toggleBtn(if (LiveState.recording) "⏺ Recording" else "⏺ Record", LiveState.recording, red = true) { svc()?.command("rec", ""); show() },
        ), top = 10)
        left.add(rowOf(
            toggleBtn(if (LiveState.mic) "🎙️ Mic ON" else "🎙️ Mic OFF", LiveState.mic) { svc()?.setAudio(LiveState.game, !LiveState.mic); show() },
            toggleBtn(if (LiveState.game) "🎮 Game ON" else "🎮 Game OFF", LiveState.game) { svc()?.setAudio(!LiveState.game, LiveState.mic); show() },
            toggleBtn(if (LiveState.tts) "🗣️ Read chat ON" else "🗣️ Read chat OFF", LiveState.tts) { svc()?.setTts(!LiveState.tts); show() },
        ), top = 8)
        left.add(kit.button(if (s?.test == true) "STOP TEST" else "END STREAM", Kit.Kind.RED, 22f, 13, 38) {
            a.startService(Intent(a, LiveService::class.java).setAction(LiveService.ACTION_STOP))
        }, top = 12)
        two.add(left)
        two.add(kit.hspace(18))
        val right = kit.column()
        val sc = kit.card(pad = 14)
        sc.add(kit.label("Scenes", 18f, kit.look.text, bold = true))
        for (scn in LiveState.scenes) sc.add(kit.button(scn.name, if (scn.id == LiveState.scene) Kit.Kind.GOLD else Kit.Kind.DARK, 15f, 8, 14) {
            svc()?.setScene(scn.id); show()
        }, LinearLayout.LayoutParams.MATCH_PARENT, top = 6)
        sc.add(btn("⏳ Start countdown") { svc()?.startCountdown() }, LinearLayout.LayoutParams.MATCH_PARENT, top = 6)
        right.add(sc, dp(300))
        val chatCard = kit.card(pad = 14).apply { gravity = Gravity.START }
        chatCard.add(kit.label("Chat", 18f, kit.look.text, bold = true).apply { gravity = Gravity.START })
        v["chatStatus"] = kit.label("", 12f, kit.look.faint).apply { gravity = Gravity.START; maxWidth = dp(270) }.also { chatCard.add(it) }
        v["chat"] = kit.label("", 14f, kit.look.text).apply { gravity = Gravity.START; maxLines = 9 }.also { chatCard.add(it, dp(272), top = 6) }
        right.add(chatCard, dp(300), top = 10)
        two.add(right)
        c.add(two, top = 10)
        c.add(kit.label("Meta doesn't let apps float over games: turn on Read chat to hear chat while you play, or use 📱 Phone as a remote.",
            13f, kit.look.faint).apply { maxWidth = dp(900) }, top = 10)
    }

    private fun toggleBtn(t: String, on: Boolean, red: Boolean = false, go: () -> Unit) =
        kit.button(t, if (on) (if (red) Kit.Kind.RED else Kit.Kind.GOLD) else Kit.Kind.DARK, 15f, 9, 12, go)

    /** The live preview; with [drag], overlay items can be moved with the controller. */
    private fun preview(portrait: Boolean, drag: Boolean): View {
        val pw = if (portrait) 216 else 512
        val ph = if (portrait) 384 else 288
        val frame = kit.card(pad = 6)
        val holder = FrameLayout(a)
        val tv = TextureView(a)
        tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { previewSurface = Surface(st); attachPreview() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                previewOn?.clearPreview()
                previewOn = null
                previewSurface?.release()
                previewSurface = null
                return true
            }
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        holder.addView(tv, FrameLayout.LayoutParams(dp(pw), dp(ph)))
        if (drag) {
            var dragId: String? = null
            var offX = 0f
            var offY = 0f
            var lastSave = 0L
            holder.setOnTouchListener { view, ev ->
                val s = svc() ?: return@setOnTouchListener false
                val (ow, oh) = s.outSize()
                if (ow == 0) return@setOnTouchListener false
                val sx = ev.x / view.width * ow
                val sy = ev.y / view.height * oh
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val hit = s.overlayRects().filter { it.value.contains(sx, sy) }.minByOrNull { it.value.width() * it.value.height() }
                        dragId = hit?.key
                        picked = dragId
                        LiveState.selected = dragId // highlighted on the stream only while you hold it
                        if (hit != null) { offX = sx - hit.value.left; offY = sy - hit.value.top }
                        s.repaint()
                        paintSelected()
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val id = dragId ?: return@setOnTouchListener true
                        val cfg = prefs.overlay
                        val sc = cfg.place(id).scale
                        val np = Place("custom", ((sx - offX) / ow).coerceIn(0f, 0.98f), ((sy - offY) / oh).coerceIn(0f, 0.98f), sc)
                        val now = System.currentTimeMillis()
                        if (now - lastSave > 80) { lastSave = now; overlay({ it.withPlace(id, np) }, rerender = false) }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        val id = dragId
                        if (id != null) {
                            val cfg = prefs.overlay
                            val sc = cfg.place(id).scale
                            overlay({ it.withPlace(id, Place("custom", ((sx - offX) / ow).coerceIn(0f, 0.98f), ((sy - offY) / oh).coerceIn(0f, 0.98f), sc)) }, rerender = false)
                        }
                        dragId = null
                        LiveState.selected = null
                        s.repaint()
                    }
                }
                true
            }
        }
        frame.add(holder, dp(pw), dp(ph))
        return frame
    }

    private fun attachPreview() {
        val s = svc() ?: return
        val surf = previewSurface ?: return
        if (previewOn === s) return
        previewOn = s
        s.setPreview(surf)
    }

    private fun paintSelected() {
        val id = picked
        v["selected"]?.text = if (id == null) "Tap an item in the preview to pick it, then drag it." else "Picked: ${OverlayConfig.NAMES[id] ?: id}"
    }

    /** Refreshes numbers on the open screen (called on every LiveState change). */
    fun paintLive() {
        if (a.screen != "live") return
        attachPreview()
        val st = LiveState.status
        v["badge"]?.apply {
            text = if (!running) "Not live" else when (st) { "live" -> "●  LIVE"; "test" -> "TEST"; "reconnecting" -> "Reconnecting…"; "connecting" -> "Connecting…"; else -> "Starting…" }
            background = kit.rounded(if (running && st == "live") kit.look.pink else kit.look.darkBtn, 14, 2)
        }
        if (tab == "stream" && running && v["stats"] == null) { show(); return } // just went live
        if (tab == "stream" && !running && v["stats"] != null) {
            note = LiveState.note.ifEmpty { null }?.let { if (it.startsWith("Stream ended")) "✔ $it" else it }
            show(); return
        }
        val t0 = LiveState.startedAt
        val secs = if (t0 > 0) (System.currentTimeMillis() - t0) / 1000 else 0
        val parts = mutableListOf<String>()
        if (t0 > 0) parts.add(if (secs >= 3600) String.format("%d:%02d:%02d", secs / 3600, secs / 60 % 60, secs % 60) else String.format("%d:%02d", secs / 60, secs % 60))
        parts.add(LiveState.outLabel)
        if (st == "live") parts.add(String.format("%.1f Mbps", LiveState.kbps / 1000.0))
        parts.add("${LiveState.fps} fps")
        LiveState.dests.forEach { (n, s) -> parts.add("$n: $s") }
        if (LiveState.viewers >= 0) parts.add("👀 ${LiveState.viewers}")
        if (LiveState.dropped > 0) parts.add("${LiveState.dropped} dropped")
        if (LiveState.battery >= 0) parts.add("🔋 ${LiveState.battery}%")
        v["stats"]?.text = parts.filter { it.isNotEmpty() }.joinToString("  ·  ")
        v["note"]?.text = listOf(LiveState.note, LiveState.clipNote).filter { it.isNotBlank() }.joinToString("\n")
        v["chatStatus"]?.text = LiveState.chatStatus + if (LiveState.viewers >= 0) "  ·  👀 ${LiveState.viewers}" else ""
        val n = if (tab == "chat") 18 else 9
        val lines = LiveState.chatSnapshot().takeLast(n)
        v["chat"]?.text = if (lines.isEmpty()) (if (running) "Nothing yet." else "Chat shows up here while you're live or testing.") else lines.joinToString("\n") { m ->
            val icon = when (m.kind) { "chat" -> ""; "follow" -> "➕ "; "sub", "member" -> "⭐ "; "raid" -> "🚀 "; else -> "🎁 " }
            "$icon${m.name}${if (m.isEvent) " " else ": "}${m.text}"
        }
        v["poll"]?.text = LiveState.poll?.let { p ->
            val total = maxOf(1, p.total)
            p.question + (if (p.open) "  (open)" else "  (ended)") + "\n" + p.options.indices.joinToString("\n") { "${it + 1}. ${p.options[it]} — ${p.counts[it]} (${p.counts[it] * 100 / total}%)" }
        } ?: "No poll right now."
    }

    // ================================================================ CHAT tab
    private fun chatTab(c: LinearLayout) {
        val ch = section(c, "Chat")
        v["chatStatus"] = kit.label(LiveState.chatStatus, 13f, kit.look.faint).apply { gravity = Gravity.START }.also { ch.add(it, LinearLayout.LayoutParams.MATCH_PARENT) }
        v["chat"] = kit.label("", 16f, kit.look.text).apply { gravity = Gravity.START; maxLines = 18 }.also { ch.add(it, LinearLayout.LayoutParams.MATCH_PARENT, top = 6) }
        if (LiveState.canSend) {
            val say = field("", "Send to Twitch chat", 520, text = true)
            ch.add(rowOf(say,
                btn("Send", Kit.Kind.GOLD) { svc()?.sendChat(say.text.toString()); say.setText("") },
                btn("🎙️ Speak") { speak() }), top = 10)
        } else hint(ch, "To send chat, log in with Twitch (Stream tab). You can also talk to chat from 📱 Phone → Talk.")

        val pc = section(c, "Poll")
        v["poll"] = kit.label("", 16f, kit.look.text).apply { gravity = Gravity.START }.also { pc.add(it, LinearLayout.LayoutParams.MATCH_PARENT, top = 6) }
        val q = field("", "Question, e.g. Which map next?", 520, text = true)
        val o = field("", "Options: Lava, Ice, Jungle", 520, text = true)
        pc.add(q, top = 8); pc.add(o, top = 4)
        var secs = 60
        pc.add(rowOf(
            a.seg(listOf("60" to "1 min", "120" to "2 min", "300" to "5 min"), "60", 14f) { secs = it.toInt() },
            btn("Start poll", Kit.Kind.GOLD) {
                val opts = o.text.toString().split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (q.text.isBlank() || opts.size < 2) { note = "Add a question and at least 2 options."; show() }
                else if (svc() == null) { note = "Polls work while you're live or testing."; show() }
                else { svc()?.startPoll(q.text.toString(), opts, secs); show() }
            },
            btn("End") { svc()?.endPoll() }, btn("Clear") { svc()?.clearPoll() }), top = 8)
        hint(pc, "Viewers vote by typing 1, 2, 3… in chat. One vote each. The poll shows on stream (Overlays → Poll).")

        val cm = section(c, "!commands")
        val cmds = a.input(prefs.str("commands"), "!discord = discord.gg/yourserver\n!specs = Quest 3").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE; minLines = 4; textSize = 15f; gravity = Gravity.TOP or Gravity.START
        }
        cm.add(cmds, LinearLayout.LayoutParams.MATCH_PARENT, top = 8)
        cm.add(rowOf(btn("Save commands", Kit.Kind.GOLD) { prefs.setStr("commands", cmds.text.toString()); svc()?.commandsChanged(); note = "✔ Commands saved"; show() }), top = 6)
        hint(cm, "One per line. When someone types it, the answer pops up on stream (and is posted in Twitch chat if you're logged in).")
        saveFields = { prefs.setStr("commands", cmds.text.toString()) }

        val tt = section(c, "Read aloud")
        rowIn(tt, "Read chat in my headset", "Only you hear it", kit.toggle(prefs.chatTts) { prefs.chatTts = it; svc()?.setTts(it) })
        rowIn(tt, "Only read alerts", "Follows, subs, gifts, raids — not every message", toggle("ttsAlertsOnly", false))
        rowIn(tt, "Skip links", "", toggle("ttsSkipLinks", true))
        rowIn(tt, "Skip spam", "Very long, repeated or ALL CAPS messages", toggle("ttsSkipSpam", true))
        val blocked = field(prefs.str("ttsBlocked"), "word1, word2", 360, text = true)
        rowIn(tt, "Never read these words", "", rowOf(blocked, btn("Save") { prefs.setStr("ttsBlocked", blocked.text.toString()); svc()?.ttsChanged(); note = "✔ Saved"; show() }))
        rowIn(tt, "Speed", "", a.seg(listOf("75" to "Slow", "100" to "Normal", "130" to "Fast", "160" to "Faster"), prefs.num("ttsRate", 100).toString(), 14f) {
            prefs.setNum("ttsRate", it.toInt()); svc()?.ttsChanged(); show()
        })
        val sp = testSpeaker ?: Speaker(a) { }.also { testSpeaker = it }
        val voices = sp.voices().filter { it.locale.language == java.util.Locale.getDefault().language }.take(5)
        if (voices.isNotEmpty()) rowIn(tt, "Voice", "", a.seg(listOf("" to "Default") + voices.mapIndexed { i, vc -> vc.name to "Voice ${i + 1}" },
            prefs.str("ttsVoice"), 13f) { prefs.setStr("ttsVoice", it); svc()?.ttsChanged(); sp.configure(it, prefs.num("ttsRate", 100) / 100f); sp.say("This is how I sound."); show() })
        else hint(tt, if (sp.ready) "Only the default voice is installed." else "Voices load in a moment. Open this tab again to pick one.")
        rowIn(tt, "Viewer TTS", "Gift, sub, raid and Super Chat messages are read out ON STREAM, so viewers hear them", toggle("viewerTts", false) { svc()?.ttsChanged() })

        val tk = section(c, "TikTok chat")
        rowIn(tk, "Read TikTok chat on the Quest", "Unofficial: uses the Euler Stream sign server like TikTok-Live-Connector. Falls back to Casnt on your PC.",
            kit.toggle(prefs.tiktokDirect) { prefs.tiktokDirect = it })
        val ek = field(prefs.str("eulerKey"), "Euler Stream API key (optional)", 360, secret = true)
        rowIn(tk, "API key", "Free at eulerstream.com; only needed if TikTok direct says so", rowOf(ek, btn("Save") { prefs.setStr("eulerKey", ek.text.toString().trim()); note = "✔ Saved"; show() }))
    }

    private fun speak() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Say your chat message")
        try {
            @Suppress("DEPRECATION")
            a.startActivityForResult(i, MainActivity.REQ_SPEECH)
        } catch (_: Exception) { note = "Voice typing isn't available on this Quest. Use 📱 Phone → Talk instead."; show() }
    }

    fun onSpeech(text: String?) {
        if (!text.isNullOrBlank()) { val ok = svc()?.sendChat(text) ?: false; note = if (ok) "✔ Sent: $text" else "Couldn't send (log in with Twitch)" }
        show()
    }

    // ================================================================ OVERLAYS tab
    private fun overlaysTab(c: LinearLayout) {
        val o = prefs.overlay
        val pv = section(c, "Place things")
        if (running) {
            pv.add(preview(LiveState.setup?.portrait == true, drag = true), top = 8)
            v["selected"] = kit.label("", 15f, kit.look.muted).also { pv.add(it, top = 6) }
            paintSelected()
            pv.add(rowOf(
                btn("Smaller") { picked?.let { id -> overlay({ it.withPlace(id, it.place(id).copy(scale = (it.place(id).scale - 0.15f).coerceAtLeast(0.4f))) }) } },
                btn("Bigger") { picked?.let { id -> overlay({ it.withPlace(id, it.place(id).copy(scale = (it.place(id).scale + 0.15f).coerceAtMost(3f))) }) } },
                btn("Back to corner") { picked?.let { id -> overlay({ it.withPlace(id, Place(OverlayConfig.DEFAULT_CORNERS[id] ?: "tl", scale = it.place(id).scale)) }) } },
                btn("Done") { picked = null; LiveState.selected = null; svc()?.repaint(); show() },
            ), top = 6)
        } else hint(pv, "Start a Test (Stream tab) to see your overlays and drag them around with the controller. The corner buttons below work any time.")

        val look = section(c, "Style")
        look.add(a.seg(listOf("gold" to "Gold", "clean" to "Clean", "neon" to "Neon", "pixel" to "Pixel", "glass" to "Glass"), o.style, 16f) { s -> overlay({ it.copy(style = s) }) }, top = 8)

        val badgeText = field(o.badgeText, "e.g. your name or !commands", 300, text = true)
        val goalLabel = field(o.goalLabel, "Goal name", 300, text = true)
        val cdLabel = field(o.countdownLabel, "Starting in", 220, text = true)
        val npText = field(o.nowPlayingText, "Song name (if Casnt can't see it)", 300, text = true)
        fun texts(x: OverlayConfig) = x.copy(badgeText = badgeText.text.toString().trim().take(60), goalLabel = goalLabel.text.toString().trim().take(40),
            countdownLabel = cdLabel.text.toString().trim().take(30), nowPlayingText = npText.text.toString().trim().take(80))
        saveFields = { prefs.overlay = texts(prefs.overlay); LiveState.overlayVersion++; svc()?.repaint() }
        fun item(card: LinearLayout, id: String, on: Boolean, sub: String, set: (OverlayConfig, Boolean) -> OverlayConfig, layers: Boolean = false) {
            rowIn(card, OverlayConfig.NAMES[id] ?: id, sub, kit.toggle(on) { b -> prefs.overlay = texts(prefs.overlay); overlay({ set(it, b) }, layers) })
            if (on) rowIn(card, "Where", "", corners(id, o))
        }

        val basics = section(c, "Basics")
        item(basics, "timer", o.timerOn, "Red LIVE badge with your stream time", { x, b -> x.copy(timerOn = b) })
        item(basics, "viewers", o.viewersOn, "Twitch (login), YouTube and TikTok counts added up", { x, b -> x.copy(viewersOn = b) })
        item(basics, "chat", o.chatOn, "", { x, b -> x.copy(chatOn = b) })
        if (o.chatOn) rowIn(basics, "Hide old messages", "After 45 s", kit.toggle(o.chatFade) { b -> overlay({ texts(it).copy(chatFade = b) }) })
        item(basics, "badge", o.badgeOn, "", { x, b -> x.copy(badgeOn = b) })
        if (o.badgeOn) rowIn(basics, "Text", "", rowOf(badgeText, btn("Update") { overlay({ texts(it) }) }))
        rowIn(basics, "Logo", if (o.logoUri.isEmpty()) "A PNG with a see-through background looks best" else "Logo picked",
            rowOf(btn(if (o.logoUri.isEmpty()) "Pick image" else "Change", Kit.Kind.GOLD) { saveFields(); pick("logo", "image/*") },
                *(if (o.logoUri.isNotEmpty()) arrayOf(btn("Remove") { overlay({ texts(it).copy(logoUri = "") }) }) else emptyArray())))
        if (o.logoUri.isNotEmpty()) rowIn(basics, "Where", "", corners("logo", o))

        val al = section(c, "Alerts & sounds")
        rowIn(al, "Pop-up alerts", "Follows, subs, members, gifts, bits, raids, Super Chats", kit.toggle(o.alertsOn) { b -> overlay({ texts(it).copy(alertsOn = b) }) })
        rowIn(al, "Alert sounds", "Viewers hear them on stream (you do too)", toggle("soundsOn", true))
        rowIn(al, "Volume", "", a.seg(listOf("40" to "40%", "60" to "60%", "80" to "80%", "100" to "100%"), prefs.num("alertVolume", 80).toString(), 14f) { prefs.setNum("alertVolume", it.toInt()); show() })
        for ((k, label) in listOf("follow" to "Follow", "sub" to "Sub / member", "gift" to "Gift / bits", "raid" to "Raid", "superchat" to "Super Chat")) {
            val cur = prefs.str("snd_$k", LiveService.defaultSound(k))
            val opts = Sounds.BUILT_IN + (if (cur.startsWith("file:")) listOf(cur to "My MP3") else emptyList())
            rowIn(al, label, "", rowOf(a.seg(opts, cur, 12f) { s -> prefs.setStr("snd_$k", s); Sounds.builtIn(s)?.let { FxMixer().play(it, 0.8f) }; show() },
                btn("MP3…") { saveFields(); pick("snd_$k", "audio/*") }))
        }

        val wg = section(c, "Widgets")
        item(wg, "goal", o.goalOn, "", { x, b -> x.copy(goalOn = b) })
        if (o.goalOn) {
            rowIn(wg, "Goal name", "", rowOf(goalLabel, btn("Update") { overlay({ texts(it) }) }))
            rowIn(wg, "Target", "", a.seg(listOf(5, 10, 25, 50, 100).map { it.toString() to it.toString() }, o.goalTarget.toString(), 14f) { n -> overlay({ texts(it).copy(goalTarget = n.toInt()) }) })
            rowIn(wg, "Counts", "", a.seg(listOf("follow" to "Follows", "sub" to "Subs", "gift" to "Gifts", "manual" to "Only me"), o.goalCounts, 14f) { k -> overlay({ texts(it).copy(goalCounts = k) }) })
            rowIn(wg, "Count: ${prefs.goalCount} / ${o.goalTarget}", "", rowOf(
                btn("−") { prefs.goalCount = maxOf(0, prefs.goalCount - 1); overlay({ texts(it) }) },
                btn("+", Kit.Kind.GOLD) { prefs.goalCount = prefs.goalCount + 1; overlay({ texts(it) }) },
                btn("Reset") { prefs.goalCount = 0; overlay({ texts(it) }) }))
        }
        item(wg, "ticker", o.tickerOn, "The latest follows, subs and gifts in a bar", { x, b -> x.copy(tickerOn = b) })
        item(wg, "leaderboard", o.leaderboardOn, "Top 3 gifters this stream (bits, diamonds, Super Chats)", { x, b -> x.copy(leaderboardOn = b) })
        item(wg, "countdown", o.countdownOn, "For Starting soon or challenges", { x, b -> x.copy(countdownOn = b) })
        if (o.countdownOn) {
            rowIn(wg, "Label", "", rowOf(cdLabel, btn("Update") { overlay({ texts(it) }) }))
            rowIn(wg, "Minutes", "", a.seg(listOf(1, 3, 5, 10, 15).map { it.toString() to "$it" }, o.countdownMinutes.toString(), 14f) { n -> overlay({ texts(it).copy(countdownMinutes = n.toInt()) }) })
            if (running) rowIn(wg, "Countdown", "", rowOf(btn("Start", Kit.Kind.GOLD) { svc()?.startCountdown() }, btn("Reset") { svc()?.resetCountdown() }))
        }
        item(wg, "nowplaying", o.nowPlayingOn, "Music playing on the Quest (needs Notification access) or on your PC (Casnt PC app)", { x, b -> x.copy(nowPlayingOn = b) })
        if (o.nowPlayingOn) {
            rowIn(wg, "Manual song", "", rowOf(npText, btn("Update") { overlay({ texts(it) }) }))
            rowIn(wg, "Notification access", if (NowPlayingListener.connected) "On" else "Lets Casnt see the song", btn("Open settings") {
                try { a.startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")) } catch (_: Exception) { note = "This Quest doesn't have that settings page."; show() }
            })
        }
        item(wg, "poll", o.pollOn, "Shows the poll from the Chat tab", { x, b -> x.copy(pollOn = b) })
        rowIn(wg, "!command pop-ups", "Shows the answer when someone types a !command", kit.toggle(o.commandsOn) { b -> overlay({ texts(it).copy(commandsOn = b) }) })

        val cams = section(c, "You on stream")
        item(cams, "facecam", o.facecamOn, "Your phone's camera: open 📱 Phone → Cam", { x, b -> x.copy(facecamOn = b) })
        item(cams, "pngtuber", o.pngOn, "A picture that bounces and switches when you talk", { x, b -> x.copy(pngOn = b) }, layers = true)
        if (o.pngOn) rowIn(cams, "Pictures", (if (o.pngIdle.isEmpty()) "Pick a quiet picture" else "Quiet ✔") + (if (o.pngTalk.isEmpty()) ", and a talking one" else ", talking ✔"),
            rowOf(btn("Quiet…", Kit.Kind.GOLD) { saveFields(); pick("pngIdle", "image/*") }, btn("Talking…", Kit.Kind.GOLD) { saveFields(); pick("pngTalk", "image/*") }))
        item(cams, "roomcam", o.roomOn, "Quest 3/3S passthrough camera (Horizon OS v74+). Meta may only allow it while Casnt is open.", { x, b -> x.copy(roomOn = b) }, layers = true)
        if (o.roomOn && (a.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED))
            rowIn(cams, "Camera permission", "Needed for the room cam", btn("Allow", Kit.Kind.GOLD) {
                a.requestPermissions(arrayOf(Manifest.permission.CAMERA, RoomCam.PERMISSION), MainActivity.REQ_CAMERA)
            })
    }

    private fun pick(target: String, mime: String) { pickTarget = target; a.pickFile(mime) }

    fun onPicked(uri: Uri) {
        when (val t = pickTarget) {
            "logo" -> overlay({ it.copy(logoUri = uri.toString()) }, rerender = false)
            "pngIdle" -> overlay({ it.copy(pngIdle = uri.toString(), pngOn = true) }, layers = true, rerender = false)
            "pngTalk" -> overlay({ it.copy(pngTalk = uri.toString(), pngOn = true) }, layers = true, rerender = false)
            else -> when {
                t.startsWith("snd_") -> { prefs.setStr(t, "file:$uri"); note = "✔ Sound picked" }
                t.startsWith("scene:") -> { editScene(t.removePrefix("scene:")) { it.copy(imageUri = uri.toString()) }; return }
            }
        }
        show()
    }

    fun onPermissions() { svc()?.overlayChanged(); show() }

    // ================================================================ SCENES tab
    private fun scenes() = Scene.listFrom(prefs.str("scenes"))

    private fun saveScenes(list: List<Scene>) {
        prefs.setStr("scenes", Scene.listTo(list))
        svc()?.scenesChanged()
    }

    private fun editScene(id: String, change: (Scene) -> Scene) {
        saveScenes(scenes().map { if (it.id == id) change(it) else it })
        show()
    }

    private fun scenesTab(c: LinearLayout) {
        val list = scenes()
        val fields = ArrayList<() -> Unit>()
        for (s in list) {
            val card = section(c, s.name + if (running && s.id == LiveState.scene) "  (on now)" else "")
            if (running) card.add(kit.button(if (s.id == LiveState.scene) "On stream now" else "Switch to this", if (s.id == LiveState.scene) Kit.Kind.GOLD else Kit.Kind.DARK, 16f, 9, 18) {
                svc()?.setScene(s.id); show()
            }, top = 6)
            val name = field(s.name, "Button name", 300, text = true)
            rowIn(card, "Name", "", name)
            if (s.showGame) {
                hint(card, "Shows your game with all your overlays.")
                fields.add { val n = name.text.toString().trim(); if (n.isNotEmpty() && n != s.name) editSceneQuiet(s.id) { it.copy(name = n) } }
                continue
            }
            val title = field(s.title, "Big text", 360, text = true)
            val sub = field(s.subtitle, "Small text", 360, text = true)
            rowIn(card, "Title", "", title)
            rowIn(card, "Subtitle", "", sub)
            fields.add {
                editSceneQuiet(s.id) { it.copy(name = name.text.toString().trim().ifEmpty { it.name }, title = title.text.toString().trim(), subtitle = sub.text.toString().trim()) }
            }
            rowIn(card, "Background picture", if (s.imageUri.isEmpty()) "Uses your overlay style" else "Picked",
                rowOf(btn(if (s.imageUri.isEmpty()) "Pick…" else "Change…", Kit.Kind.GOLD) { saveFields(); pick("scene:${s.id}", "image/*") },
                    *(if (s.imageUri.isNotEmpty()) arrayOf(btn("Remove") { saveFields(); editScene(s.id) { it.copy(imageUri = "") } }) else emptyArray())))
            rowIn(card, "Mute my mic", "Good for BRB", kit.toggle(s.muteMic) { b -> saveFields(); editScene(s.id) { it.copy(muteMic = b) } })
            rowIn(card, "Show the countdown", "Uses the countdown minutes from Overlays", kit.toggle(s.countdown) { b -> saveFields(); editScene(s.id) { it.copy(countdown = b) } })
            card.add(rowOf(btn("Save text", Kit.Kind.GOLD) { saveFields(); note = "✔ Saved"; show() },
                btn("Delete scene") { saveScenes(scenes().filter { it.id != s.id }); show() }), top = 8)
        }
        saveFields = { fields.forEach { it() } }
        c.add(rowOf(
            kit.button("+ Add scene", Kit.Kind.GOLD, 18f, 11, 24) { saveFields(); saveScenes(scenes() + Scene("s" + System.currentTimeMillis(), "✨ New scene", false, "New scene", "")); show() },
            btn("Reset to defaults") { saveScenes(Scene.defaults); show() }), top = 14)
    }

    private fun editSceneQuiet(id: String, change: (Scene) -> Scene) = saveScenes(scenes().map { if (it.id == id) change(it) else it })

    // ================================================================ CLIPS tab
    private fun clipsTab(c: LinearLayout) {
        val st = section(c, "Clip settings")
        rowIn(st, "Clip length", "How much ✂ Clip saves", a.seg(listOf("15" to "15 s", "30" to "30 s", "60" to "1 min", "120" to "2 min"), prefs.clipSeconds.toString(), 14f) {
            prefs.clipSeconds = it.toInt(); show()
        })
        rowIn(st, "Auto-clip big moments", "Saves a clip by itself a few seconds after…", toggle("autoClip", true) { show() })
        if (prefs.flag("autoClip", true)) {
            rowIn(st, "…a raid", "", toggle("autoClipRaid", true))
            rowIn(st, "…a big gift", "100+ bits / diamonds or a 5+ Super Chat", toggle("autoClipGift", true))
            rowIn(st, "…chat going crazy", "", toggle("autoClipHype", true))
        }
        clipBusy?.let { c.add(kit.label(it, 16f, kit.look.gold[1], bold = true), top = 10) }
        val items = ClipLibrary.list(a)
        val lib = section(c, "Your clips and recordings (${items.size})")
        if (items.isEmpty()) hint(lib, "Nothing yet. Press ✂ Clip while you're live, or turn on recording.")
        for (it in items.take(40)) {
            val secs = it.durationMs / 1000
            val r = kit.row()
            val texts = kit.column().apply { gravity = Gravity.START }
            texts.add(kit.label(it.name.removeSuffix(".mp4"), 16f, kit.look.text, bold = true).apply { gravity = Gravity.START; maxWidth = dp(360); maxLines = 1 })
            texts.add(kit.label("${if (it.folder == "Recordings") "⏺ Recording" else "✂ Clip"} · ${secs / 60}:${String.format("%02d", secs % 60)} · ${it.size / 1_048_576} MB",
                12f, kit.look.faint).apply { gravity = Gravity.START })
            r.add(texts, 0, weight = 1f)
            r.add(rowOf(btn("▶") { play(it) }, btn("✂") { trim(it) }, btn("📱") { vertical(it) }, btn("✏️") { rename(it) }, btn("🗑") {
                if (ClipLibrary.delete(a, it)) note = "✔ Deleted" else note = "Couldn't delete (it may belong to an older Casnt install)"
                show()
            }))
            lib.add(r, LinearLayout.LayoutParams.MATCH_PARENT, top = 8)
        }
        hint(lib, "Files are in Movies/Casnt Clips and Movies/Casnt Recordings on the Quest.")
    }

    /** Plays a clip in a TextureView (the Casnt panel is scaled, which a SurfaceView can't follow). */
    private class ClipPlayer(ctx: Context, uri: Uri) {
        val view = TextureView(ctx)
        private val mp = android.media.MediaPlayer()
        private var surface: Surface? = null
        @Volatile var ready = false

        init {
            view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                    try {
                        surface = Surface(st)
                        mp.setDataSource(ctx, uri)
                        mp.setSurface(surface)
                        mp.setOnPreparedListener { ready = true; it.start() }
                        mp.prepareAsync()
                    } catch (_: Exception) { }
                }
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { release(); return true }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }

        val position: Long get() = try { if (ready) mp.currentPosition.toLong() else 0L } catch (_: Exception) { 0L }
        fun toggle() { try { if (mp.isPlaying) mp.pause() else mp.start() } catch (_: Exception) { } }
        fun seek(delta: Long) { try { mp.seekTo((position + delta).coerceAtLeast(0).toInt()) } catch (_: Exception) { } }
        fun release() { ready = false; try { mp.release() } catch (_: Exception) { }; surface?.release(); surface = null }
    }

    private fun player(c: LinearLayout, it: ClipLibrary.Item): ClipPlayer {
        val pl = ClipPlayer(a, it.uri)
        val portrait = it.height > it.width
        c.add(pl.view, dp(if (portrait) 270 else 720), dp(if (portrait) 480 else 405), top = 10)
        val pos = kit.label("", 14f, kit.look.faint)
        c.add(rowOf(btn("⏪ 5 s") { pl.seek(-5000) }, btn("⏯", Kit.Kind.GOLD) { pl.toggle() }, btn("5 s ⏩") { pl.seek(5000) }, pos), top = 6)
        val tick = object : Runnable {
            override fun run() {
                if (a.screen != "liveclip") return
                pos.text = String.format("%.1f s / %.1f s", pl.position / 1000.0, it.durationMs / 1000.0)
                a.root.postDelayed(this, 250)
            }
        }
        a.root.postDelayed(tick, 250)
        return pl
    }

    private fun play(it: ClipLibrary.Item) {
        val c = a.begin("liveclip")
        c.add(kit.heading(it.name.removeSuffix(".mp4"), 26f))
        player(c, it)
        c.add(btn("Back") { show() }, top = 12)
        a.place(c)
    }

    private fun trim(it: ClipLibrary.Item) {
        val c = a.begin("liveclip")
        c.add(kit.heading("Trim: " + it.name.removeSuffix(".mp4"), 24f))
        val vv = player(c, it)
        var start = 0L
        var end = it.durationMs
        val lbl = kit.label("", 18f, kit.look.text, bold = true)
        fun upd() { lbl.text = "From ${start / 1000.0} s to ${end / 1000.0} s (${(end - start) / 1000} s)" }
        upd()
        c.add(lbl, top = 8)
        c.add(rowOf(
            btn("Start = now", Kit.Kind.GOLD) { start = vv.position.coerceAtMost(end - 500); upd() },
            btn("End = now", Kit.Kind.GOLD) { end = vv.position.coerceAtLeast(start + 500); upd() },
            btn("Reset") { start = 0; end = it.durationMs; upd() }), top = 8)
        c.add(rowOf(
            kit.button("Save trimmed copy", Kit.Kind.GOLD, 18f, 11, 22) {
                vv.release()
                clipBusy = "Trimming…"; tab = "clips"; show()
                a.bg { val r = ClipEdit.trim(a, it, start, end); a.ui { clipBusy = null; note = if (r.startsWith("✂")) "✔ ${r.removePrefix("✂ ")}" else r; show() } }
            },
            btn("Cancel") { show() }), top = 12)
        c.add(kit.label("Trims start on the nearest key frame before your start point (no quality loss).", 13f, kit.look.faint), top = 6)
        a.place(c)
    }

    private fun vertical(it: ClipLibrary.Item) {
        val c = a.begin("liveclip")
        c.add(kit.heading("Make it vertical (9:16)", 28f))
        c.add(kit.label(it.name.removeSuffix(".mp4"), 16f, kit.look.muted), top = 4)
        c.add(kit.label("Zoom fills the screen (crops the sides). Fit keeps the whole picture in the middle.", 15f, kit.look.faint).apply { maxWidth = dp(640) }, top = 8)
        fun go(fit: Boolean) {
            clipBusy = "Making vertical video… 0%"; tab = "clips"; show()
            a.bg {
                val r = ClipEdit.vertical(a, it, fit) { pct -> a.ui { if (clipBusy != null) { clipBusy = "Making vertical video… $pct%"; if (a.screen == "live" && tab == "clips") show() } } }
                a.ui { clipBusy = null; note = if (r.startsWith("📱")) "✔ ${r.removePrefix("📱 ")}" else r; show() }
            }
        }
        c.add(rowOf(kit.button("Zoom", Kit.Kind.GOLD, 20f, 12, 30) { go(false) }, kit.button("Fit", Kit.Kind.GOLD, 20f, 12, 30) { go(true) }, btn("Cancel") { show() }), top = 14)
        a.place(c)
    }

    private fun rename(it: ClipLibrary.Item) {
        val c = a.begin("liveclip")
        c.add(kit.heading("Rename", 30f))
        val f = field(it.name.removeSuffix(".mp4"), "Name", 500, text = true)
        c.add(f, top = 10)
        c.add(rowOf(kit.button("Save", Kit.Kind.GOLD, 18f, 11, 26) {
            note = if (ClipLibrary.rename(a, it, f.text.toString())) "✔ Renamed" else "Couldn't rename"
            show()
        }, btn("Cancel") { show() }), top = 12)
        a.place(c)
        a.showKeyboard(f)
    }

    // ================================================================ phone
    private fun showPhone() {
        val c = a.begin("livephone")
        c.add(kit.heading("📱 Casnt on your phone", 34f))
        PhoneHub.start(a)
        val url = PhoneHub.url
        if (url == null) {
            c.add(kit.label(if (PhoneHub.running) "Make sure the Quest is on Wi-Fi." else "Starting the phone page…", 18f, kit.look.muted), top = 12)
            if (!PhoneHub.running) a.root.postDelayed({ if (a.screen == "livephone") showPhone() }, 1200)
        } else {
            c.add(kit.label("On your phone (same Wi-Fi), open:", 18f, kit.look.muted), top = 10)
            val box = kit.card(pad = 18)
            box.add(kit.label(url, 26f, if (kit.look.cartoon) kit.look.gold[0] else kit.look.text, bold = true).apply { setTextIsSelectable(true) })
            c.add(box, top = 10)
            c.add(kit.label("Your phone will warn that the connection isn't private: that's normal for a page on your own Wi-Fi. " +
                "Tap Advanced → Continue (once). Then bookmark it or add it to your home screen.", 15f, kit.look.faint).apply { maxWidth = dp(700) }, top = 10)
            c.add(kit.label("🎛️ Remote: start/stop, clip, scenes, mic, polls, chat\n📷 Cam: your phone as a facecam (turn on Overlays → Phone facecam)\n💬 Talk: speak to send Twitch chat\n🔑 Keys: paste stream keys and the Twitch Client ID",
                16f, kit.look.text).apply { maxWidth = dp(700); gravity = Gravity.START }, top = 12)
        }
        c.add(btn("Back") { show() }, top = 18)
        a.place(c)
    }

    /** A phone changed settings. */
    fun phoneChanged() { if (a.screen == "live" && !running) show() else if (a.screen == "livephone") showPhone() }

    /** Back from any Go Live screen. */
    fun back() {
        when (a.screen) {
            "liveclip", "livephone", "twitchlogin" -> { twitchBusy = false; show() }
            "live" -> if (running) a.moveTaskToBack(true) else a.showHome()
            else -> a.showHome()
        }
    }
}
