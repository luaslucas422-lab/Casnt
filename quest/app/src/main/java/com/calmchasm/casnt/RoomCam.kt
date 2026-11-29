package com.calmchasm.casnt

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.MediaMetadata
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.HandlerThread
import android.service.notification.NotificationListenerService
import android.view.Surface

/**
 * Room cam: the Quest 3 / 3S passthrough cameras (Horizon OS v74+ "Passthrough Camera API").
 * They show up as normal Android cameras once Casnt has the camera + headset camera permissions.
 * Meta may only give camera frames while Casnt is in front of you.
 */
class RoomCam(private val ctx: Context, private val onStatus: (String) -> Unit) {
    private val thread = HandlerThread("casnt-roomcam").apply { start() }
    private val h = Handler(thread.looper)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null

    companion object {
        const val W = 1280
        const val H = 960
        const val PERMISSION = "horizonos.permission.HEADSET_CAMERA"

        private val SOURCE = CameraCharacteristics.Key("com.meta.extra_metadata.camera_source", Int::class.javaObjectType)
        private val POSITION = CameraCharacteristics.Key("com.meta.extra_metadata.position", Int::class.javaObjectType)

        /** The passthrough camera to use (the left one), or null. */
        fun pick(ctx: Context): String? {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val ids = try { cm.cameraIdList.toList() } catch (_: Exception) { return null }
            var fallback: String? = null
            for (id in ids) {
                val c = try { cm.getCameraCharacteristics(id) } catch (_: Exception) { continue }
                val src = try { c.get(SOURCE) } catch (_: Exception) { null }
                val pos = try { c.get(POSITION) } catch (_: Exception) { null }
                if (src == 0 && pos == 0) return id
                if (src == 0 && fallback == null) fallback = id
            }
            return fallback ?: ids.firstOrNull()
        }
    }

    @SuppressLint("MissingPermission")
    fun open(surface: Surface) {
        val id = pick(ctx) ?: run { onStatus("This Quest has no passthrough camera Casnt can use (needs Quest 3/3S, Horizon OS v74+)"); return }
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    try {
                        @Suppress("DEPRECATION")
                        d.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                session = s
                                try {
                                    val req = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(surface) }.build()
                                    s.setRepeatingRequest(req, null, h)
                                    onStatus("Room cam on")
                                } catch (e: Exception) { onStatus("Room cam: ${e.message}") }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) { onStatus("Room cam couldn't start") }
                        }, h)
                    } catch (e: Exception) { onStatus("Room cam: ${e.message}") }
                }
                override fun onDisconnected(d: CameraDevice) { d.close(); onStatus("Room cam paused (Meta only allows it while Casnt is in front)") }
                override fun onError(d: CameraDevice, error: Int) { d.close(); onStatus("Room cam error $error") }
            }, h)
        } catch (e: SecurityException) {
            onStatus("Room cam needs the camera permission (Overlays → Room cam)")
        } catch (e: Exception) {
            onStatus("Room cam: ${e.message}")
        }
    }

    fun close() {
        try { session?.close() } catch (_: Exception) { }
        try { device?.close() } catch (_: Exception) { }
        session = null; device = null
        thread.quitSafely()
    }
}

/**
 * Lets Casnt see what music is playing on the Quest, for the Now playing overlay.
 * Android only allows this after you turn on Casnt under Notification access.
 */
class NowPlayingListener : NotificationListenerService() {
    companion object {
        @Volatile var connected = false

        /** "Song — Artist" playing on the Quest, or "". */
        fun current(ctx: Context): String {
            if (!connected) return ""
            return try {
                val msm = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
                val c = msm.getActiveSessions(ComponentName(ctx, NowPlayingListener::class.java))
                    .firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING } ?: return ""
                val md = c.metadata ?: return ""
                val title = md.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty()
                val artist = md.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty()
                if (title.isEmpty()) "" else if (artist.isEmpty()) title else "$title — $artist"
            } catch (_: Exception) { "" }
        }
    }

    override fun onListenerConnected() { connected = true }
    override fun onListenerDisconnected() { connected = false }
}
