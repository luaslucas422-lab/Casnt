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
import android.text.InputType
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** The Go Live screens: setup, "Send from my phone", the live screen and the overlay editor. */
class LiveScreens(private val a: MainActivity) {
    private val prefs get() = a.prefs
    private val kit get() = a.kit
    private var note: String? = null
    private var keyDrop: KeyDrop? = null
    private var showKey = false
    private var overlaysFrom = "live"
    private val v = mutableMapOf<String, TextView>()
    private var saveFields: () -> Unit = {}
    private var previewSurface: Surface? = null
    private var previewOn: LiveService? = null

    private fun dp(x: Int) = a.dp(x)

    /** The home screen's GO LIVE button. */
    fun open() {
        when {
            LiveState.running -> showLive()
            CastState.running -> a.showHome("Stop casting to your PC first, then go live.")
            else -> showSetup()
        }
    }

    private fun rowIn(card: LinearLayout, title: String, sub: String, control: View) {
        val r = kit.row()
        val texts = kit.column().apply { gravity = Gravity.START }
        texts.add(kit.label(title, 19f, kit.look.text, bold = true).apply { gravity = Gravity.START })
        if (sub.isNotEmpty()) texts.add(kit.label(sub, 13f, kit.look.faint).apply { gravity = Gravity.START; maxWidth = dp(300) })
        r.add(texts, 0, weight = 1f)
        r.add(kit.hspace(14))
        r.add(control)
        card.add(r, LinearLayout.LayoutParams.MATCH_PARENT, top = 12)
    }

    private fun section(c: LinearLayout, title: String, width: Int = 880): LinearLayout {
        val card = kit.card(pad = 22)
        card.add(kit.heading(title, 24f).apply { gravity = Gravity.START }, LinearLayout.LayoutParams.MATCH_PARENT)
        c.add(card, dp(width), top = 16)
        return card
    }

    private fun field(value: String, hint: String, secret: Boolean = false): EditText = a.input(value, hint).apply {
        textSize = 17f
        minWidth = dp(430)
        maxWidth = dp(430)
        inputType = InputType.TYPE_CLASS_TEXT or when {
            secret && !showKey -> InputType.TYPE_TEXT_VARIATION_PASSWORD
            secret -> InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            else -> InputType.TYPE_TEXT_VARIATION_URI
        }
    }

