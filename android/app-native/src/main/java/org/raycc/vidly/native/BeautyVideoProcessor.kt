package org.raycc.vidly.native

import android.graphics.Matrix
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import org.webrtc.TextureBufferImpl
import org.webrtc.VideoFrame
import org.webrtc.VideoProcessor
import org.webrtc.VideoSink
import org.webrtc.YuvConverter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * GPU-based beauty filter implemented as an OpenGL ES 2.0 shader pipeline.
 *
 * The processor receives camera frames as OES external textures (via the
 * SurfaceTextureHelper pipeline used by [org.webrtc.VideoSource]). For each
 * frame it:
 *   1. Makes its own EGL context (sharing resources with the camera context)
 *      current on the render thread.
 *   2. Renders the OES texture through a single-pass fragment shader that
 *      performs skin smoothing (9-tap box blur on luma blended with the
 *      original), brightness lift, contrast, and saturation.
 *   3. Captures the result into a fresh GL_TEXTURE_2D RGB texture and wraps
 *      it as a [TextureBufferImpl] which is delivered to the downstream sink.
 *
 * EGL/GL state is created lazily on the first frame so that we can share
 * resources with the camera thread's already-current context. [setSink] with
 * null (fired by VideoSource.dispose) detaches the current GL generation and
 * destroys it on its own render thread; the processor instance stays usable —
 * the client reuses it across camera pipeline rebuilds, and the next frame on
 * the NEW SurfaceTextureHelper thread lazily creates a fresh generation.
 */
class BeautyVideoProcessor : VideoProcessor {

    @Volatile
    var enabled: Boolean = false

    @Volatile
    var intensity: Float = 0.45f
        set(value) {
            field = value.coerceIn(0f, 1f)
        }

    // Whether to horizontally flip the SENDER side of the frame. The front
    // camera's sensor produces a mirrored frame; the local preview re-mirrors
    // it via SurfaceViewRenderer.setMirror(true) to look natural, but the
    // frames handed to the encoder/stream are still mirrored. Flipping here
    // (before the sink) corrects the encoded/remote orientation, while the
    // local renderer's setMirror undoes it again for display. Toggled per
    // front/back camera by NativeWebRtcClient.
    @Volatile
    var flipHorizontally: Boolean = false

    // Reused scratch matrix for the horizontal flip. Lives in normalized [0,1]
    // texture-coordinate space as expected by TextureBuffer.applyTransformMatrix.
    // Reused per-frame; only reset+populated on the camera thread.
    private val flipMatrix = Matrix()
    // Reused scratch matrix that reflects across the texture-space vertical axis
    // (flip t). Needed when the frame's rotation is 90/270 because the flip is
    // applied BEFORE rotation, and a 90/270 rotation swaps the axes — so to get
    // a horizontal mirror in display space we must flip the perpendicular axis
    // in texture space.
    private val flipMatrixRotated = Matrix()

    init {
        // Pre-build the two flip variants once. applyTransformMatrix concats
        // our matrix with the buffer's existing transform, so each just needs
        // to express "mirror" in normalized [0,1] coords; we pick which to use
        // per-frame based on frame.rotation.
        flipMatrix.reset()
        flipMatrix.preScale(-1f, 1f)      // mirror across vertical axis (s)
        flipMatrix.postTranslate(1f, 0f)  // remap back into [0,1]
        flipMatrixRotated.reset()
        flipMatrixRotated.preScale(1f, -1f)     // mirror across horizontal axis (t)
        flipMatrixRotated.postTranslate(0f, 1f) // remap back into [0,1]
    }

    @Volatile
    private var sink: VideoSink? = null

    private data class PooledTexture(val textureId: Int, val width: Int, val height: Int)

    // One GL "generation": everything created on (and owned by) one
    // SurfaceTextureHelper render thread. Grouped so that a capture-pipeline
    // rebuild can hand the old generation to its own (old) thread for
    // destruction while a fresh generation is created lazily on the new
    // thread — the two never share fields, so they cannot race.
    private class Gl(val handler: Handler) {
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

