package com.calmchasm.casnt

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A PC this Quest has paired with. */
data class SavedPc(val pcId: String, val pcName: String, val token: String, val lastHost: String, val port: Int) {
    fun toJson(): JSONObject = JSONObject()
        .put("pcId", pcId).put("pcName", pcName).put("token", token).put("lastHost", lastHost).put("port", port)

    companion object {
        fun fromJson(o: JSONObject) = SavedPc(
            o.getString("pcId"), o.getString("pcName"), o.getString("token"),
            o.optString("lastHost", ""), o.optInt("port", Proto.PORT),
        )
    }
}

/** Everything Casnt remembers on the headset. */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("casnt", Context.MODE_PRIVATE)

    val deviceId: String
        get() = sp.getString("deviceId", null) ?: UUID.randomUUID().toString().also {
            sp.edit().putString("deviceId", it).apply()
        }

    /** The name shown in "Welcome back, ___" and on the PC's cast popup. */
    var userName: String
        get() = sp.getString("userName", "") ?: ""
        set(v) = sp.edit().putString("userName", v.trim().take(32)).apply()

    var showGreeting: Boolean
        get() = sp.getBoolean("showGreeting", true)
        set(v) = sp.edit().putBoolean("showGreeting", v).apply()

    var cartoonUi: Boolean
        get() = sp.getBoolean("cartoonUi", true)
        set(v) = sp.edit().putBoolean("cartoonUi", v).apply()

    /** "dark" or "light" — used when the cartoony look is off. */
    var plainTheme: String
        get() = sp.getString("plainTheme", "dark") ?: "dark"
        set(v) = sp.edit().putString("plainTheme", v).apply()

    var animations: Boolean
        get() = sp.getBoolean("animations", true)
        set(v) = sp.edit().putBoolean("animations", v).apply()

    var sounds: Boolean
        get() = sp.getBoolean("sounds", true)
        set(v) = sp.edit().putBoolean("sounds", v).apply()

    /** "ask", "everything" or "app" — what Cast to PC shares by default. */
    var defaultMode: String
        get() = sp.getString("defaultMode", "ask") ?: "ask"
        set(v) = sp.edit().putString("defaultMode", v).apply()

    /** "pc" (use the PC's setting), "potato", "medium", "good" or "max". */
    var startQuality: String
        get() = sp.getString("startQuality", "pc") ?: "pc"
        set(v) = sp.edit().putString("startQuality", v).apply()

    var micOnStart: Boolean
        get() = sp.getBoolean("micOnStart", true)
        set(v) = sp.edit().putBoolean("micOnStart", v).apply()

    var gameOnStart: Boolean
        get() = sp.getBoolean("gameOnStart", true)
        set(v) = sp.edit().putBoolean("gameOnStart", v).apply()

    var usbInstantConnect: Boolean
        get() = sp.getBoolean("usbInstantConnect", true)
        set(v) = sp.edit().putBoolean("usbInstantConnect", v).apply()

    var autoUpdateCheck: Boolean
        get() = sp.getBoolean("autoUpdateCheck", true)
        set(v) = sp.edit().putBoolean("autoUpdateCheck", v).apply()

    /** Cast Player (Spotify on the PC, controlled from the Quest). Off by default. */
    var castPlayer: Boolean
        get() = sp.getBoolean("castPlayer", false)
        set(v) = sp.edit().putBoolean("castPlayer", v).apply()

    var ttIntroDone: Boolean
        get() = sp.getBoolean("ttIntroDone", false)
        set(v) = sp.edit().putBoolean("ttIntroDone", v).apply()

    var lastPcId: String
        get() = sp.getString("lastPcId", "") ?: ""
        set(v) = sp.edit().putString("lastPcId", v).apply()

    // ---------------- Go Live ----------------
    fun str(key: String, def: String = ""): String = sp.getString(key, def) ?: def
    fun setStr(key: String, v: String) = sp.edit().putString(key, v).apply()
    fun flag(key: String, def: Boolean): Boolean = sp.getBoolean(key, def)
    fun setFlag(key: String, v: Boolean) = sp.edit().putBoolean(key, v).apply()
    fun num(key: String, def: Int): Int = sp.getInt(key, def)
    fun setNum(key: String, v: Int) = sp.edit().putInt(key, v).apply()

    /** "twitch", "youtube", "tiktok" or "custom". */
    var livePlatform: String
        get() = str("livePlatform", "twitch")
        set(v) = setStr("livePlatform", v)

    /** Server URL, stream key and chat channel are kept per platform (only on this headset). */
    fun liveServer(p: String) = str("liveServer_$p", LiveDefaults.server(p))
    fun setLiveServer(p: String, v: String) = setStr("liveServer_$p", v.trim())
    fun liveKey(p: String) = str("liveKey_$p")
    fun setLiveKey(p: String, v: String) = setStr("liveKey_$p", v.trim())
    fun liveChat(p: String) = str("liveChat_$p")
    fun setLiveChat(p: String, v: String) = setStr("liveChat_$p", v.trim())

    /** "landscape" or "portrait". */
    var liveLayout: String
        get() = str("liveLayout", "landscape")
        set(v) = setStr("liveLayout", v)

    /** Portrait: "fill" (zoomed in) or "fit" (game in the middle, room for chat below). */
    var livePortrait: String
        get() = str("livePortrait", "fit")
        set(v) = setStr("livePortrait", v)

    /** "720p30", "720p60", "1080p30" or "1080p60". */
    var liveQuality: String
        get() = str("liveQuality", "720p60")
        set(v) = setStr("liveQuality", v)

    /** "low", "normal" or "high". */
    var liveBitrate: String
        get() = str("liveBitrate", "normal")
        set(v) = setStr("liveBitrate", v)

    /** "everything" or "app". */
    var liveShare: String
        get() = str("liveShare", "everything")
        set(v) = setStr("liveShare", v)

    var liveGame: Boolean
        get() = flag("liveGame", true)
        set(v) = setFlag("liveGame", v)

    var liveMic: Boolean
        get() = flag("liveMic", true)
        set(v) = setFlag("liveMic", v)

    /** Mic volume in %, 50–200. */
    var liveMicVolume: Int
        get() = num("liveMicVolume", 100)
        set(v) = setNum("liveMicVolume", v)

    /** How much a clip saves, in seconds. */
    var clipSeconds: Int
        get() = num("clipSeconds", 30)
        set(v) = setNum("clipSeconds", v)

    /** Read chat aloud in the headset (only you hear it). */
    var chatTts: Boolean
        get() = flag("chatTts", false)
        set(v) = setFlag("chatTts", v)

    /** A little ding in the headset for each chat message. */
    var chatDing: Boolean
        get() = flag("chatDing", true)
        set(v) = setFlag("chatDing", v)

    /** What's drawn on top of the stream. */
    var overlay: OverlayConfig
        get() = OverlayConfig.fromJson(try { JSONObject(str("overlay", "{}")) } catch (_: Exception) { JSONObject() })
        set(v) = setStr("overlay", v.toJson().toString())

    /** Read TikTok chat straight on the Quest (falls back to the PC). */
    var tiktokDirect: Boolean
        get() = flag("tiktokDirect", true)
        set(v) = setFlag("tiktokDirect", v)

    var goalCount: Int
        get() = num("goalCount", 0)
        set(v) = setNum("goalCount", v)

    fun pcs(): List<SavedPc> {
        val arr = JSONArray(sp.getString("pcs", "[]"))
        return (0 until arr.length()).map { SavedPc.fromJson(arr.getJSONObject(it)) }
    }

    fun savePc(pc: SavedPc) {
        val list = pcs().filter { it.pcId != pc.pcId } + pc
        sp.edit().putString("pcs", JSONArray(list.map { it.toJson() }).toString()).apply()
    }

    fun removePc(pcId: String) {
        val list = pcs().filter { it.pcId != pcId }
        sp.edit().putString("pcs", JSONArray(list.map { it.toJson() }).toString()).apply()
        if (lastPcId == pcId) lastPcId = ""
    }
}
