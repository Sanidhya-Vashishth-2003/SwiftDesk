package com.swiftdesk.app.host

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Process
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hardware GLES2 SurfaceTexture pass-through that absorbs 120Hz VirtualDisplay updates
 * with zero CPU copies and feeds MediaCodec cleanly at an adaptive cap <= 60 FPS.
 */
class GlSurfacePacer(
    initialOutputSurface: Surface,
    width: Int,
    height: Int,
    initialFps: Int = 60,
    private val onRuntimeError: ((Throwable) -> Unit)? = null
) {
    private val lock = Object()
    private val running = AtomicBoolean(false)
    private var initError: Throwable? = null
    private val initLatch = CountDownLatch(1)

    @Volatile
    var targetFps: Int = initialFps.coerceIn(10, 60)
        private set

    @Volatile
    private var currentOutSurface: Surface = initialOutputSurface

    @Volatile
    private var viewW: Int = width

    @Volatile
    private var viewH: Int = height

    @Volatile
    private var pendingSwap: Triple<Surface, Int, Int>? = null
    private var swapLatch: CountDownLatch? = null

    private var frameAvailable = false
    private var hasReceivedFrame = false

    private var surfaceTexture: SurfaceTexture? = null
    @Volatile
    var inputSurface: Surface? = null
        private set

    private var renderThread: Thread? = null

    fun start(): Surface {
        if (running.getAndSet(true)) {
            return inputSurface ?: throw IllegalStateException("GlSurfacePacer has no input surface")
        }
        renderThread = Thread({ renderLoop() }, "android-gl-pacer").apply {
            isDaemon = true
            start()
        }
        if (!initLatch.await(2500, TimeUnit.MILLISECONDS)) {
            stop()
            throw IllegalStateException("GlSurfacePacer EGL startup timed out")
        }
        initError?.let {
            stop()
            throw RuntimeException("GlSurfacePacer init failed", it)
        }
        return inputSurface ?: throw IllegalStateException("GlSurfacePacer inputSurface null")
    }

    fun setTargetFps(fps: Int) {
        val clamped = fps.coerceIn(10, 60)
        if (clamped != targetFps) {
            targetFps = clamped
            synchronized(lock) { lock.notifyAll() }
        }
    }

    fun swapOutputSurface(newSurface: Surface, width: Int, height: Int) {
        if (!running.get()) return
        val latch = CountDownLatch(1)
        synchronized(lock) {
            pendingSwap = Triple(newSurface, width, height)
            swapLatch = latch
            lock.notifyAll()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
    }

    fun requestImmediateDraw() {
        synchronized(lock) {
            if (hasReceivedFrame) {
                frameAvailable = true
                lock.notifyAll()
            }
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        synchronized(lock) { lock.notifyAll() }
        try {
            renderThread?.join(1200)
        } catch (_: Exception) {
        }
        renderThread = null
    }

    private fun renderLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var eglConfig: EGLConfig? = null
        var texId = 0
        var program = 0
        var initialized = false

        try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay === EGL14.EGL_NO_DISPLAY) throw IllegalStateException("No EGL display")
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)) {
                throw IllegalStateException("eglInitialize failed")
            }

            val cfgAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            if (!EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
                throw IllegalStateException("eglChooseConfig failed")
            }
            eglConfig = configs[0]!!

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext === EGL14.EGL_NO_CONTEXT) throw IllegalStateException("eglCreateContext failed")

            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, currentOutSurface, surfAttribs, 0)
            if (eglSurface === EGL14.EGL_NO_SURFACE) throw IllegalStateException("eglCreateWindowSurface failed")

            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw IllegalStateException("eglMakeCurrent failed")
            }

            program = buildProgram()
            val aPosLoc = GLES20.glGetAttribLocation(program, "aPos")
            val aTexLoc = GLES20.glGetAttribLocation(program, "aTex")
            val uStLoc = GLES20.glGetUniformLocation(program, "uSTMatrix")

            val texArr = IntArray(1)
            GLES20.glGenTextures(1, texArr, 0)
            texId = texArr[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val st = SurfaceTexture(texId)
            st.setDefaultBufferSize(viewW, viewH)
            st.setOnFrameAvailableListener {
                synchronized(lock) {
                    val wasAvail = frameAvailable
                    frameAvailable = true
                    hasReceivedFrame = true
                    if (!wasAvail) lock.notifyAll()
                }
            }
            surfaceTexture = st
            inputSurface = Surface(st)
            initialized = true
            initLatch.countDown()

            val posBuf = createFloatBuffer(QUAD_POS)
            val texBuf = createFloatBuffer(QUAD_TEX)
            val stMatrix = FloatArray(16)
            Matrix.setIdentityM(stMatrix, 0)

            var lastDrawNs = 0L
            var nextDrawNs = 0L
            var lastPtsNs = 0L

            while (running.get()) {
                val swapReq: Triple<Surface, Int, Int>?
                val doneLatch: CountDownLatch?
                var shouldDrawNew = false
                var shouldKeepAliveDraw = false

                synchronized(lock) {
                    swapReq = pendingSwap
                    doneLatch = swapLatch
                    pendingSwap = null
                    swapLatch = null

                    while (pendingSwap == null && running.get()) {
                        val intervalNs = 1_000_000_000L / targetFps.coerceIn(10, 60)
                        val nowNs = System.nanoTime()
                        if (frameAvailable) {
                            if (nextDrawNs == 0L || nowNs >= nextDrawNs) {
                                frameAvailable = false
                                shouldDrawNew = true
                                nextDrawNs = if (nextDrawNs == 0L || nowNs - nextDrawNs > intervalNs) {
                                    nowNs + intervalNs
                                } else {
                                    nextDrawNs + intervalNs
                                }
                                break
                            } else {
                                val remNs = nextDrawNs - nowNs
                                val waitMs = remNs / 1_000_000L
                                val waitSubNs = (remNs % 1_000_000L).toInt()
                                try { lock.wait(waitMs, waitSubNs) } catch (_: InterruptedException) {}
                            }
                        } else {
                            if (hasReceivedFrame && (nowNs - lastDrawNs) >= 450_000_000L) {
                                shouldKeepAliveDraw = true
                                nextDrawNs = nowNs + intervalNs
                                break
                            }
                            try { lock.wait(450L) } catch (_: InterruptedException) {}
                        }
                    }
                }

                if (swapReq != null) {
                    currentOutSurface = swapReq.first
                    viewW = swapReq.second
                    viewH = swapReq.third
                    runCatching {
                        EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                        if (eglSurface !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                        st.setDefaultBufferSize(viewW, viewH)
                        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, currentOutSurface, intArrayOf(EGL14.EGL_NONE), 0)
                        if (eglSurface !== EGL14.EGL_NO_SURFACE) {
                            EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                        }
                    }
                    doneLatch?.countDown()
                    continue
                }

                if (!running.get()) break
                if ((!shouldDrawNew && !shouldKeepAliveDraw) || eglSurface === EGL14.EGL_NO_SURFACE) continue

                if (shouldDrawNew) {
                    runCatching {
                        st.updateTexImage()
                        st.getTransformMatrix(stMatrix)
                    }
                }

                GLES20.glViewport(0, 0, viewW, viewH)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                GLES20.glUseProgram(program)

                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
                GLES20.glUniformMatrix4fv(uStLoc, 1, false, stMatrix, 0)

                posBuf.position(0)
                GLES20.glEnableVertexAttribArray(aPosLoc)
                GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, posBuf)

                texBuf.position(0)
                GLES20.glEnableVertexAttribArray(aTexLoc)
                GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 0, texBuf)

                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                val drawNowNs = System.nanoTime()
                lastDrawNs = drawNowNs
                lastPtsNs = maxOf(lastPtsNs + 1_000_000L, drawNowNs)
                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, lastPtsNs)
                EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            }
        } catch (t: Throwable) {
            if (!initialized) {
                initError = t
                initLatch.countDown()
            } else if (running.get()) {
                onRuntimeError?.invoke(t)
            }
        } finally {
            swapLatch?.countDown()
            runCatching { inputSurface?.release() }
            inputSurface = null
            runCatching { surfaceTexture?.release() }
            surfaceTexture = null
            if (program != 0) runCatching { GLES20.glDeleteProgram(program) }
            if (texId != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(texId), 0) }
            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                runCatching { EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
                if (eglSurface !== EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                if (eglContext !== EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                runCatching { EGL14.eglTerminate(eglDisplay) }
            }
        }
    }

    private fun buildProgram(): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    private fun createFloatBuffer(arr: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(arr.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(arr); position(0) }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        private val QUAD_POS = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )

        private val QUAD_TEX = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )

        private const val VERTEX_SHADER = """
            attribute vec4 aPos;
            attribute vec2 aTex;
            uniform mat4 uSTMatrix;
            varying vec2 vTex;
            void main() {
                gl_Position = aPos;
                vTex = (uSTMatrix * vec4(aTex, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES sTex;
            void main() {
                gl_FragColor = texture2D(sTex, vTex);
            }
        """
    }
}