        var program: Int = 0
        var aPositionLoc: Int = -1
        var aTexCoordLoc: Int = -1
        var uTexMatrixLoc: Int = -1
        var uTextureLoc: Int = -1
        var uTexelSizeLoc: Int = -1
        var uIntensityLoc: Int = -1
        var uBrightnessLoc: Int = -1
        var uContrastLoc: Int = -1
        var uSaturationLoc: Int = -1

        var fbo: Int = 0
        var vertexBuffer: FloatBuffer? = null
        var texCoordBuffer: FloatBuffer? = null
        var yuvConverter: YuvConverter? = null
        // Per-frame scratch owned strictly by this generation's render thread.
        val texMatrix4 = FloatArray(16)
        val androidMatrix3 = FloatArray(9)
        // Set on the render thread once release() ran; late texture-recycle
        // posts check it so they never touch the destroyed context.
        var released = false
        val texturePool = mutableListOf<PooledTexture>()
    }

    // Written on the render thread (lazy init) and on whatever thread calls
    // setSink(null); frame code snapshots it into a local before use.
    @Volatile
    private var gl: Gl? = null

    override fun setSink(sink: VideoSink?) {
        this.sink = sink
        if (sink == null) {
            scheduleRelease()
        }
    }

    override fun onCapturerStarted(success: Boolean) = Unit
    override fun onCapturerStopped() = Unit

    override fun onFrameCaptured(frame: VideoFrame) {
        val out = sink ?: return

        // Sender-side de-mirror for the front camera.
        //
        // WHY: the front camera sensor produces a horizontally-mirrored frame,
        // and that mirroring survives through encoding unchanged (rotation does
        // not change handedness). So the remote peer decodes a mirrored frame.
        // To make the remote see the correct orientation we must un-mirror the
        // frame BEFORE it reaches the encoder.
        //
        // WHICH AXIS: applyTransformMatrix operates in normalized [0,1] texture
        // space, and the flip is applied BEFORE the capturer's rotation. When
        // rotation is 90° or 270°, the texture-space axes are swapped relative
        // to display space, so flipping the texture-space V axis (t) produces a
        // HORIZONTAL flip in the final displayed frame. For 0°/180° the axes
        // are not swapped, so we flip the U axis (s). (Empirically verified:
        // flipping only the S axis on a 270°-rotated front-cam frame produced a
        // vertical flip on the receiver.)
        //
        // OWNERSHIP: applyTransformMatrix retains the source buffer and returns
        // a fresh self-owned buffer. We wrap it in a VideoFrame and release it
        // after delivery (the sink retains synchronously, matching the beauty
        // pass contract below). The incoming `frame` is loaned by VideoSource
        // and is NOT released here.
        val flipped = if (!flipHorizontally || frame.buffer !is VideoFrame.TextureBuffer) {
            null
        } else {
            // Pick the flip variant by rotation. Front cams report 270° and
            // back cams 90° (both fall into the rotated branch); a screen
            // share at 0°/180° would take the s-axis branch — but the processor
            // only runs on the camera path, so this is mostly belt-and-suspenders.
            val matrix = when (((frame.rotation % 360) + 360) % 360) {
                90, 270 -> flipMatrixRotated
                else -> flipMatrix
            }
            val tb = frame.buffer as VideoFrame.TextureBuffer
            val newBuf = tb.applyTransformMatrix(matrix, tb.width, tb.height)
            VideoFrame(newBuf, frame.rotation, frame.timestampNs)
        }
        val workingFrame = flipped ?: frame
        val buffer = workingFrame.buffer

        if (!enabled ||
            intensity <= 0.01f ||
            buffer !is VideoFrame.TextureBuffer ||
            buffer.type != VideoFrame.TextureBuffer.Type.OES
        ) {
            out.onFrame(workingFrame)
            flipped?.release()
            return
        }

        val g = currentGlOrInit() ?: run {
            out.onFrame(workingFrame)
            flipped?.release()
            return
        }

        // Save whatever the camera thread had current so we can restore it.
        val priorDisplay = EGL14.eglGetCurrentDisplay()
        val priorContext = EGL14.eglGetCurrentContext()
        val priorDrawSurface = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val priorReadSurface = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)