    // ================================================================ setup
    fun showSetup() {
        stopKeyDrop()
        val c = a.begin("live")
        val p = prefs.livePlatform
        c.add(kit.title("Go Live", 54f))
        c.add(kit.label("Stream straight from your Quest to Twitch, YouTube, TikTok or any RTMP server. No PC needed.",
            17f, kit.look.muted).apply { maxWidth = dp(760) }, top = 4)
        note?.let { c.add(kit.label(it, 17f, if (it.startsWith("✔")) 0xFF7DFF6A.toInt() else 0xFFFF8A7A.toInt(), bold = true).apply { maxWidth = dp(760) }, top = 10) }
        note = null

        c.add(a.seg(listOf("twitch" to "Twitch", "youtube" to "YouTube", "tiktok" to "TikTok", "custom" to "Custom"), p, 21f) {
            saveFields(); prefs.livePlatform = it; showSetup()
        }, top = 16)

        val where = section(c, "Where to")
        val server = field(prefs.liveServer(p), if (p == "tiktok") "Server URL from TikTok" else "rtmp://…")
        val serverRow = kit.row()
        serverRow.add(server)
        if (LiveDefaults.server(p).isNotEmpty()) {
            serverRow.add(kit.hspace(8))
            serverRow.add(kit.button("Default", Kit.Kind.DARK, 14f, 8, 12) { saveFields(); prefs.setLiveServer(p, LiveDefaults.server(p)); showSetup() })
        }
        rowIn(where, "Server URL", if (p == "twitch" || p == "youtube") "The default works for most people" else "rtmp:// or rtmps://", serverRow)

        val key = field(prefs.liveKey(p), "Stream key", secret = true)
        val keyRow = kit.row()
        keyRow.add(key)
        keyRow.add(kit.hspace(8))
        keyRow.add(kit.button(if (showKey) "Hide" else "Show", Kit.Kind.DARK, 14f, 8, 12) { saveFields(); showKey = !showKey; showSetup() })
        rowIn(where, "Stream key", "Keep it secret. It's saved only on this Quest.", keyRow)

        val chat: EditText? = if (p == "tiktok") null else field(prefs.liveChat(p), LiveDefaults.chatHint(p))
        if (chat != null) rowIn(where, "Chat", if (p == "youtube") "Read from youtube.com, no login" else "Shown in Casnt and on your stream", chat)
        else where.add(kit.label("TikTok chat, gifts and follows come from Casnt on your PC (TikTok LIVE tab) when it's open. The stream itself doesn't need the PC.",
            14f, kit.look.faint).apply { gravity = Gravity.START }, LinearLayout.LayoutParams.MATCH_PARENT, top = 12)
        where.add(kit.label(LiveDefaults.keyTip(p), 14f, kit.look.faint).apply { gravity = Gravity.START }, LinearLayout.LayoutParams.MATCH_PARENT, top = 10)
        where.add(kit.button("📱  Send from my phone", Kit.Kind.GOLD, 18f, 10, 24) { saveFields(); showKeyDrop() }, top = 12)

        saveFields = {
            prefs.setLiveServer(p, server.text.toString())
            prefs.setLiveKey(p, key.text.toString())
            chat?.let { prefs.setLiveChat(p, it.text.toString()) }
        }

        val st = section(c, "Stream")
        rowIn(st, "Layout", "Portrait is 9:16 for TikTok and Shorts",
            a.seg(listOf("landscape" to "Landscape", "portrait" to "Portrait"), prefs.liveLayout, 16f) { saveFields(); prefs.liveLayout = it; showSetup() })
        if (prefs.liveLayout == "portrait") rowIn(st, "Portrait style", "Fit = whole game in the middle, chat below it",
            a.seg(listOf("fit" to "Fit", "fill" to "Zoom"), prefs.livePortrait, 16f) { saveFields(); prefs.livePortrait = it; showSetup() })
        rowIn(st, "Quality", "720p60 suits most Wi-Fi. Twitch caps at about 6 Mbps.",
            a.seg(listOf("720p30" to "720p30", "720p60" to "720p60", "1080p30" to "1080p30", "1080p60" to "1080p60"), prefs.liveQuality, 15f) { saveFields(); prefs.liveQuality = it; showSetup() })
        val mbps = String.format("%.1f", LiveSetup.bitrate(prefs) / 1_000_000.0)
        rowIn(st, "Bitrate: $mbps Mbps", "Lower it if the stream stutters",
            a.seg(listOf("low" to "Low", "normal" to "Normal", "high" to "High"), prefs.liveBitrate, 15f) { saveFields(); prefs.liveBitrate = it; showSetup() })
        val appOk = Build.VERSION.SDK_INT >= 34
        rowIn(st, "What to share", if (appOk) "Just an app hides your Meta menus" else "Just an app needs a newer Horizon OS",
            a.seg(if (appOk) listOf("everything" to "Everything", "app" to "Just an app") else listOf("everything" to "Everything"),
                if (appOk) prefs.liveShare else "everything", 15f) { saveFields(); prefs.liveShare = it; showSetup() })
        rowIn(st, "Game audio", "", kit.toggle(prefs.liveGame) { prefs.liveGame = it })
        rowIn(st, "Mic", "", kit.toggle(prefs.liveMic) { prefs.liveMic = it })
        rowIn(st, "Mic volume", "", a.seg(listOf("50" to "50%", "100" to "100%", "150" to "150%", "200" to "200%"), prefs.liveMicVolume.toString(), 15f) {
            saveFields(); prefs.liveMicVolume = it.toInt(); showSetup()
        })

        val b = kit.row()
        b.add(kit.button("Back", Kit.Kind.DARK, 20f, 12, 26) { saveFields(); a.showHome() })
        b.add(kit.hspace(12))
        b.add(kit.button("🎨 Overlays", Kit.Kind.DARK, 20f, 12, 22) { saveFields(); showOverlays("live") })
        b.add(kit.hspace(12))
        b.add(kit.button("Test", Kit.Kind.DARK, 20f, 12, 22) { saveFields(); start(test = true) })
        b.add(kit.hspace(12))
        b.add(kit.button("●  GO LIVE", Kit.Kind.RED, 28f, 16, 44) { saveFields(); start(test = false) })
        c.add(b, top = 22)
        c.add(kit.label("Test runs everything (overlays, chat, clips) without going live.", 14f, kit.look.faint), top = 8)
        a.place(c, scroll = true)
    }

