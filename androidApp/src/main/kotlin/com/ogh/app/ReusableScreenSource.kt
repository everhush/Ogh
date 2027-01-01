package com.ogh.app

import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.Surface
import com.pedro.encoder.input.gl.SurfaceManager
import com.pedro.encoder.input.sources.OrientationConfig
import com.pedro.encoder.input.sources.OrientationForced
import com.pedro.encoder.input.sources.video.VideoSource
import com.pedro.encoder.utils.gl.AspectRatioMode
import com.pedro.encoder.utils.gl.SizeCalculator
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * A session-scoped screen source that keeps one VirtualDisplay for the lifetime
 * of a MediaProjection grant. Android 14 permits only one VirtualDisplay per
 * grant, so camera transitions detach its output surface instead of destroying
 * and recreating it.
 *
 * Captures at the display's natural dimensions and renders via EGL to the stream
 * input [SurfaceTexture] (preserving aspect ratio) as well as an optional
 * secondary recording [Surface] (e.g., adaptive portrait recording started while
 * a landscape RTMP stream is already running).
 */
internal class ReusableScreenSource(
    context: Context,
    private val mediaProjection: MediaProjection,
    private val onProjectionStopped: () -> Unit,
) : VideoSource() {
    private val appContext = context.applicationContext
    private val densityDpi = appContext.resources.displayMetrics.densityDpi
    private val displayManager = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    private val handlerThread = HandlerThread("OghScreenSource").apply { start() }
    private val handler = Handler(handlerThread.looper)

    @Volatile
    private var closed = false

    @Volatile
    private var running = false

    // GL-thread-only state (accessed strictly on handlerThread).
    private var eglRoot: SurfaceManager? = null
    private var primaryEglSurface: SurfaceManager? = null
    private var primarySurface: Surface? = null
    private var primaryWidth = 0
    private var primaryHeight = 0

    private var secondaryEglSurface: SurfaceManager? = null
    private var secondarySurface: Surface? = null
    private var secondaryWidth = 0
    private var secondaryHeight = 0

    private var captureSurfaceTexture: SurfaceTexture? = null
    private var captureSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var captureWidth = 0
    private var captureHeight = 0

    private var oesTexId = 0
    private var glProgram = 0
    private var aPositionHandle = -1
    private var aTextureHandle = -1
    private var uMvpMatrixHandle = -1
    private var uStMatrixHandle = -1
    private var uSamplerHandle = -1
    private var hasCapturedFrame = false

    private val mvpMatrix = FloatArray(16)
    private val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val vertexBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(SQUARE_VERTICES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(SQUARE_VERTICES)
            position(0)
        }

    private var displayListenerRegistered = false
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (closed || displayId != Display.DEFAULT_DISPLAY) return
            val (nextW, nextH) = resolveCaptureDimensions(primaryWidth, primaryHeight)
            if (nextW != captureWidth || nextH != captureHeight) {
                captureWidth = nextW
                captureHeight = nextH
                captureSurfaceTexture?.setDefaultBufferSize(nextW, nextH)
                virtualDisplay?.resize(nextW, nextH, densityDpi)
                renderFrame(fromCameraFrame = false)
            }
        }
    }

    private val forceSecondaryRenderRunnable = object : Runnable {
        override fun run() {
            if (closed || secondaryEglSurface == null) return
            if (hasCapturedFrame) {
                renderSecondaryOnly(System.nanoTime())
            }
            handler.postDelayed(this, FORCE_RENDER_INTERVAL_MS)
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            closeInternal(unregisterCallback = false)
            onProjectionStopped()
        }
    }

    init {
        mediaProjection.registerCallback(projectionCallback, handler)
    }

    fun belongsTo(projection: MediaProjection): Boolean =
        !closed && mediaProjection === projection

    override fun create(width: Int, height: Int, fps: Int, rotation: Int): Boolean {
        require(width % 2 == 0 && height % 2 == 0) {
            "Screen width and height must be divisible by 2"
        }
        return !closed
    }

    override fun start(surfaceTexture: SurfaceTexture) {
        check(!closed) { "Screen capture is no longer available" }
        this.surfaceTexture = surfaceTexture
        val rotated = rotation == 90 || rotation == 270
        val outputWidth = if (rotated) height else width
        val outputHeight = if (rotated) width else height
        surfaceTexture.setDefaultBufferSize(outputWidth, outputHeight)

        runOnGlSync {
            check(!closed) { "Screen capture is no longer available" }
            startPrimaryOnGl(surfaceTexture, outputWidth, outputHeight)
        }
    }

    /** Detaches primary stream output while preserving the grant's sole VirtualDisplay. */
    override fun stop() {
        if (closed) return
        runCatching {
            runOnGlSync {
                stopPrimaryOnGl()
            }
        }.onFailure { error ->
            Log.e(TAG, "Failed to stop primary screen output synchronously; scheduling cleanup", error)
            handler.post {
                runCatching {
                    if (!closed) stopPrimaryOnGl()
                }
            }
        }
    }

    /** RootEncoder calls release during source changes; session cleanup owns final release. */
    override fun release() = Unit

    override fun isRunning(): Boolean = running

    override fun getOrientationConfig(): OrientationConfig {
        val rotated = rotation == 90 || rotation == 270
        val portrait = height > width
        return OrientationConfig(0, rotated != portrait, OrientationForced.NONE)
    }

    fun attachSecondarySurface(surface: Surface, width: Int, height: Int) {
        if (closed || !surface.isValid) return
        runOnGlSync {
            if (closed || !surface.isValid) return@runOnGlSync
            ensureGlAndVirtualDisplay(
                fallbackW = width.coerceAtLeast(2),
                fallbackH = height.coerceAtLeast(2),
            )
            secondaryEglSurface?.release()
            secondaryEglSurface = null
            secondarySurface = surface
            secondaryWidth = width.coerceAtLeast(2)
            secondaryHeight = height.coerceAtLeast(2)
            val root = eglRoot ?: return@runOnGlSync
            secondaryEglSurface = SurfaceManager().apply {
                eglSetup(surface, root)
            }
            if (hasCapturedFrame) {
                renderSecondaryOnly(System.nanoTime())
            }
            handler.removeCallbacks(forceSecondaryRenderRunnable)
            handler.postDelayed(forceSecondaryRenderRunnable, FORCE_RENDER_INTERVAL_MS)
        }
    }

    fun detachSecondarySurface(
        surface: Surface? = null,
        onDetached: (() -> Unit)? = null,
    ): Boolean {
        return try {
            runOnGlSync(allowWhenClosed = true) {
                if (surface == null || secondarySurface === surface) {
                    detachSecondaryOnGl()
                }
            }
            onDetached?.invoke()
            true
        } catch (error: Throwable) {
            if (onDetached == null) throw error
            Log.e(TAG, "Failed to detach secondary surface synchronously; deferring cleanup", error)
            val posted = handler.post {
                runCatching {
                    if (surface == null || secondarySurface === surface) {
                        detachSecondaryOnGl()
                    }
                }.onFailure { cleanupError ->
                    Log.e(TAG, "Deferred secondary surface detach failed", cleanupError)
                }
                onDetached.invoke()
            }
            if (!posted) {
                onDetached.invoke()
            }
            false
        }
    }

    fun close() = closeInternal(unregisterCallback = true)

    private fun closeInternal(unregisterCallback: Boolean) {
        if (closed) return
        closed = true
        running = false
        if (unregisterCallback) {
            runCatching { mediaProjection.unregisterCallback(projectionCallback) }
        }
        runCatching {
            runOnGlSync(allowWhenClosed = true) {
                releaseAllOnGl()
            }
        }.onFailure { error ->
            Log.e(TAG, "Failed to release screen source synchronously on close", error)
            handler.post {
                runCatching { releaseAllOnGl() }
            }
        }
        handlerThread.quitSafely()
    }

    private fun startPrimaryOnGl(
        surfaceTexture: SurfaceTexture,
        outputWidth: Int,
        outputHeight: Int,
    ) {
        primaryWidth = outputWidth.coerceAtLeast(2)
        primaryHeight = outputHeight.coerceAtLeast(2)
        ensureGlAndVirtualDisplay(primaryWidth, primaryHeight)

        primaryEglSurface?.release()
        primaryEglSurface = null
        primarySurface?.release()
        val surface = Surface(surfaceTexture)
        primarySurface = surface
        val root = requireNotNull(eglRoot) { "EGL root context missing" }
        primaryEglSurface = SurfaceManager().apply {
            eglSetup(surface, root)
        }
        virtualDisplay?.surface = captureSurface
        running = true
        if (hasCapturedFrame) {
            renderFrame(fromCameraFrame = false)
        }
    }

    private fun stopPrimaryOnGl() {
        running = false
        if (secondaryEglSurface == null) {
            virtualDisplay?.surface = null
        }
        primaryEglSurface?.release()
        primaryEglSurface = null
        primarySurface?.release()
        primarySurface = null
    }

    private fun detachSecondaryOnGl() {
        handler.removeCallbacks(forceSecondaryRenderRunnable)
        secondaryEglSurface?.release()
        secondaryEglSurface = null
        secondarySurface = null
        secondaryWidth = 0
        secondaryHeight = 0
        if (!running) {
            virtualDisplay?.surface = null
        }
    }

    private fun ensureGlAndVirtualDisplay(fallbackW: Int, fallbackH: Int) {
        val (desiredW, desiredH) = resolveCaptureDimensions(fallbackW, fallbackH)
        if (eglRoot == null) {
            val root = SurfaceManager().apply { eglSetup() }
            check(root.makeCurrent()) { "Failed to make screen capture EGL context current" }
            eglRoot = root
            initOesShader()
            val texture = SurfaceTexture(oesTexId).apply {
                setDefaultBufferSize(desiredW, desiredH)
                setOnFrameAvailableListener({ renderFrame(fromCameraFrame = true) }, handler)
            }
            captureSurfaceTexture = texture
            captureSurface = Surface(texture)
            captureWidth = desiredW
            captureHeight = desiredH
        } else if (captureWidth != desiredW || captureHeight != desiredH) {
            captureWidth = desiredW
            captureHeight = desiredH
            captureSurfaceTexture?.setDefaultBufferSize(desiredW, desiredH)
            virtualDisplay?.resize(desiredW, desiredH, densityDpi)
        }

        if (!displayListenerRegistered) {
            displayManager?.registerDisplayListener(displayListener, handler)
            displayListenerRegistered = true
        }

        val capSurface = requireNotNull(captureSurface) { "Screen capture surface missing" }
        val existingDisplay = virtualDisplay
        if (existingDisplay == null) {
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "OghScreenSource",
                captureWidth,
                captureHeight,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                capSurface,
                null,
                handler,
            ) ?: error("Failed to create screen capture display")
        } else if (existingDisplay.surface !== capSurface) {
            existingDisplay.surface = capSurface
        }
    }

    private fun renderFrame(fromCameraFrame: Boolean) {
        if (closed) return
        val texture = captureSurfaceTexture ?: return
        val root = eglRoot ?: return
        if (!root.makeCurrent()) return
        if (fromCameraFrame) {
            runCatching {
                texture.updateTexImage()
                texture.getTransformMatrix(stMatrix)
                hasCapturedFrame = true
            }.onFailure { return }
        }
        if (!hasCapturedFrame) return

        val tsNs = if (fromCameraFrame) {
            texture.timestamp.takeIf { it > 0L } ?: System.nanoTime()
        } else {
            System.nanoTime()
        }

        primaryEglSurface?.let { target ->
            drawToSurface(target, primaryWidth, primaryHeight, tsNs)
        }
        if (secondaryEglSurface != null) {
            renderSecondaryOnly(tsNs)
            if (fromCameraFrame) {
                handler.removeCallbacks(forceSecondaryRenderRunnable)
                handler.postDelayed(forceSecondaryRenderRunnable, FORCE_RENDER_INTERVAL_MS)
            }
        }
    }

    private fun renderSecondaryOnly(timestampNs: Long) {
        val target = secondaryEglSurface ?: return
        drawToSurface(target, secondaryWidth, secondaryHeight, timestampNs)
    }

    private fun drawToSurface(
        target: SurfaceManager,
        targetWidth: Int,
        targetHeight: Int,
        timestampNs: Long,
    ) {
        if (!target.isReady || !target.makeCurrent()) return

        GLES20.glViewport(0, 0, targetWidth, targetHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        val vp = SizeCalculator.calculateViewPort(
            AspectRatioMode.Adjust,
            targetWidth,
            targetHeight,
            captureWidth.coerceAtLeast(2),
            captureHeight.coerceAtLeast(2),
        )
        GLES20.glViewport(vp.x, vp.y, vp.width, vp.height)
        GLES20.glUseProgram(glProgram)

        vertexBuffer.position(0)
        GLES20.glVertexAttribPointer(aPositionHandle, 3, GLES20.GL_FLOAT, false, 20, vertexBuffer)
        GLES20.glEnableVertexAttribArray(aPositionHandle)

        vertexBuffer.position(3)
        GLES20.glVertexAttribPointer(aTextureHandle, 2, GLES20.GL_FLOAT, false, 20, vertexBuffer)
        GLES20.glEnableVertexAttribArray(aTextureHandle)

        Matrix.setIdentityM(mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uMvpMatrixHandle, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(uStMatrixHandle, 1, false, stMatrix, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glUniform1i(uSamplerHandle, 0)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPositionHandle)
        GLES20.glDisableVertexAttribArray(aTextureHandle)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        target.setPresentationTime(timestampNs)
        target.swapBuffer()
    }

    private fun releaseAllOnGl() {
        handler.removeCallbacks(forceSecondaryRenderRunnable)
        if (displayListenerRegistered) {
            runCatching { displayManager?.unregisterDisplayListener(displayListener) }
            displayListenerRegistered = false
        }
        detachSecondaryOnGl()
        stopPrimaryOnGl()
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { captureSurface?.release() }
        captureSurface = null
        runCatching { captureSurfaceTexture?.release() }
        captureSurfaceTexture = null

        eglRoot?.let { root ->
            if (root.isReady && root.makeCurrent()) {
                if (oesTexId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
                    oesTexId = 0
                }
                if (glProgram != 0) {
                    GLES20.glDeleteProgram(glProgram)
                    glProgram = 0
                }
            }
            root.release()
        }
        eglRoot = null
        hasCapturedFrame = false
    }

    private fun resolveCaptureDimensions(fallbackW: Int, fallbackH: Int): Pair<Int, Int> {
        val dims = RecordingResolutionResolver.currentDisplayDimensions(appContext)
        val rawW = dims?.width ?: fallbackW
        val rawH = dims?.height ?: fallbackH
        val evenW = (rawW and 1.inv()).coerceAtLeast(2)
        val evenH = (rawH and 1.inv()).coerceAtLeast(2)
        return evenW to evenH
    }

    private fun initOesShader() {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        oesTexId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE,
        )
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        check(linkStatus[0] == GLES20.GL_TRUE) {
            val info = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            "Failed to link screen source GL program: $info"
        }
        glProgram = program
        aPositionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        aTextureHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
        uMvpMatrixHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix")
        uStMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")
        uSamplerHandle = GLES20.glGetUniformLocation(program, "uSampler")
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES20.GL_TRUE) {
            val info = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            "Failed to compile shader: $info"
        }
        return shader
    }

    private fun runOnGlSync(allowWhenClosed: Boolean = false, block: () -> Unit) {
        if (closed && !allowWhenClosed) return
        if (Looper.myLooper() == handler.looper) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val started = AtomicBoolean(false)
        val cancelled = AtomicBoolean(false)
        val posted = handler.post {
            if (cancelled.get() || !started.compareAndSet(false, true)) {
                latch.countDown()
                return@post
            }
            try {
                if (!closed || allowWhenClosed) {
                    block()
                }
            } catch (error: Throwable) {
                if (cancelled.get()) {
                    Log.e(TAG, "Screen source GL task failed after caller timed out", error)
                } else {
                    failure.set(error)
                }
            } finally {
                latch.countDown()
            }
        }
        if (!posted) {
            if (allowWhenClosed) {
                Log.w(TAG, "Screen source GL handler unavailable during close")
                return
            }
            throw IllegalStateException("Screen source GL thread is unavailable")
        }
        val completed = try {
            latch.await(GL_SYNC_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (interrupted: InterruptedException) {
            cancelled.set(true)
            started.compareAndSet(false, true)
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted waiting for screen source GL thread", interrupted)
        }
        if (!completed) {
            cancelled.set(true)
            started.compareAndSet(false, true)
            throw IllegalStateException("Timed out waiting for screen source GL thread")
        }
        failure.get()?.let { throw it }
    }

    private companion object {
        const val TAG = "ReusableScreenSource"
        const val FORCE_RENDER_INTERVAL_MS = 66L
        const val GL_SYNC_TIMEOUT_MS = 2_000L

        val SQUARE_VERTICES = floatArrayOf(
            -1f, -1f, 0f, 0f, 0f,
            1f, -1f, 0f, 1f, 0f,
            -1f, 1f, 0f, 0f, 1f,
            1f, 1f, 0f, 1f, 1f,
        )

        const val VERTEX_SHADER = """
            uniform mat4 uMVPMatrix;
            uniform mat4 uSTMatrix;
            attribute vec4 aPosition;
            attribute vec4 aTextureCoord;
            varying vec2 vTextureCoord;
            void main() {
                gl_Position = uMVPMatrix * aPosition;
                vTextureCoord = (uSTMatrix * aTextureCoord).xy;
            }
        """

        const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTextureCoord;
            uniform samplerExternalOES uSampler;
            void main() {
                gl_FragColor = texture2D(uSampler, vTextureCoord);
            }
        """
    }
}