        if (!EGL14.eglMakeCurrent(g.eglDisplay, g.eglSurface, g.eglSurface, g.eglContext)) {
            // Couldn't activate our context -- pass the frame through.
            out.onFrame(workingFrame)
            flipped?.release()
            return
        }

        var outputTexture = 0
        var delivered = false
        try {
            val width = buffer.width
            val height = buffer.height
            val (texId, isFresh) = getOrCreateTexture(g, width, height)
            outputTexture = texId

            renderBeautyPass(g, buffer, outputTexture, width, height, checkFbo = isFresh)

            // Force the GPU to finish writing before the encoder/renderer can sample it.
            GLES20.glFinish()

            val capturedTexture = outputTexture
            val outBuffer = TextureBufferImpl(
                width,
                height,
                VideoFrame.TextureBuffer.Type.RGB,
                capturedTexture,
                Matrix(), // identity -- transform was baked in during the shader pass
                g.handler,
                g.yuvConverter!!,
                Runnable { recycleTexture(g, capturedTexture, width, height) }
            )
            // Ownership transferred to outBuffer's release callback.
            outputTexture = 0

            val processed = VideoFrame(outBuffer, workingFrame.rotation, workingFrame.timestampNs)
            try {
                out.onFrame(processed)
                delivered = true
            } finally {
                processed.release()
            }
        } catch (t: Throwable) {
            // Don't drop the frame on a transient GL error.
            if (!delivered) out.onFrame(workingFrame)
        } finally {
            if (outputTexture != 0) {
                val tex = intArrayOf(outputTexture)
                GLES20.glDeleteTextures(1, tex, 0)
            }
            // Restore the camera thread's prior EGL state.
            if (priorDisplay != EGL14.EGL_NO_DISPLAY && priorContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglMakeCurrent(priorDisplay, priorDrawSurface, priorReadSurface, priorContext)
            } else {
                EGL14.eglMakeCurrent(
                    g.eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
            }
            // We held an extra ref on the (flipped) buffer for the duration of
            // this pass; balance the applyTransformMatrix retain now.
            flipped?.release()
        }
    }

    /**
     * Return the GL generation for the calling render thread, creating it
     * lazily. A generation left over from a PREVIOUS thread (possible only if
     * the client re-attached without a setSink(null) in between) is retired to
     * its own thread and replaced. Returns null when initialization fails —
     * the caller passes the frame through untouched.
     */
    private fun currentGlOrInit(): Gl? {
        val current = gl
        if (current != null && current.handler.looper == Looper.myLooper()) return current
        if (current != null) {
            gl = null
            current.handler.post { releaseGl(current) }
        }
        return try {
            initGl().also { gl = it }
        } catch (t: Throwable) {
            null
        }
    }

    // ---- Initialization & teardown -----------------------------------------

    private fun initGl(): Gl {
        val looper = Looper.myLooper() ?: error("No Looper on capture thread")
        val g = Gl(Handler(looper))

        // Save the camera thread's current EGL binding up front. The old code
        // unbound the thread's context (EGL_NO_CONTEXT) when init finished,
        // which corrupts the SurfaceTextureHelper thread's state — its
        // SurfaceTexture.updateTexImage needs its own context current. We must
        // RESTORE, never unbind (see AGENTS.md).
        val priorDisplay = EGL14.eglGetCurrentDisplay()
        val priorContext = EGL14.eglGetCurrentContext()
        val priorDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val priorRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)

