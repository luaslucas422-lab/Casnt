package com.calmchasm.casnt

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Go Live video path: the Quest view (from MediaProjection) is drawn with OpenGL into the stream
 * encoder, cropped or fitted for portrait, with the overlay on top. It can also draw a small
 * live preview into the Casnt panel.
 */
class Compositor(
    private val outW: Int, private val outH: Int,
    private val capW: Int, private val capH: Int,
    fps: Int, private val portraitFit: Boolean,
    /** Offline (clip export): draw every frame as it arrives, no pacing, then call [onDrawn]. */
    private val offline: Boolean = false,
) {
    @Volatile var onDrawn: (() -> Unit)? = null
    /** False on full-screen scenes (Starting soon, BRB…): the game is hidden. */
    @Volatile var showGame = true
    /** PNGTuber: show the talking picture and bounce. */
    @Volatile var talking = false

    /** A picture-in-picture layer: a bitmap (facecam, PNGTuber) or a live camera (room cam). */
    private class Layer {
        var tex = 0
        var oes = false
        var ready = false
        var pending: Bitmap? = null
        var st: SurfaceTexture? = null
        var surface: Surface? = null
        val matrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    }
    private val layers = HashMap<String, Layer>()
    @Volatile private var layerRects: Map<String, android.graphics.RectF> = emptyMap()
    private val startNs = System.nanoTime()
    private val thread = HandlerThread("casnt-gl").apply { start() }
    private val h = Handler(thread.looper)
    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var cfg: EGLConfig? = null
    private var enc: EGLSurface = EGL14.EGL_NO_SURFACE
    private var prev: EGLSurface = EGL14.EGL_NO_SURFACE
    private var prevW = 0
    private var prevH = 0
    private var st: SurfaceTexture? = null
    private var capture: Surface? = null
    private var oesTex = 0
    private var ovTex = 0
    private var oesProg = 0
    private var texProg = 0
    private val texMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private var pendingOverlay: Bitmap? = null
    private var overlayLock: Any = Any()
    private var hasOverlay = false
    private var haveFrame = false
    private var lastDrawNs = 0L
    private var nextDrawNs = 0L
    private var lastTs = 0L
    private var lastPreviewNs = 0L
    private val frameNs = 1_000_000_000L / fps
    @Volatile private var released = false

    /** Frames drawn into the encoder (for the fps readout). */
    @Volatile var framesOut = 0L
        private set

    /** Where the game sits in the output, in pixels from the top (portrait Fit leaves room around it). */
    val bandTop: Float
    val bandBottom: Float

    init {
        if (portraitFit) {
            val bandH = outW * capH.toFloat() / capW
            bandTop = (outH - bandH) * 0.38f
            bandBottom = bandTop + bandH
        } else { bandTop = 0f; bandBottom = outH.toFloat() }
    }

    /** Sets up OpenGL on [encoderSurface] and returns the Surface the capture should draw into. */
    fun start(encoderSurface: Surface): Surface? {
        var result: Surface? = null
        val done = CountDownLatch(1)
        h.post {
            try { result = setup(encoderSurface) } catch (_: Exception) { result = null }
            done.countDown()
        }
        done.await(5, TimeUnit.SECONDS)
        if (result != null && !offline) h.postDelayed(ticker, 200)
        return result
    }

    private fun setup(encoderSurface: Surface): Surface? {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) return null
        val recordable = 0x3142 // EGL_RECORDABLE_ANDROID
        for (alpha in intArrayOf(8, 0)) {
            val attribs = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, alpha,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, recordable, 1, EGL14.EGL_NONE)
            val configs = arrayOfNulls<EGLConfig>(1)
            val n = IntArray(1)
            if (EGL14.eglChooseConfig(dpy, attribs, 0, configs, 0, 1, n, 0) && n[0] > 0) { cfg = configs[0]; break }
        }
        val c = cfg ?: return null
        ctx = EGL14.eglCreateContext(dpy, c, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        if (ctx == EGL14.EGL_NO_CONTEXT) return null
        enc = EGL14.eglCreateWindowSurface(dpy, c, encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
        if (enc == EGL14.EGL_NO_SURFACE) return null
        if (!EGL14.eglMakeCurrent(dpy, enc, enc, ctx)) return null

        oesProg = program(VERT, OES_FRAG)
        texProg = program(VERT, TEX_FRAG)
        if (oesProg == 0 || texProg == 0) return null
        val t = IntArray(2)
        GLES20.glGenTextures(2, t, 0)
        oesTex = t[0]; ovTex = t[1]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        texParams(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ovTex)
        texParams(GLES20.GL_TEXTURE_2D)

        val tex = SurfaceTexture(oesTex)
        tex.setDefaultBufferSize(capW, capH)
        tex.setOnFrameAvailableListener({ onFrame() }, h)
        st = tex
        return Surface(tex).also { capture = it }
    }

    private fun texParams(target: Int) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun shader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) { GLES20.glDeleteShader(s); return 0 }
        return s
    }

    private fun program(v: String, f: String): Int {
        val vs = shader(GLES20.GL_VERTEX_SHADER, v)
        val fs = shader(GLES20.GL_FRAGMENT_SHADER, f)
        if (vs == 0 || fs == 0) return 0
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glBindAttribLocation(p, 0, "aPos")
        GLES20.glBindAttribLocation(p, 1, "aTex")
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) { GLES20.glDeleteProgram(p); return 0 }
        return p
    }

    // ---------------------------------------------------------------- frames
    private fun onFrame() {
        if (released) return
        val tex = st ?: return
        try {
            tex.updateTexImage()
            tex.getTransformMatrix(texMatrix)
        } catch (_: Exception) { return }
        haveFrame = true
        val now = System.nanoTime()
        if (offline) { draw(tex.timestamp, now); onDrawn?.invoke(); return }
        // the Quest renders at 72-120 Hz: only pass on frames at the stream's fps
        if (now < nextDrawNs - 2_000_000L) return
        nextDrawNs = if (now - nextDrawNs > frameNs) now + frameNs else nextDrawNs + frameNs
        draw(tex.timestamp, now)
    }

    /** Keeps the stream (and overlay changes) moving when the view is still. */
    private val ticker = object : Runnable {
        override fun run() {
            if (released) return
            val now = System.nanoTime()
            val stale = now - lastDrawNs > 250_000_000L
            val overlayWaiting = synchronized(this@Compositor) { pendingOverlay != null } && now - lastDrawNs > frameNs
            if ((haveFrame && stale) || overlayWaiting) draw(0L, now)
            h.postDelayed(this, 100)
        }
    }

    private fun draw(frameTs: Long, now: Long) {
        uploadOverlay()
        if (!EGL14.eglMakeCurrent(dpy, enc, enc, ctx)) return
        scene(outW, outH)
        var ts = if (frameTs > 0) frameTs else now
        if (ts <= lastTs) ts = lastTs + 1000
        lastTs = ts
        EGLExt.eglPresentationTimeANDROID(dpy, enc, ts)
        EGL14.eglSwapBuffers(dpy, enc)
        framesOut++
        lastDrawNs = now
        if (prev != EGL14.EGL_NO_SURFACE && now - lastPreviewNs > 66_000_000L) {
            lastPreviewNs = now
            if (EGL14.eglMakeCurrent(dpy, prev, prev, ctx)) {
                scene(prevW, prevH)
                EGL14.eglSwapBuffers(dpy, prev)
            }
        }
    }

    private fun setQuad(x0: Float, y0: Float, x1: Float, y1: Float, u0: Float, v0: Float, u1: Float, v1: Float) {
        // triangle strip: bottom-left, bottom-right, top-left, top-right (x, y, u, v)
        quad.clear()
        quad.put(floatArrayOf(x0, y0, u0, v0, x1, y0, u1, v0, x0, y1, u0, v1, x1, y1, u1, v1))
        quad.position(0)
    }

    private fun drawQuad(prog: Int, target: Int, texId: Int, matrix: FloatArray) {
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, texId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uS"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTex"), 1, false, matrix, 0)
        quad.position(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(0)
        quad.position(2)
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(1)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun scene(vw: Int, vh: Int) {
        GLES20.glViewport(0, 0, vw, vh)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glClearColor(0.07f, 0.05f, 0.02f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        if (haveFrame && showGame) {
            val outAspect = outW.toFloat() / outH
            val capAspect = capW.toFloat() / capH
            var u0 = 0f; var u1 = 1f; var v0 = 0f; var v1 = 1f
            var y0 = -1f; var y1 = 1f
            if (portraitFit) {
                y1 = 1f - 2f * bandTop / outH
                y0 = 1f - 2f * bandBottom / outH
            } else if (capAspect > outAspect + 0.01f) {
                val fw = outAspect / capAspect
                u0 = (1f - fw) / 2f; u1 = u0 + fw
            } else if (capAspect < outAspect - 0.01f) {
                val fh = capAspect / outAspect
                v0 = (1f - fh) / 2f; v1 = v0 + fh
            }
            setQuad(-1f, y0, 1f, y1, u0, v0, u1, v1)
            drawQuad(oesProg, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex, texMatrix)
        }
        drawLayers()
        if (hasOverlay) {
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA) // bitmaps are premultiplied
            setQuad(-1f, -1f, 1f, 1f, 0f, 1f, 1f, 0f) // bitmap rows go top-down
            drawQuad(texProg, GLES20.GL_TEXTURE_2D, ovTex, identity)
            GLES20.glDisable(GLES20.GL_BLEND)
        }
    }

    // ---------------------------------------------------------------- layers
    /** Where each layer goes, in stream pixels (from the overlay painter). */
    fun setLayerRects(r: Map<String, android.graphics.RectF>) { layerRects = r }

    /** Shows [bmp] in layer [id] (e.g. a facecam frame). Casnt owns the bitmap after this. */
    fun setLayerBitmap(id: String, bmp: Bitmap) {
        h.post {
            if (released) { bmp.recycle(); return@post }
            val l = layers.getOrPut(id) { Layer() }
            l.pending?.recycle()
            l.pending = bmp
        }
    }

    fun removeLayer(id: String) {
        h.post {
            val l = layers.remove(id) ?: return@post
            if (l.tex != 0) GLES20.glDeleteTextures(1, intArrayOf(l.tex), 0)
            l.pending?.recycle()
            try { l.surface?.release() } catch (_: Exception) { }
            try { l.st?.release() } catch (_: Exception) { }
        }
    }

    /** A live camera layer: returns a Surface for the camera to draw into ([w]×[h]). */
    fun cameraLayer(id: String, w: Int, h0: Int): Surface? {
        var out: Surface? = null
        val done = CountDownLatch(1)
        h.post {
            try {
                if (released) return@post
                val t = IntArray(1)
                GLES20.glGenTextures(1, t, 0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, t[0])
                texParams(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
                val l = Layer().apply { tex = t[0]; oes = true }
                val tex = SurfaceTexture(t[0])
                tex.setDefaultBufferSize(w, h0)
                tex.setOnFrameAvailableListener({
                    try { tex.updateTexImage(); tex.getTransformMatrix(l.matrix); l.ready = true } catch (_: Exception) { }
                }, h)
                l.st = tex
                l.surface = Surface(tex)
                layers[id] = l
                out = l.surface
            } finally { done.countDown() }
        }
        done.await(3, TimeUnit.SECONDS)
        return out
    }

    private fun drawLayers() {
        if (layers.isEmpty()) return
        val rects = layerRects
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        for (id in listOf("roomcam", "facecam", "pngtuber")) {
            val r = rects[id] ?: continue
            var l = layers[id] ?: continue
            if (id == "pngtuber" && talking) layers["pngtuber_talk"]?.let { t -> upload(t); if (t.ready) l = t }
            upload(l)
            if (!l.ready) continue
            var top = r.top
            var bottom = r.bottom
            if (id == "pngtuber" && talking) {
                val bounce = (Math.abs(Math.sin((System.nanoTime() - startNs) / 1e9 * 9.0)) * 10.0 * outH / 720.0).toFloat()
                top -= bounce; bottom -= bounce
            }
            val x0 = 2f * r.left / outW - 1f
            val x1 = 2f * r.right / outW - 1f
            val y1 = 1f - 2f * top / outH
            val y0 = 1f - 2f * bottom / outH
            if (l.oes) {
                setQuad(x0, y0, x1, y1, 0f, 0f, 1f, 1f)
                drawQuad(oesProg, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, l.tex, l.matrix)
            } else {
                setQuad(x0, y0, x1, y1, 0f, 1f, 1f, 0f)
                drawQuad(texProg, GLES20.GL_TEXTURE_2D, l.tex, identity)
            }
        }
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun upload(l: Layer) {
        val b = l.pending ?: return
        l.pending = null
        if (l.tex == 0) {
            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            l.tex = t[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, l.tex)
            texParams(GLES20.GL_TEXTURE_2D)
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, l.tex)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0)
        b.recycle()
        l.ready = true
    }

    // ---------------------------------------------------------------- overlay + preview
    /** Hands over a freshly painted overlay. [lock] guards the bitmap while it's uploaded. */
    fun setOverlay(bmp: Bitmap?, lock: Any) {
        synchronized(this) { pendingOverlay = bmp; overlayLock = lock; if (bmp == null) clearOverlay = true }
    }

    private var clearOverlay = false

    private fun uploadOverlay() {
        val (bmp, lock, clear) = synchronized(this) {
            val r = Triple(pendingOverlay, overlayLock, clearOverlay)
            pendingOverlay = null; clearOverlay = false
            r
        }
        if (clear && bmp == null) { hasOverlay = false; return }
        if (bmp == null) return
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ovTex)
        synchronized(lock) { if (!bmp.isRecycled) GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0) }
        hasOverlay = true
    }

    /** Shows a live preview in [surface] (a TextureView's), or stops it with null. */
    fun setPreview(surface: Surface?) {
        h.post {
            if (released) return@post
            if (prev != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(dpy, enc, enc, ctx)
                EGL14.eglDestroySurface(dpy, prev)
                prev = EGL14.EGL_NO_SURFACE
            }
            val c = cfg ?: return@post
            if (surface != null && surface.isValid) {
                prev = try { EGL14.eglCreateWindowSurface(dpy, c, surface, intArrayOf(EGL14.EGL_NONE), 0) } catch (_: Exception) { EGL14.EGL_NO_SURFACE }
                if (prev != EGL14.EGL_NO_SURFACE) {
                    val v = IntArray(1)
                    EGL14.eglQuerySurface(dpy, prev, EGL14.EGL_WIDTH, v, 0); prevW = v[0]
                    EGL14.eglQuerySurface(dpy, prev, EGL14.EGL_HEIGHT, v, 0); prevH = v[0]
                    lastPreviewNs = 0L
                }
            }
        }
    }

    /** Like [setPreview] but waits, so the TextureView can safely let go of its surface. */
    fun clearPreviewNow() {
        val done = CountDownLatch(1)
        setPreview(null)
        h.post { done.countDown() }
        done.await(1, TimeUnit.SECONDS)
    }

    fun release() {
        val done = CountDownLatch(1)
        h.post {
            released = true
            h.removeCallbacks(ticker)
            try {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (prev != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, prev)
                if (enc != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, enc)
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
                EGL14.eglReleaseThread()
            } catch (_: Exception) { }
            prev = EGL14.EGL_NO_SURFACE; enc = EGL14.EGL_NO_SURFACE; ctx = EGL14.EGL_NO_CONTEXT
            for (l in layers.values) {
                l.pending?.recycle()
                try { l.surface?.release() } catch (_: Exception) { }
                try { l.st?.release() } catch (_: Exception) { }
            }
            layers.clear()
            try { capture?.release() } catch (_: Exception) { }
            try { st?.release() } catch (_: Exception) { }
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
        thread.quitSafely()
    }

    private companion object {
        const val VERT = """
attribute vec4 aPos;
attribute vec2 aTex;
uniform mat4 uTex;
varying vec2 vTex;
void main() {
    gl_Position = aPos;
    vTex = (uTex * vec4(aTex, 0.0, 1.0)).xy;
}"""
        const val OES_FRAG = """#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vTex;
uniform samplerExternalOES uS;
void main() { gl_FragColor = texture2D(uS, vTex); }"""
        const val TEX_FRAG = """precision mediump float;
varying vec2 vTex;
uniform sampler2D uS;
void main() { gl_FragColor = texture2D(uS, vTex); }"""
    }
}