    // ================================================================ start
    private fun start(test: Boolean) {
        val p = prefs.livePlatform
        if (CastState.running) { note = "Stop casting to your PC first."; showSetup(); return }
        if (!test) {
            if (prefs.liveServer(p).isBlank()) { note = if (p == "tiktok") "Paste the Server URL from TikTok first." else "Add the server URL first."; showSetup(); return }
            if (prefs.liveKey(p).isBlank()) { note = "Add your stream key first."; showSetup(); return }
            if (RtmpTarget.parse(prefs.liveServer(p), prefs.liveKey(p)) == null) { note = "That server URL doesn't look right. It should start with rtmp:// or rtmps://"; showSetup(); return }
        }
        LiveState.setup = LiveSetup.from(prefs, test)
        if (a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            a.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MainActivity.REQ_LIVE_AUDIO) // game audio + mic
            return
        }
        launch()
    }

    /** After the mic permission answer (either way: without it the stream is silent but still works). */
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
            LiveState.running = true // the service confirms in a moment
            showLive()
        } else {
            note = "Go Live cancelled."
            showSetup()
        }
    }

    // ================================================================ send from phone
    private fun showKeyDrop() {
        stopKeyDrop()
        val c = a.begin("keydrop")
        c.add(kit.heading("Send from my phone", 36f))
        val kd = KeyDrop { form -> a.ui { if (a.screen == "keydrop") applyForm(form) } }
        val port = kd.start()
        val ip = KeyDrop.lanIp()
        if (port < 0 || ip == null) {
            kd.stop()
            c.add(kit.label("Couldn't open the phone page. Make sure the Quest is on Wi-Fi.", 18f, 0xFFFF8A7A.toInt()), top = 14)
        } else {
            keyDrop = kd
            c.add(kit.label("On your phone (on the same Wi-Fi), open:", 19f, kit.look.muted), top = 12)
            val url = "http://$ip${if (port == 80) "" else ":$port"}/${kd.token}"
            val box = kit.card(pad = 20)
            box.add(kit.label(url, 30f, if (kit.look.cartoon) kit.look.gold[0] else kit.look.text, bold = true).apply { setTextIsSelectable(true) })
            c.add(box, top = 12)
            c.add(kit.label("Paste your stream key there and tap Send. It goes straight to this Quest over your Wi-Fi.\nThis page stops working when you leave this screen.",
                15f, kit.look.faint).apply { maxWidth = dp(640) }, top = 12)
            val dot = kit.label("●  Waiting for your phone…", 18f, kit.look.gold[1], bold = true)
            kit.pulse(dot)
            c.add(dot, top = 14)
        }
        c.add(kit.button("Back", Kit.Kind.DARK, 20f, 12, 28) { showSetup() }, top = 20)
        a.place(c)
    }

    private fun applyForm(f: Map<String, String>) {
        val plat = f["platform"]?.takeIf { it in setOf("twitch", "youtube", "tiktok", "custom") }
        if (plat != null) prefs.livePlatform = plat
        val p = prefs.livePlatform
        f["server"]?.takeIf { it.isNotBlank() }?.let { prefs.setLiveServer(p, it) }
        f["key"]?.takeIf { it.isNotBlank() }?.let { prefs.setLiveKey(p, it) }
        f["chat"]?.takeIf { it.isNotBlank() }?.let { prefs.setLiveChat(p, it) }
        note = "✔ Got it from your phone (${LiveDefaults.name(p)})."
        showSetup()
    }

    fun stopKeyDrop() { keyDrop?.stop(); keyDrop = null }

    // ================================================================ live screen
    fun showLive() {
        val c = a.begin("liveon")
        v.clear()
        val s = LiveState.setup
        val head = kit.row()
        val badge = kit.label("…", 20f, 0xFFFFFFFF.toInt(), bold = true).apply { setPadding(dp(14), dp(5), dp(14), dp(5)) }
        v["badge"] = badge
        head.add(badge)
        head.add(kit.hspace(14))
        head.add(kit.heading(if (s?.test == true) "Test stream" else LiveDefaults.name(s?.platform ?: prefs.livePlatform), 32f))
        head.add(kit.hspace(14))
        v["timer"] = kit.label("", 22f, kit.look.muted, bold = true).also { head.add(it) }
        c.add(head)
        v["stats"] = kit.label("", 15f, kit.look.faint).also { c.add(it, top = 4) }
        v["note"] = kit.label("", 15f, 0xFFFFC870.toInt()).apply { maxWidth = dp(900) }.also { c.add(it, top = 4) }

        val two = kit.row()
        val left = kit.column()
        val portrait = s?.portrait == true
        val pw = if (portrait) 216 else 512
        val ph = if (portrait) 384 else 288
        val frame = kit.card(pad = 8)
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
        frame.add(tv, dp(pw), dp(ph))
        left.add(frame)
        left.add(kit.label("What your viewers see", 13f, kit.look.faint), top = 4)

        val r1 = kit.row()
        r1.add(kit.button("✂ Clip ${prefs.clipSeconds} s", Kit.Kind.GOLD, 18f, 10, 18) { LiveService.current?.clip() })
        r1.add(kit.hspace(8))
        r1.add(kit.button(if (LiveState.mic) "🎙️ Mic ON" else "🎙️ Mic OFF", if (LiveState.mic) Kit.Kind.GOLD else Kit.Kind.DARK, 16f, 10, 14) {
            LiveService.current?.setAudio(LiveState.game, !LiveState.mic); showLive()
        })
        r1.add(kit.hspace(8))
        r1.add(kit.button(if (LiveState.game) "🎮 Game ON" else "🎮 Game OFF", if (LiveState.game) Kit.Kind.GOLD else Kit.Kind.DARK, 16f, 10, 14) {
            LiveService.current?.setAudio(!LiveState.game, LiveState.mic); showLive()
        })
        left.add(r1, top = 10)
        val r2 = kit.row()
        r2.add(kit.button(if (LiveState.tts) "🗣️ Read chat ON" else "🗣️ Read chat OFF", if (LiveState.tts) Kit.Kind.GOLD else Kit.Kind.DARK, 16f, 10, 14) {
            LiveService.current?.setTts(!LiveState.tts); showLive()
        })
        r2.add(kit.hspace(8))
        r2.add(kit.button("🎨 Overlays", Kit.Kind.DARK, 16f, 10, 14) { showOverlays("liveon") })
        left.add(r2, top = 8)
        left.add(kit.button(if (s?.test == true) "STOP TEST" else "END STREAM", Kit.Kind.RED, 24f, 14, 40) {
            a.startService(Intent(a, LiveService::class.java).setAction(LiveService.ACTION_STOP))
        }, top = 14)
        two.add(left)
        two.add(kit.hspace(20))

        val chatCard = kit.card(pad = 16).apply { gravity = Gravity.START }
        chatCard.add(kit.label("Chat", 20f, kit.look.text, bold = true).apply { gravity = Gravity.START })
        v["chatStatus"] = kit.label("", 13f, kit.look.faint).apply { gravity = Gravity.START }.also { chatCard.add(it) }
        v["chat"] = kit.label("", 16f, kit.look.text).apply { gravity = Gravity.START; maxLines = 16 }.also { chatCard.add(it, dp(400), top = 8) }
        two.add(chatCard, dp(432), LinearLayout.LayoutParams.MATCH_PARENT)
        c.add(two, top = 12)
        c.add(kit.label("Meta doesn't let apps float over games, so turn on Read chat to hear it while you play (only you hear it).",
            13f, kit.look.faint).apply { maxWidth = dp(900) }, top = 10)
        a.place(c)
        paintLive()
    }

    private fun attachPreview() {
        val svc = LiveService.current ?: return
        val surf = previewSurface ?: return
        if (previewOn === svc) return
        previewOn = svc
        svc.setPreview(surf)
    }

    /** Refreshes the live screen's numbers (called on every LiveState change). */
    fun paintLive() {
        if (a.screen != "liveon") return
        if (!LiveState.running) {
            note = LiveState.note.ifEmpty { null }?.let { if (it.startsWith("Stream ended")) "✔ $it" else it }
            showSetup()
            return
        }
        attachPreview()
        val st = LiveState.status
        v["badge"]?.apply {
            text = when (st) { "live" -> "●  LIVE"; "test" -> "TEST"; "reconnecting" -> "Reconnecting…"; "connecting" -> "Connecting…"; else -> "Starting…" }
            background = kit.rounded(if (st == "live") kit.look.pink else kit.look.darkBtn, 14, 2)
        }
        val t0 = LiveState.startedAt
        val secs = if (t0 > 0) (System.currentTimeMillis() - t0) / 1000 else 0
        v["timer"]?.text = if (t0 > 0) (if (secs >= 3600) String.format("%d:%02d:%02d", secs / 3600, secs / 60 % 60, secs % 60)
            else String.format("%d:%02d", secs / 60, secs % 60)) else ""
        val parts = mutableListOf(LiveState.outLabel)
        if (st == "live") parts.add(String.format("%.1f Mbps out", LiveState.kbps / 1000.0))
        parts.add("${LiveState.fps} fps")
        if (LiveState.dropped > 0) parts.add("${LiveState.dropped} frames dropped")
        if (LiveState.battery >= 0) parts.add("🔋 ${LiveState.battery}%")
        v["stats"]?.text = parts.filter { it.isNotEmpty() }.joinToString("  ·  ")
        v["note"]?.text = listOf(LiveState.note, LiveState.clipNote).filter { it.isNotBlank() }.joinToString("\n")
        v["chatStatus"]?.text = LiveState.chatStatus
        val lines = LiveState.chatSnapshot().takeLast(16)
        v["chat"]?.text = if (lines.isEmpty()) "Nothing yet." else lines.joinToString("\n") { m ->
            val icon = when (m.kind) { "chat" -> ""; "follow" -> "➕ "; "sub", "member" -> "⭐ "; "raid" -> "🚀 "; else -> "🎁 " }
            "$icon${m.name}${if (m.isEvent) " " else ": "}${m.text}"
        }
    }

    // ================================================================ overlays
    fun showOverlays(from: String) {
        overlaysFrom = from
        val c = a.begin("overlays")
        val o = prefs.overlay
        val belowOk = (LiveState.setup?.let { it.portrait && it.fit } ?: false) || (prefs.liveLayout == "portrait" && prefs.livePortrait == "fit")
        c.add(kit.heading("Overlays", 40f))
        c.add(kit.label("Drawn on your stream, on top of the game. While you're live, changes show up straight away.", 16f, kit.look.muted).apply { maxWidth = dp(760) }, top = 4)

        val badgeText = field(o.badgeText, "e.g. your name or !commands").apply { minWidth = dp(320); maxWidth = dp(320); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES }
        val goalLabel = field(o.goalLabel, "Goal name").apply { minWidth = dp(320); maxWidth = dp(320); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES }
        fun texts(cfg: OverlayConfig) = cfg.copy(badgeText = badgeText.text.toString().trim().take(60), goalLabel = goalLabel.text.toString().trim().take(40))
        fun save(change: (OverlayConfig) -> OverlayConfig) {
            prefs.overlay = change(texts(prefs.overlay))
            LiveState.overlayVersion++
            LiveService.current?.overlayChanged()
            showOverlays(overlaysFrom)
        }
        fun corners(cur: String, onPick: (String) -> Unit) = a.seg(
            listOf("tl" to "↖", "tr" to "↗", "bl" to "↙", "br" to "↘") + if (belowOk) listOf("below" to "Below game") else emptyList(),
            if (!belowOk && cur == "below") "bl" else cur, 16f, onPick)

        val look = section(c, "Look", 820)
        rowIn(look, "Style", "Gold matches Casnt; Clean is plain and dark",
            a.seg(listOf("gold" to "Gold", "clean" to "Clean"), o.style, 16f) { s -> save { it.copy(style = s) } })

        val t = section(c, "LIVE timer", 820)
        rowIn(t, "Show LIVE timer", "A red LIVE badge with how long you've been live", kit.toggle(o.timerOn) { on -> save { it.copy(timerOn = on) } })
        if (o.timerOn) rowIn(t, "Where", "", corners(o.timerCorner) { k -> save { it.copy(timerCorner = k) } })

        val b = section(c, "Text badge", 820)
        rowIn(b, "Show text badge", "", kit.toggle(o.badgeOn) { on -> save { it.copy(badgeOn = on) } })
        rowIn(b, "Text", "Tap Done on the keyboard to update", badgeText)
        badgeText.setOnEditorActionListener { _, _, _ -> save { it }; true }
        if (o.badgeOn) rowIn(b, "Where", "", corners(o.badgeCorner) { k -> save { it.copy(badgeCorner = k) } })

        val l = section(c, "Logo", 820)
        val lr = kit.row()
        lr.add(kit.button(if (o.logoUri.isEmpty()) "Pick image" else "Change", Kit.Kind.GOLD, 16f, 9, 16) { prefs.overlay = texts(prefs.overlay); a.pickLogo() })
        if (o.logoUri.isNotEmpty()) {
            lr.add(kit.hspace(8))
            lr.add(kit.button("Remove", Kit.Kind.DARK, 16f, 9, 16) { save { it.copy(logoUri = "") } })
        }
        rowIn(l, "Your logo", if (o.logoUri.isEmpty()) "A PNG with a see-through background looks best" else "Logo picked", lr)
        if (o.logoUri.isNotEmpty()) {
            rowIn(l, "Size", "", a.seg(listOf("s" to "Small", "m" to "Medium", "l" to "Large"), o.logoSize, 16f) { z -> save { it.copy(logoSize = z) } })
            rowIn(l, "Where", "", corners(o.logoCorner) { k -> save { it.copy(logoCorner = k) } })
        }

        val ch = section(c, "Chat on stream", 820)
        rowIn(ch, "Show chat on the stream", "", kit.toggle(o.chatOn) { on -> save { it.copy(chatOn = on) } })
        if (o.chatOn) {
            rowIn(ch, "Where", if (belowOk) "Below game uses the space under the game in portrait Fit" else "", corners(o.chatCorner) { k -> save { it.copy(chatCorner = k) } })
            rowIn(ch, "Hide old messages", "Messages leave the stream after 45 s", kit.toggle(o.chatFade) { on -> save { it.copy(chatFade = on) } })
        }

        val al = section(c, "Alerts", 820)
        rowIn(al, "Pop-up alerts", "Follows, subs, members, gifts, bits, raids and Super Chats (what each platform shares)",
            kit.toggle(o.alertsOn) { on -> save { it.copy(alertsOn = on) } })

        val g = section(c, "Goal", 820)
        rowIn(g, "Show a goal bar", "", kit.toggle(o.goalOn) { on -> save { it.copy(goalOn = on) } })
        if (o.goalOn) {
            rowIn(g, "Name", "Tap Done on the keyboard to update", goalLabel)
            goalLabel.setOnEditorActionListener { _, _, _ -> save { it }; true }
            rowIn(g, "Target", "", a.seg(listOf(5, 10, 25, 50, 100).map { it.toString() to it.toString() }, o.goalTarget.toString(), 15f) { n -> save { it.copy(goalTarget = n.toInt()) } })
            rowIn(g, "Counts", "TikTok follows need Casnt on your PC; Twitch and YouTube share subs/members",
                a.seg(listOf("follow" to "Follows", "sub" to "Subs", "gift" to "Gifts", "manual" to "Only me"), o.goalCounts, 15f) { k -> save { it.copy(goalCounts = k) } })
            val cr = kit.row()
            cr.add(kit.button("−", Kit.Kind.DARK, 20f, 6, 18) { prefs.goalCount = maxOf(0, prefs.goalCount - 1); save { it } })
            cr.add(kit.hspace(10))
            cr.add(kit.label("${prefs.goalCount} / ${o.goalTarget}", 22f, kit.look.text, bold = true))
            cr.add(kit.hspace(10))
            cr.add(kit.button("+", Kit.Kind.GOLD, 20f, 6, 18) { prefs.goalCount = prefs.goalCount + 1; save { it } })
            cr.add(kit.hspace(10))
            cr.add(kit.button("Reset", Kit.Kind.DARK, 15f, 8, 14) { prefs.goalCount = 0; save { it } })
            rowIn(g, "Count", "", cr)
            rowIn(g, "Where", "", corners(o.goalCorner) { k -> save { it.copy(goalCorner = k) } })
        }

        c.add(kit.button("Done", sizeSp = 22f) {
            prefs.overlay = texts(prefs.overlay)
            LiveState.overlayVersion++
            LiveService.current?.overlayChanged()
            back()
        }, top = 20)
        a.place(c, scroll = true)
    }

    fun onLogoPicked(uri: Uri) {
        prefs.overlay = prefs.overlay.copy(logoUri = uri.toString())
        LiveState.overlayVersion++
        LiveService.current?.overlayChanged()
        showOverlays(overlaysFrom)
    }

    /** Back from the overlay editor or phone screen. */
    fun back() {
        when (a.screen) {
            "overlays" -> if (overlaysFrom == "liveon" && LiveState.running) showLive() else showSetup()
            "keydrop" -> showSetup()
            "liveon" -> a.moveTaskToBack(true)
            else -> a.showHome()
        }
    }
}