        // Use the camera thread's currently-bound context as the share group
        // so we can sample the OES texture it produced.
        val sharedContext = priorContext
        var displayInitialized = false
        try {
            val eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) error("eglGetDisplay failed")
            g.eglDisplay = eglDisplay
            val versions = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, versions, 0, versions, 1)) {
                error("eglInitialize failed")
            }
            displayInitialized = true

            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) ||
                numConfigs[0] == 0
            ) {
                error("eglChooseConfig failed")
            }
            val config = configs[0] ?: error("No EGL config")

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            g.eglContext = EGL14.eglCreateContext(eglDisplay, config, sharedContext, ctxAttribs, 0)
            if (g.eglContext == EGL14.EGL_NO_CONTEXT) error("eglCreateContext failed")

            // All rendering targets g.fbo, so a 1x1 dummy pbuffer suffices (~3.7 MB saved).
            val surfaceAttribs = intArrayOf(
                EGL14.EGL_WIDTH, 1,
                EGL14.EGL_HEIGHT, 1,
                EGL14.EGL_NONE
            )
            g.eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, config, surfaceAttribs, 0)
            if (g.eglSurface == EGL14.EGL_NO_SURFACE) error("eglCreatePbufferSurface failed")

            if (!EGL14.eglMakeCurrent(eglDisplay, g.eglSurface, g.eglSurface, g.eglContext)) {
                error("eglMakeCurrent failed during init")
            }

            try {
                g.program = buildProgram()
                g.aPositionLoc = GLES20.glGetAttribLocation(g.program, "aPosition")
                g.aTexCoordLoc = GLES20.glGetAttribLocation(g.program, "aTexCoord")
                g.uTexMatrixLoc = GLES20.glGetUniformLocation(g.program, "uTexMatrix")
                g.uTextureLoc = GLES20.glGetUniformLocation(g.program, "uTexture")
                g.uTexelSizeLoc = GLES20.glGetUniformLocation(g.program, "uTexelSize")
                g.uIntensityLoc = GLES20.glGetUniformLocation(g.program, "uIntensity")
                g.uBrightnessLoc = GLES20.glGetUniformLocation(g.program, "uBrightness")
                g.uContrastLoc = GLES20.glGetUniformLocation(g.program, "uContrast")
                g.uSaturationLoc = GLES20.glGetUniformLocation(g.program, "uSaturation")

                g.vertexBuffer = floatBufferOf(
                    -1f, -1f,
                    1f, -1f,
                    -1f, 1f,
                    1f, 1f
                )
                g.texCoordBuffer = floatBufferOf(
                    0f, 0f,
                    1f, 0f,
                    0f, 1f,
                    1f, 1f
                )

                val fbos = IntArray(1)
                GLES20.glGenFramebuffers(1, fbos, 0)
                g.fbo = fbos[0]

                g.yuvConverter = YuvConverter()
            } finally {
                // Restore the camera thread's prior binding; per-frame code
                // re-binds our context around each pass.
                if (priorDisplay != EGL14.EGL_NO_DISPLAY && priorContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglMakeCurrent(priorDisplay, priorDraw, priorRead, priorContext)
                } else {
                    EGL14.eglMakeCurrent(
                        eglDisplay,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT
                    )
                }
            }
        } catch (t: Throwable) {
            if (g.eglContext != EGL14.EGL_NO_CONTEXT && g.eglSurface != EGL14.EGL_NO_SURFACE) {
                if (EGL14.eglMakeCurrent(g.eglDisplay, g.eglSurface, g.eglSurface, g.eglContext)) {
                    if (g.program != 0) { GLES20.glDeleteProgram(g.program); g.program = 0 }
                    if (g.fbo != 0) { GLES20.glDeleteFramebuffers(1, intArrayOf(g.fbo), 0); g.fbo = 0 }
                    if (priorDisplay != EGL14.EGL_NO_DISPLAY && priorContext != EGL14.EGL_NO_CONTEXT) {
                        EGL14.eglMakeCurrent(priorDisplay, priorDraw, priorRead, priorContext)
                    } else {
                        EGL14.eglMakeCurrent(g.eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    }
                }
            }
            if (g.eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(g.eglDisplay, g.eglSurface)
                g.eglSurface = EGL14.EGL_NO_SURFACE
            }
            if (g.eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(g.eglDisplay, g.eglContext)
                g.eglContext = EGL14.EGL_NO_CONTEXT
            }
            if (displayInitialized && g.eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglTerminate(g.eglDisplay)
                g.eglDisplay = EGL14.EGL_NO_DISPLAY
            }
            throw t
        }

        return g
    }

    // Detach the current GL generation and destroy it on its own render
    // thread. The field is cleared immediately so a later re-attach (the
    // client reuses this processor across camera pipeline rebuilds) creates a
    // fresh generation on the NEW SurfaceTextureHelper thread. The post
    // serializes behind any in-flight frame on the old thread's looper.
    private fun scheduleRelease() {
        val g = gl ?: return
        gl = null
        g.handler.post { releaseGl(g) }
    }

    private fun releaseGl(g: Gl) {
        if (g.released) return
        g.released = true
        if (g.eglDisplay == EGL14.EGL_NO_DISPLAY || g.eglContext == EGL14.EGL_NO_CONTEXT) return
        // Save + restore the thread's binding — this runs on the (old)
        // SurfaceTextureHelper thread, which still needs its own context
        // afterwards for its own teardown.
        val priorDisplay = EGL14.eglGetCurrentDisplay()
        val priorContext = EGL14.eglGetCurrentContext()
        val priorDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val priorRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        EGL14.eglMakeCurrent(g.eglDisplay, g.eglSurface, g.eglSurface, g.eglContext)
        try {
            if (g.program != 0) {
                GLES20.glDeleteProgram(g.program)
                g.program = 0
            }
            if (g.fbo != 0) {
                GLES20.glDeleteFramebuffers(1, intArrayOf(g.fbo), 0)
                g.fbo = 0
            }
            synchronized(g.texturePool) {
                for (pt in g.texturePool) {
                    GLES20.glDeleteTextures(1, intArrayOf(pt.textureId), 0)
                }
                g.texturePool.clear()
            }
        } finally {
            if (priorDisplay != EGL14.EGL_NO_DISPLAY && priorContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglMakeCurrent(priorDisplay, priorDraw, priorRead, priorContext)
            } else {
                EGL14.eglMakeCurrent(
                    g.eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
            }
        }
        // YuvConverter allocates its FBO/shader in SurfaceTextureHelper's context
        // (priorContext), so release it after restoring priorContext.
        g.yuvConverter?.release()
        g.yuvConverter = null
        if (g.eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglDestroySurface(g.eglDisplay, g.eglSurface)
            g.eglSurface = EGL14.EGL_NO_SURFACE
        }
        EGL14.eglDestroyContext(g.eglDisplay, g.eglContext)
        g.eglContext = EGL14.EGL_NO_CONTEXT
        EGL14.eglTerminate(g.eglDisplay)
        g.eglDisplay = EGL14.EGL_NO_DISPLAY
    }

    private fun getOrCreateTexture(g: Gl, width: Int, height: Int): Pair<Int, Boolean> {
        synchronized(g.texturePool) {
            val iterator = g.texturePool.iterator()
            while (iterator.hasNext()) {
                val pt = iterator.next()
                if (pt.width == width && pt.height == height) {
                    iterator.remove()
                    return pt.textureId to false
                }
            }
            // Resolution changed: evict stale-dimension textures so the pool can refill.
            if (g.texturePool.isNotEmpty()) {
                for (pt in g.texturePool) {
                    GLES20.glDeleteTextures(1, intArrayOf(pt.textureId), 0)
                }
                g.texturePool.clear()
            }
        }
        return createRgbaTexture(width, height) to true
    }

    private fun recycleTexture(g: Gl, textureId: Int, width: Int, height: Int) {
        g.handler.post {
            // Once the generation is released its context is gone and the
            // texture died with it — nothing to recycle or delete.
            if (g.released) return@post
            synchronized(g.texturePool) {
                if (g.texturePool.size < 5) {
                    g.texturePool.add(PooledTexture(textureId, width, height))
                } else {
                    deleteTextureDirect(g, textureId)
                }
            }
        }
    }

    private fun deleteTextureDirect(g: Gl, textureId: Int) {
        val priorContext = EGL14.eglGetCurrentContext()
        val needSwitch = priorContext != g.eglContext
        val priorDisplay = EGL14.eglGetCurrentDisplay()
        val priorDraw = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
        val priorRead = EGL14.eglGetCurrentSurface(EGL14.EGL_READ)
        if (needSwitch) {
            EGL14.eglMakeCurrent(g.eglDisplay, g.eglSurface, g.eglSurface, g.eglContext)
        }
        try {
            GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
        } finally {
            if (needSwitch) {
                if (priorDisplay != EGL14.EGL_NO_DISPLAY && priorContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglMakeCurrent(priorDisplay, priorDraw, priorRead, priorContext)
                } else {
                    EGL14.eglMakeCurrent(
                        g.eglDisplay,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_CONTEXT
                    )
                }
            }
        }
    }

    // ---- Per-frame rendering ------------------------------------------------

    private fun renderBeautyPass(
        g: Gl,
        buffer: VideoFrame.TextureBuffer,
        outputTextureId: Int,
        width: Int,
        height: Int,
        checkFbo: Boolean
    ) {
        // Bind the FBO with the output texture as color attachment.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, g.fbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER,
            GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D,
            outputTextureId,
            0
        )
        if (checkFbo) {
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                error("FBO incomplete: 0x${Integer.toHexString(status)}")
            }
        }
        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(g.program)

        // Bind the camera's OES texture.
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, buffer.textureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glUniform1i(g.uTextureLoc, 0)

        // Convert the buffer's 3x3 transform matrix into a 4x4 used by GLSL.
        toGl4x4(g, buffer.transformMatrix, g.texMatrix4)
        GLES20.glUniformMatrix4fv(g.uTexMatrixLoc, 1, false, g.texMatrix4, 0)

        // Beauty parameters. The shader reads luma from the OES sample directly,
        // so coefficients are in [0,1] color space.
        val smooth = (0.85f * intensity).coerceIn(0f, 1f)
        val brightness = 0.11f * intensity
        val contrast = 1f + 0.12f * intensity
        val saturation = 1f + 0.12f * intensity
        GLES20.glUniform2f(g.uTexelSizeLoc, 1f / width.toFloat(), 1f / height.toFloat())
        GLES20.glUniform1f(g.uIntensityLoc, smooth)
        GLES20.glUniform1f(g.uBrightnessLoc, brightness)
        GLES20.glUniform1f(g.uContrastLoc, contrast)
        GLES20.glUniform1f(g.uSaturationLoc, saturation)

        // Vertex attributes.
        val vbuf = g.vertexBuffer!!.position(0)
        GLES20.glEnableVertexAttribArray(g.aPositionLoc)
        GLES20.glVertexAttribPointer(g.aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, vbuf)

        val tbuf = g.texCoordBuffer!!.position(0)
        GLES20.glEnableVertexAttribArray(g.aTexCoordLoc)
        GLES20.glVertexAttribPointer(g.aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, tbuf)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(g.aPositionLoc)
        GLES20.glDisableVertexAttribArray(g.aTexCoordLoc)

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun createRgbaTexture(width: Int, height: Int): Int {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        val id = tex[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
            width, height, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        return id
    }

    // ---- Shader plumbing ----------------------------------------------------

    private fun buildProgram(): Int {
        val vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = try {
            compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        } catch (t: Throwable) {
            GLES20.glDeleteShader(vs)
            throw t
        }
        val prog = GLES20.glCreateProgram()
        if (prog == 0) {
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            error("glCreateProgram failed")
        }
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, linked, 0)
        if (linked[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            error("Program link failed: $log")
        }
        return prog
    }

    private fun compile(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) error("glCreateShader($type) failed")
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            error("Shader compile failed: $log")
        }
        return shader
    }

    /**
     * Convert the [android.graphics.Matrix] used by [VideoFrame.TextureBuffer]
     * (a 3x3 affine matrix on (s,t) coords) to the column-major 4x4 used by GLSL.
     */
    private fun toGl4x4(g: Gl, src: Matrix, dst: FloatArray) {
        val m3 = g.androidMatrix3
        src.getValues(m3)
        // m3 layout: [scaleX, skewX, transX, skewY, scaleY, transY, persp0, persp1, persp2]
        // GL column-major 4x4 acting on vec4(s, t, 0, 1):
        for (i in 0 until 16) dst[i] = 0f
        dst[0] = m3[0]   // m00
        dst[1] = m3[3]   // m10
        dst[4] = m3[1]   // m01
        dst[5] = m3[4]   // m11
        dst[10] = 1f
        dst[12] = m3[2]  // m02 (translate s)
        dst[13] = m3[5]  // m12 (translate t)
        dst[15] = 1f
    }

    private fun floatBufferOf(vararg values: Float): FloatBuffer {
        val bb = ByteBuffer.allocateDirect(values.size * 4).order(ByteOrder.nativeOrder())
        val fb = bb.asFloatBuffer()
        fb.put(values)
        fb.position(0)
        return fb
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        // Single-pass beauty shader.
        //  - Sample OES camera texture.
        //  - Compute luma (BT.601).
        //  - Compute box-blurred luma using 9 neighbouring taps.
        //  - Blend (smooth) blurred luma with original by uIntensity.
        //  - Apply brightness lift + contrast around mid-grey to luma.
        //  - Recompose RGB by adding scaled chroma (saturation) on top of new luma.
        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES uTexture;
            uniform vec2 uTexelSize;
            uniform float uIntensity;
            uniform float uBrightness;
            uniform float uContrast;
            uniform float uSaturation;

            const vec3 LUMA = vec3(0.299, 0.587, 0.114);

            float lumaAt(vec2 uv) {
                return dot(texture2D(uTexture, uv).rgb, LUMA);
            }

            void main() {
                vec3 color = texture2D(uTexture, vTexCoord).rgb;
                float origLuma = dot(color, LUMA);

                // 9-tap box blur on luma (3x3 neighborhood).
                float dx = uTexelSize.x;
                float dy = uTexelSize.y;
                float sum = 0.0;
                sum += lumaAt(vTexCoord + vec2(-dx, -dy));
                sum += lumaAt(vTexCoord + vec2( 0.0, -dy));
                sum += lumaAt(vTexCoord + vec2( dx, -dy));
                sum += lumaAt(vTexCoord + vec2(-dx,  0.0));
                sum += origLuma;
                sum += lumaAt(vTexCoord + vec2( dx,  0.0));
                sum += lumaAt(vTexCoord + vec2(-dx,  dy));
                sum += lumaAt(vTexCoord + vec2( 0.0,  dy));
                sum += lumaAt(vTexCoord + vec2( dx,  dy));
                float blurLuma = sum / 9.0;

                // Skin smoothing: blend toward blurred luma.
                float smoothLuma = mix(origLuma, blurLuma, uIntensity);

                // Brightness + contrast around mid-grey on the new luma.
                float newLuma = (smoothLuma - 0.5) * uContrast + 0.5 + uBrightness;

                // Chroma = original color minus original luma; rescale for saturation
                // and add the new luma back as the achromatic component.
                vec3 chroma = color - vec3(origLuma);
                vec3 outColor = vec3(newLuma) + chroma * uSaturation;
                gl_FragColor = vec4(clamp(outColor, 0.0, 1.0), 1.0);
            }
        """
    }
}
