package com.swiftdesk.app.host

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground MediaProjection service:
 * - Primary: GLES2 SurfaceTexture pacer (absorbs 120Hz -> adaptive <=60 FPS) + Baseline H.264 MediaCodec
 * - Fallback / Compat: Non-blocking double-buffered ImageReader JPEG streamer
 */
class ScreenShareService : Service() {
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var displayCallback: VirtualDisplay.Callback? = null

    @Volatile
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var glPacer: GlSurfacePacer? = null

    private var imageReader: ImageReader? = null
    private var imageThread: HandlerThread? = null
    private var imageHandler: Handler? = null
    private var encodeThread: Thread? = null
    private val imgWorkerLock = Object()
    private var stagedBmp: Bitmap? = null
    private var encodeBmp: Bitmap? = null
    private var recycledBmp: Bitmap? = null
    private var hasStagedFrame = false
    private var tightPixelBuf: ByteArray? = null
    private var lastJpegBytes: ByteArray? = null
    private val jpegBaos = ByteArrayOutputStream(65536)

    private var cachedSps: ByteArray = ByteArray(0)
    private var cachedPps: ByteArray = ByteArray(0)
    private var cachedSpsPps: ByteArray = ByteArray(0)

    private var currentPreset: String = "ultra"
    private var presetMaxFps: Int = 60
    private var baseBitrate: Int = 5_000_000
    @Volatile
    private var adaptiveFps: Int = 60
    @Volatile
    private var pcCapFps: Int = 60
    @Volatile
    private var adaptiveJpegQuality: Int = 74
    @Volatile
    private var lastBitrateApplied: Int = 0
    private var lastAckAdaptMs: Long = 0L

    private val running = AtomicBoolean(false)
    private val imageMode = AtomicBoolean(false)
    private val codecConfigEmitted = AtomicBoolean(false)
    private val h264EmittedTotal = AtomicInteger(0)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastEmittedTsUs: Long = 0L
    private var lastImgCaptureNs: Long = 0L
    private var imgFpsCount: Int = 0
    private var lastImgStatsNs: Long = 0L
    private var pendingTrailingCapture = false
    private var activeGenToken: AtomicBoolean? = null

    @Volatile
    var outWidth = 720
        private set

    @Volatile
    var outHeight = 1600
        private set

    @Volatile
    var outFps = 60
        private set

    @Volatile
    var activeEncoderName: String = "android_mediacodec"
        private set

    @Volatile
    var latestCodecString: String = "avc1.42C029"
        private set

    @Volatile
    var latestKeyPacket: ByteArray? = null
        private set

    @Volatile
    var virtualDisplayPaused: Boolean = false
        private set

    fun isCapturing(): Boolean =
        running.get() && virtualDisplay != null && (encoder != null || imageReader != null)

    override fun onCreate() {
        super.onCreate()
        activeService = this
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("SwiftDesk Screen Sharing")
            .setContentText("Your screen is securely streamed to the connected desk.")
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(1042, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(1042, notif)
            }
        } catch (e: Exception) {
            completePendingStart(false, "startForeground failed: ${e.javaClass.simpleName}: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }

        val resCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }
        val preset = intent?.getStringExtra(EXTRA_PRESET) ?: "ultra"

        if (resCode != Int.MIN_VALUE && data != null) {
            val (ok, err) = startProjection(resCode, data, preset)
            completePendingStart(ok, err)
            if (!ok) stopSelf()
        } else {
            completePendingStart(false, "Missing MediaProjection intent data (resCode=$resCode)")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isCapturing()) return
        val dm = currentMetrics()
        val nowPortrait = dm.heightPixels >= dm.widthPixels
        val encPortrait = outHeight >= outWidth
        if (nowPortrait != encPortrait) {
            reconfigureInternal(currentPreset, force = true)
        }
    }

    private fun currentMetrics(): DisplayMetrics {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return dm
    }

    private fun alignDims(srcW: Int, srcH: Int, cap: Int): Pair<Int, Int> {
        val scale = minOf(1.0f, cap.toFloat() / maxOf(srcW, srcH))
        val w = maxOf(64, ((srcW * scale).toInt() / 16) * 16)
        val h = maxOf(64, ((srcH * scale).toInt() / 16) * 16)
        return w to h
    }

    private fun configurePresetTargets(preset: String) {
        presetMaxFps = when (preset) {
            "crisp" -> 30
            "balanced" -> 45
            "compat" -> 35
            else -> 60
        }
        baseBitrate = when (preset) {
            "crisp" -> 8_000_000
            "balanced" -> 6_000_000
            else -> 4_500_000
        }
        adaptiveFps = minOf(presetMaxFps, pcCapFps)
        adaptiveJpegQuality = when (preset) {
            "crisp" -> 80
            "balanced" -> 74
            else -> 70
        }
        lastBitrateApplied = baseBitrate
    }

    private fun openBestAvcEncoder(
        srcW: Int,
        srcH: Int,
        dpi: Int,
        preset: String
    ): Triple<MediaCodec, Surface, Pair<Int, Int>> {
        val maxDim = when (preset) {
            "crisp" -> 1920
            "balanced" -> 1536
            else -> 1280
        }
        val bitrate = baseBitrate
        val targetFps = minOf(60, presetMaxFps)

        val (wPrimary, hPrimary) = alignDims(srcW, srcH, maxDim)
        val (wMid, hMid) = alignDims(srcW, srcH, minOf(maxDim, 1088))
        val (wSafe, hSafe) = alignDims(srcW, srcH, 960)

        data class Attempt(
            val codecName: String?,
            val w: Int,
            val h: Int,
            val fps: Int,
            val br: Int,
            val baselineProfile: Boolean,
            val lowLatency: Boolean
        )

        val attempts = mutableListOf(
            Attempt(null, wPrimary, hPrimary, targetFps, bitrate, true, true),
            Attempt(null, wPrimary, hPrimary, targetFps, bitrate, false, true),
            Attempt(null, wMid, hMid, minOf(targetFps, 45), 4_000_000, true, false),
            Attempt(null, wMid, hMid, minOf(targetFps, 30), 3_500_000, false, false)
        )
        runCatching {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) } }
                .sortedBy { ci ->
                    val n = ci.name.lowercase()
                    if (n.contains("google") || n.startsWith("c2.android.")) 1 else 0
                }
            for (ci in infos) {
                val isSw = ci.name.lowercase().let { it.contains("google") || it.startsWith("c2.android.") }
                val cw = if (isSw) wSafe else wMid
                val ch = if (isSw) hSafe else hMid
                attempts.add(Attempt(ci.name, cw, ch, if (isSw) 30 else 45, if (isSw) 2_500_000 else 4_000_000, true, false))
                attempts.add(Attempt(ci.name, cw, ch, if (isSw) 24 else 30, if (isSw) 2_000_000 else 3_500_000, false, false))
            }
        }

        var lastErr: Exception? = null
        for (att in attempts) {
            var mc: MediaCodec? = null
            var surf: Surface? = null
            try {
                mc = if (att.codecName != null) {
                    MediaCodec.createByCodecName(att.codecName)
                } else {
                    MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                }
                val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, att.w, att.h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, att.br)
                    setInteger(MediaFormat.KEY_FRAME_RATE, att.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                    runCatching { setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 350_000) }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        runCatching { setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1) }
                    }
                    if (att.baselineProfile) {
                        runCatching {
                            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
                        }
                    }
                    if (att.lowLatency) {
                        runCatching { setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) }
                        runCatching { setInteger(MediaFormat.KEY_PRIORITY, 0) }
                        runCatching { setInteger(MediaFormat.KEY_OPERATING_RATE, att.fps) }
                    }
                }
                mc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                surf = mc.createInputSurface()
                mc.start()
                outFps = att.fps
                lastBitrateApplied = att.br
                activeEncoderName = runCatching { mc.name }.getOrDefault("android_mediacodec")
                return Triple(mc, surf, att.w to att.h)
            } catch (e: Exception) {
                lastErr = e
                try { surf?.release() } catch (_: Exception) {}
                try { mc?.release() } catch (_: Exception) {}
            }
        }
        throw lastErr ?: IllegalStateException("No H.264 encoder available (dpi=$dpi)")
    }

    private fun startProjection(resultCode: Int, data: Intent, preset: String): Pair<Boolean, String?> {
        stopProjection()
        currentPreset = preset
        configurePresetTargets(preset)
        var stage = "getMediaProjection"
        return try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mgr.getMediaProjection(resultCode, data)
                ?: return false to "getMediaProjection returned null"
            projection = proj

            stage = "registerCallback"
            val cb = object : MediaProjection.Callback() {
                override fun onStop() {
                    stopProjection()
                }
            }
            projectionCallback = cb
            proj.registerCallback(cb, mainHandler)

            val dm = currentMetrics()
            val vdCb = object : VirtualDisplay.Callback() {
                override fun onPaused() {
                    virtualDisplayPaused = true
                    onHostStats?.invoke(0.0, activeEncoderName, true)
                }

                override fun onResumed() {
                    virtualDisplayPaused = false
                    onHostStats?.invoke(adaptiveFps.toDouble(), activeEncoderName, false)
                    if (!imageMode.get()) requestSyncFrameOnly()
                }

                override fun onStopped() {
                    stopProjection()
                }
            }
            displayCallback = vdCb

            if (preset == "compat") {
                stage = "ImageReader.init"
                val reader = startImageReaderCapture(dm)
                stage = "createVirtualDisplay"
                virtualDisplay = proj.createVirtualDisplay(
                    "SwiftDeskCapture",
                    outWidth,
                    outHeight,
                    dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.surface,
                    vdCb,
                    mainHandler
                )
                onVideoConfigured?.invoke("jpeg", outWidth, outHeight, adaptiveFps, activeEncoderName)
                return true to null
            }

            stage = "MediaCodec.configure"
            val (mc, encSurf, dims) = openBestAvcEncoder(dm.widthPixels, dm.heightPixels, dm.densityDpi, preset)
            encoder = mc
            inputSurface = encSurf
            outWidth = dims.first
            outHeight = dims.second
            lastEmittedTsUs = 0L
            h264EmittedTotal.set(0)
            cachedSps = ByteArray(0)
            cachedPps = ByteArray(0)
            cachedSpsPps = ByteArray(0)
            virtualDisplayPaused = false
            imageMode.set(false)

            stage = "GlSurfacePacer.start"
            val vdSurface = try {
                val pacer = GlSurfacePacer(encSurf, outWidth, outHeight, adaptiveFps) {
                    if (running.get() && !imageMode.get()) switchToImageStream()
                }
                val inSurf = pacer.start()
                glPacer = pacer
                inSurf
            } catch (_: Exception) {
                encSurf
            }

            stage = "createVirtualDisplay"
            virtualDisplay = proj.createVirtualDisplay(
                "SwiftDeskCapture",
                outWidth,
                outHeight,
                dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                vdSurface,
                vdCb,
                mainHandler
            )

            running.set(true)
            codecConfigEmitted.set(false)
            latestCodecString = "avc1.42C029"
            latestKeyPacket = null
            startDrainThread(mc, AtomicBoolean(true))

            mainHandler.postDelayed({
                if (running.get() && !imageMode.get() && codecConfigEmitted.compareAndSet(false, true)) {
                    onVideoConfigured?.invoke(latestCodecString, outWidth, outHeight, minOf(outFps, adaptiveFps), activeEncoderName)
                }
                if (running.get() && !imageMode.get()) requestSyncFrameOnly()
            }, 250)

            // Auto-watchdog: if H.264 fails to emit >1 frame in 2.2s, seamlessly switch to ImageReader JPEG
            mainHandler.postDelayed({
                if (running.get() && !imageMode.get() && h264EmittedTotal.get() <= 1 && !virtualDisplayPaused) {
                    switchToImageStream()
                }
            }, 2200)

            true to null
        } catch (e: Exception) {
            stopProjection()
            false to "$stage failed: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    private fun startImageReaderCapture(dm: DisplayMetrics): ImageReader {
        val cap = when (currentPreset) {
            "crisp" -> 1440
            "balanced" -> 1280
            else -> 1024
        }
        val (w, h) = alignDims(dm.widthPixels, dm.heightPixels, cap)
        outWidth = w
        outHeight = h
        outFps = minOf(35, adaptiveFps)
        activeEncoderName = "jpeg_imagereader"
        latestCodecString = "jpeg"
        imageMode.set(true)
        running.set(true)
        virtualDisplayPaused = false
        return setupImageReaderLocked(w, h)
    }

    fun updateAdaptivePacing(pcRenderedFps: Int, newPcCapFps: Int, pcQueueDepth: Int, txBacklog: Int) {
        val clampedCap = newPcCapFps.coerceIn(12, 60)
        pcCapFps = clampedCap
        val maxAllowed = minOf(presetMaxFps, clampedCap)
        val now = System.currentTimeMillis()
        if (now - lastAckAdaptMs < 240L && pcQueueDepth < 2 && txBacklog < 4) {
            if (adaptiveFps > maxAllowed) {
                applyAdaptiveRate(maxAllowed)
            }
            return
        }
        lastAckAdaptMs = now

        val cur = adaptiveFps
        val next = when {
            pcQueueDepth >= 2 || txBacklog >= 4 -> {
                val floorHint = if (pcRenderedFps in 8..maxAllowed) pcRenderedFps else maxOf(15, cur - 10)
                maxOf(12, minOf(cur - 8, floorHint))
            }
            pcRenderedFps > 0 && pcRenderedFps < (cur * 0.75).toInt() -> {
                maxOf(15, minOf(cur - 4, pcRenderedFps + 3))
            }
            pcQueueDepth == 0 && txBacklog <= 1 && cur < maxAllowed -> {
                minOf(maxAllowed, cur + 6)
            }
            else -> minOf(cur, maxAllowed)
        }

        applyAdaptiveRate(next)

        if (imageMode.get()) {
            val minQ = 52
            val maxQ = when (currentPreset) {
                "crisp" -> 80
                "balanced" -> 74
                else -> 70
            }
            adaptiveJpegQuality = when {
                pcQueueDepth >= 2 || txBacklog >= 4 -> maxOf(minQ, adaptiveJpegQuality - 8)
                pcQueueDepth == 0 && txBacklog <= 1 -> minOf(maxQ, adaptiveJpegQuality + 4)
                else -> adaptiveJpegQuality
            }
        }
    }

    private fun applyAdaptiveRate(newFps: Int) {
        val clamped = newFps.coerceIn(12, minOf(60, pcCapFps))
        adaptiveFps = clamped
        glPacer?.setTargetFps(clamped)
        if (!imageMode.get()) {
            val scale = clamped.toFloat() / maxOf(1, presetMaxFps).toFloat()
            val targetBr = (baseBitrate * scale).toInt().coerceIn(900_000, baseBitrate)
            if (kotlin.math.abs(targetBr - lastBitrateApplied) >= 350_000) {
                lastBitrateApplied = targetBr
                runCatching {
                    val b = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, targetBr) }
                    encoder?.setParameters(b)
                }
            }
        }
    }

    private fun setupImageReaderLocked(w: Int, h: Int): ImageReader {
        releaseImageReaderOnly()
        val ht = HandlerThread("android-img-cap", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
        val hnd = Handler(ht.looper)
        imageThread = ht
        imageHandler = hnd
        lastImgCaptureNs = 0L
        imgFpsCount = 0
        lastImgStatsNs = System.nanoTime()

        synchronized(imgWorkerLock) {
            hasStagedFrame = false
            stagedBmp?.recycle(); stagedBmp = null
            encodeBmp?.recycle(); encodeBmp = null
            recycledBmp?.recycle(); recycledBmp = null
        }

        val encThread = Thread({ imageEncodeLoop() }, "android-img-enc").apply {
            isDaemon = true
            start()
        }
        encodeThread = encThread

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4)
        reader.setOnImageAvailableListener({ r ->
            captureAvailableImage(r)
        }, hnd)
        imageReader = reader
        hnd.postDelayed(object : Runnable {
            override fun run() {
                if (running.get() && imageMode.get()) {
                    emitImgStatsIfDue()
                    hnd.postDelayed(this, 1000)
                }
            }
        }, 1000)
        return reader
    }

    private fun captureAvailableImage(reader: ImageReader) {
        if (!running.get() || !imageMode.get()) return
        val intervalNs = 1_000_000_000L / minOf(45, adaptiveFps).coerceIn(12, 45)
        val nowNs = System.nanoTime()
        val elapsed = nowNs - lastImgCaptureNs
        if (lastImgCaptureNs != 0L && elapsed < intervalNs) {
            if (!pendingTrailingCapture) {
                pendingTrailingCapture = true
                val waitMs = ((intervalNs - elapsed) / 1_000_000L).coerceIn(4L, 60L)
                imageHandler?.postDelayed({
                    pendingTrailingCapture = false
                    imageReader?.let { captureAvailableImage(it) }
                }, waitMs)
            }
            return
        }

        val img = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return
        try {
            val plane = img.planes[0]
            val buf = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val w = img.width
            val h = img.height
            val rowBytes = w * 4
            val rowPadding = rowStride - pixelStride * w

            val bmp = obtainStagingBitmap(w, h)
            buf.rewind()
            if (rowPadding == 0 && pixelStride == 4) {
                bmp.copyPixelsFromBuffer(buf)
            } else {
                var tight = tightPixelBuf
                if (tight == null || tight.size != rowBytes * h) {
                    tight = ByteArray(rowBytes * h)
                    tightPixelBuf = tight
                }
                for (y in 0 until h) {
                    buf.position(y * rowStride)
                    buf.get(tight, y * rowBytes, rowBytes)
                }
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(tight))
            }
            lastImgCaptureNs = nowNs

            synchronized(imgWorkerLock) {
                val stale = stagedBmp
                if (stale != null && stale !== bmp && stale.width == w && stale.height == h) {
                    recycledBmp = stale
                }
                stagedBmp = bmp
                hasStagedFrame = true
                imgWorkerLock.notifyAll()
            }
        } catch (_: Exception) {
        } finally {
            img.close()
        }
    }

    private fun obtainStagingBitmap(w: Int, h: Int): Bitmap {
        synchronized(imgWorkerLock) {
            val r = recycledBmp
            if (r != null && !r.isRecycled && r.width == w && r.height == h) {
                recycledBmp = null
                return r
            }
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }

    private fun imageEncodeLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
        while (running.get() && imageMode.get()) {
            var work: Bitmap? = null
            synchronized(imgWorkerLock) {
                while (running.get() && imageMode.get() && !hasStagedFrame) {
                    try { imgWorkerLock.wait(300) } catch (_: InterruptedException) {}
                }
                if (running.get() && imageMode.get()) {
                    work = stagedBmp
                    stagedBmp = null
                    hasStagedFrame = false
                    encodeBmp = work
                }
            }
            if (!running.get() || !imageMode.get()) break
            val bmp = work ?: continue
            try {
                jpegBaos.reset()
                bmp.compress(Bitmap.CompressFormat.JPEG, adaptiveJpegQuality.coerceIn(50, 86), jpegBaos)
                val jpeg = jpegBaos.toByteArray()
                lastJpegBytes = jpeg
                onEncodedImageFrame?.invoke(jpeg)
                imgFpsCount++
                emitImgStatsIfDue()
            } catch (_: Exception) {
            } finally {
                synchronized(imgWorkerLock) {
                    encodeBmp = null
                    val curRec = recycledBmp
                    if (curRec == null || curRec.isRecycled) {
                        recycledBmp = bmp
                    } else if (curRec !== bmp) {
                        bmp.recycle()
                    }
                }
            }
        }
    }

    private fun emitImgStatsIfDue() {
        val nowNs = System.nanoTime()
        if (nowNs - lastImgStatsNs >= 1_000_000_000L) {
            val fps = imgFpsCount * 1_000_000_000.0 / (nowNs - lastImgStatsNs)
            imgFpsCount = 0
            lastImgStatsNs = nowNs
            onHostStats?.invoke(fps, "jpeg_imagereader", virtualDisplayPaused)
        }
    }

    fun switchToImageStream() {
        if (!running.get() || imageMode.get()) return
        mainHandler.post {
            if (!running.get() || imageMode.get()) return@post
            try {
                val dm = currentMetrics()
                val reader = startImageReaderCapture(dm)

                val oldPacer = glPacer
                glPacer = null
                val oldEnc = encoder
                val oldSurf = inputSurface
                encoder = null
                inputSurface = null
                activeGenToken?.set(false)

                virtualDisplay?.resize(outWidth, outHeight, dm.densityDpi)
                virtualDisplay?.setSurface(reader.surface)

                try { oldPacer?.stop() } catch (_: Exception) {}
                try { oldEnc?.stop() } catch (_: Exception) {}
                try { oldEnc?.release() } catch (_: Exception) {}
                try { oldSurf?.release() } catch (_: Exception) {}

                onVideoConfigured?.invoke("jpeg", outWidth, outHeight, adaptiveFps, "jpeg_imagereader")
                onHostStats?.invoke(adaptiveFps.toDouble(), "jpeg_imagereader", virtualDisplayPaused)
            } catch (_: Exception) {
            }
        }
    }

    private fun startDrainThread(mc: MediaCodec, token: AtomicBoolean) {
        activeGenToken?.set(false)
        activeGenToken = token
        Thread({ drainEncoderLoop(mc, token) }, "android-h264-encode").apply { isDaemon = true; start() }
    }

    fun reconfigurePreset(newPreset: String) {
        if (newPreset == "compat") {
            currentPreset = "compat"
            configurePresetTargets("compat")
            if (!imageMode.get()) {
                switchToImageStream()
            } else {
                reconfigureInternal("compat", force = true)
            }
            return
        }
        reconfigureInternal(newPreset, force = false)
    }

    private fun reconfigureInternal(newPreset: String, force: Boolean) {
        if (!isCapturing() || (!force && newPreset == currentPreset)) return
        currentPreset = newPreset
        configurePresetTargets(newPreset)
        mainHandler.post {
            if (!isCapturing()) return@post
            try {
                val dm = currentMetrics()
                if (imageMode.get() && newPreset == "compat") {
                    val reader = startImageReaderCapture(dm)
                    virtualDisplay?.resize(outWidth, outHeight, dm.densityDpi)
                    virtualDisplay?.setSurface(reader.surface)
                    onVideoConfigured?.invoke("jpeg", outWidth, outHeight, adaptiveFps, "jpeg_imagereader")
                    return@post
                }

                val oldEnc = encoder
                val oldSurf = inputSurface
                activeGenToken?.set(false)

                val (mc, encSurf, dims) = openBestAvcEncoder(dm.widthPixels, dm.heightPixels, dm.densityDpi, newPreset)
                outWidth = dims.first
                outHeight = dims.second
                encoder = mc
                inputSurface = encSurf
                latestKeyPacket = null
                cachedSps = ByteArray(0)
                cachedPps = ByteArray(0)
                cachedSpsPps = ByteArray(0)
                imageMode.set(false)
                h264EmittedTotal.set(0)
                releaseImageReaderOnly()

                var pacer = glPacer
                if (pacer == null) {
                    pacer = try {
                        GlSurfacePacer(encSurf, outWidth, outHeight, adaptiveFps) {
                            if (running.get() && !imageMode.get()) switchToImageStream()
                        }.also {
                            val inSurf = it.start()
                            glPacer = it
                            virtualDisplay?.resize(outWidth, outHeight, dm.densityDpi)
                            virtualDisplay?.setSurface(inSurf)
                        }
                    } catch (_: Exception) {
                        virtualDisplay?.resize(outWidth, outHeight, dm.densityDpi)
                        virtualDisplay?.setSurface(encSurf)
                        null
                    }
                } else {
                    pacer.setTargetFps(adaptiveFps)
                    pacer.swapOutputSurface(encSurf, outWidth, outHeight)
                    virtualDisplay?.resize(outWidth, outHeight, dm.densityDpi)
                    pacer.inputSurface?.let { virtualDisplay?.setSurface(it) }
                }

                try { oldEnc?.stop() } catch (_: Exception) {}
                try { oldEnc?.release() } catch (_: Exception) {}
                try { oldSurf?.release() } catch (_: Exception) {}

                onVideoConfigured?.invoke(latestCodecString, outWidth, outHeight, minOf(outFps, adaptiveFps), activeEncoderName)
                startDrainThread(mc, AtomicBoolean(true))
                mainHandler.postDelayed({ if (running.get()) requestSyncFrameOnly() }, 150)
            } catch (_: Exception) {
            }
        }
    }

    private fun requestSyncFrameOnly() {
        try {
            val b = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            encoder?.setParameters(b)
            glPacer?.requestImmediateDraw()
        } catch (_: Exception) {
        }
    }

    fun requestKeyframe() {
        if (imageMode.get()) {
            imageHandler?.post {
                lastImgCaptureNs = 0L
                val captured = imageReader?.let {
                    captureAvailableImage(it)
                    lastImgCaptureNs != 0L
                } ?: false
                if (!captured) {
                    lastJpegBytes?.let { onEncodedImageFrame?.invoke(it) }
                }
            }
            return
        }
        requestSyncFrameOnly()
    }

    fun deliverCachedKeyframeIfNeeded() {
        if (imageMode.get()) {
            lastJpegBytes?.let { onEncodedImageFrame?.invoke(it) }
            return
        }
        latestKeyPacket?.let { keyPkt ->
            lastEmittedTsUs = maxOf(lastEmittedTsUs + 1000L, System.nanoTime() / 1000L)
            onEncodedPacket?.invoke(true, lastEmittedTsUs, outWidth, outHeight, keyPkt)
        }
    }

    private fun updateSpsPpsFrom(annexB: ByteArray) {
        val units = splitNalUnits(annexB)
        var changed = false
        for (nal in units) {
            if (nal.size < 4) continue
            val sc = if (nal[2] == 1.toByte()) 3 else 4
            if (sc >= nal.size) continue
            val t = nal[sc].toInt() and 0x1F
            if (t == 7) {
                cachedSps = nal
                parseAvcString(nal)?.let { latestCodecString = it }
                changed = true
            } else if (t == 8) {
                cachedPps = nal
                changed = true
            }
        }
        if (changed) {
            cachedSpsPps = cachedSps + cachedPps
        }
    }

    private fun splitNalUnits(annexB: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Int>()
        var i = 0
        while (i < annexB.size - 3) {
            if (annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte()) {
                if (annexB[i + 2] == 1.toByte()) {
                    starts.add(i)
                    i += 3
                    continue
                } else if (i + 3 < annexB.size && annexB[i + 2] == 0.toByte() && annexB[i + 3] == 1.toByte()) {
                    starts.add(i)
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return listOf(ensureStartCode(annexB))
        val out = ArrayList<ByteArray>(starts.size)
        for (idx in starts.indices) {
            val s = starts[idx]
            val e = if (idx + 1 < starts.size) starts[idx + 1] else annexB.size
            if (e > s) out.add(annexB.copyOfRange(s, e))
        }
        return out
    }

    private fun drainEncoderLoop(mc: MediaCodec, loopActive: AtomicBoolean) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        val info = MediaCodec.BufferInfo()
        var fpsCount = 0
        var lastStatsNs = System.nanoTime()

        while (running.get() && loopActive.get() && !imageMode.get() && encoder === mc) {
            try {
                val idx = mc.dequeueOutputBuffer(info, 25_000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val fmtOut = mc.outputFormat
                    val cfgBytes = extractCsd(fmtOut.getByteBuffer("csd-0")) + extractCsd(fmtOut.getByteBuffer("csd-1"))
                    if (cfgBytes.isNotEmpty()) {
                        updateSpsPpsFrom(cfgBytes)
                        if (cachedSps.isNotEmpty() && cachedPps.isNotEmpty()) {
                            codecConfigEmitted.set(true)
                            onVideoConfigured?.invoke(latestCodecString, outWidth, outHeight, minOf(outFps, adaptiveFps), activeEncoderName)
                        }
                    }
                } else if (idx >= 0) {
                    val buf: ByteBuffer? = mc.getOutputBuffer(idx)
                    if (buf != null && info.size > 0) {
                        val rawBytes = ByteArray(info.size)
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        buf.get(rawBytes)
                        val bytes = ensureStartCode(rawBytes)

                        val isCodecCfg = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (isCodecCfg) {
                            updateSpsPpsFrom(bytes)
                            if (cachedSps.isNotEmpty() && cachedPps.isNotEmpty()) {
                                codecConfigEmitted.set(true)
                                onVideoConfigured?.invoke(latestCodecString, outWidth, outHeight, minOf(outFps, adaptiveFps), activeEncoderName)
                            }
                        }
                        if (!isCodecCfg || hasNalType(bytes, 5)) {
                            updateSpsPpsFrom(bytes)
                            val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 || hasNalType(bytes, 5)
                            val payload = if (isKey && cachedSpsPps.isNotEmpty() && (!hasNalType(bytes, 7) || !hasNalType(bytes, 8))) {
                                cachedSpsPps + bytes
                            } else {
                                bytes
                            }
                            if (isKey) {
                                latestKeyPacket = payload
                            }
                            val rawTs = if (info.presentationTimeUs > 0L) info.presentationTimeUs else System.nanoTime() / 1000L
                            lastEmittedTsUs = maxOf(lastEmittedTsUs + 1000L, rawTs)
                            onEncodedPacket?.invoke(isKey, lastEmittedTsUs, outWidth, outHeight, payload)
                            h264EmittedTotal.incrementAndGet()
                            fpsCount++
                        }
                    }
                    mc.releaseOutputBuffer(idx, false)
                }

                val nowNs = System.nanoTime()
                if (nowNs - lastStatsNs >= 1_000_000_000L) {
                    val fps = fpsCount * 1_000_000_000.0 / (nowNs - lastStatsNs)
                    fpsCount = 0
                    lastStatsNs = nowNs
                    onHostStats?.invoke(fps, activeEncoderName, virtualDisplayPaused)
                }
            } catch (_: Exception) {
                if (running.get() && !imageMode.get()) {
                    switchToImageStream()
                }
                break
            }
        }
    }

    private fun releaseImageReaderOnly() {
        synchronized(imgWorkerLock) {
            hasStagedFrame = false
            imgWorkerLock.notifyAll()
        }
        try { encodeThread?.join(500) } catch (_: Exception) {}
        encodeThread = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        try { imageThread?.quitSafely() } catch (_: Exception) {}
        imageThread = null
        imageHandler = null
        synchronized(imgWorkerLock) {
            try { stagedBmp?.recycle() } catch (_: Exception) {}
            try { encodeBmp?.recycle() } catch (_: Exception) {}
            try { recycledBmp?.recycle() } catch (_: Exception) {}
            stagedBmp = null
            encodeBmp = null
            recycledBmp = null
        }
        tightPixelBuf = null
    }

    private fun extractCsd(buf: ByteBuffer?): ByteArray {
        if (buf == null) return ByteArray(0)
        val dup = buf.duplicate()
        val arr = ByteArray(dup.remaining())
        dup.get(arr)
        return ensureStartCode(arr)
    }

    private fun ensureStartCode(bytes: ByteArray): ByteArray {
        if (bytes.isEmpty()) return bytes
        if (bytes.size >= 3 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() &&
            (bytes[2] == 1.toByte() || (bytes.size >= 4 && bytes[2] == 0.toByte() && bytes[3] == 1.toByte()))
        ) {
            return bytes
        }
        return byteArrayOf(0, 0, 0, 1) + bytes
    }

    private fun hasNalType(annexB: ByteArray, targetType: Int): Boolean {
        for (i in 0 until annexB.size - 3) {
            if (annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte()) {
                val sc = if (annexB[i + 2] == 1.toByte()) 3 else if (i + 3 < annexB.size && annexB[i + 2] == 0.toByte() && annexB[i + 3] == 1.toByte()) 4 else 0
                if (sc > 0) {
                    val nal = i + sc
                    if (nal < annexB.size && (annexB[nal].toInt() and 0x1F) == targetType) return true
                }
            }
        }
        return false
    }

    private fun parseAvcString(annexB: ByteArray): String? {
        for (i in 0 until annexB.size - 5) {
            if (annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte()) {
                val sc = if (annexB[i + 2] == 1.toByte()) 3 else if (i + 3 < annexB.size && annexB[i + 2] == 0.toByte() && annexB[i + 3] == 1.toByte()) 4 else 0
                if (sc > 0) {
                    val nal = i + sc
                    if (nal + 3 < annexB.size && (annexB[nal].toInt() and 0x1F) == 7) {
                        return "avc1.%02X%02X%02X".format(
                            annexB[nal + 1].toInt() and 0xFF,
                            annexB[nal + 2].toInt() and 0xFF,
                            annexB[nal + 3].toInt() and 0xFF
                        )
                    }
                }
            }
        }
        return null
    }

    fun stopProjection() {
        running.set(false)
        imageMode.set(false)
        activeGenToken?.set(false)
        latestKeyPacket = null
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        displayCallback = null
        try { glPacer?.stop() } catch (_: Exception) {}
        glPacer = null
        try { encoder?.stop() } catch (_: Exception) {}
        try { encoder?.release() } catch (_: Exception) {}
        encoder = null
        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null
        releaseImageReaderOnly()
        val cb = projectionCallback
        projectionCallback = null
        if (cb != null) {
            try { projection?.unregisterCallback(cb) } catch (_: Exception) {}
        }
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
    }

    override fun onDestroy() {
        stopProjection()
        completePendingStart(false, "ScreenShareService destroyed")
        if (activeService === this) activeService = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "SwiftDesk Screen Share", NotificationManager.IMPORTANCE_LOW)
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

    companion object {
        private const val CHANNEL_ID = "swiftdesk_projection"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "result_data"
        const val EXTRA_PRESET = "preset"

        @Volatile
        var activeService: ScreenShareService? = null

        @Volatile
        var activeOwnerId: String? = null

        private val ownerLock = Any()

        fun claimOwner(ownerId: String) {
            synchronized(ownerLock) {
                activeOwnerId = ownerId
            }
        }

        fun releaseOwner(ownerId: String): Boolean {
            synchronized(ownerLock) {
                if (activeOwnerId == ownerId) {
                    activeOwnerId = null
                    return true
                }
                return false
            }
        }

        @Volatile
        var onEncodedPacket: ((Boolean, Long, Int, Int, ByteArray) -> Unit)? = null

        @Volatile
        var onEncodedImageFrame: ((ByteArray) -> Unit)? = null

        @Volatile
        var onVideoConfigured: ((String, Int, Int, Int, String) -> Unit)? = null

        @Volatile
        var onHostStats: ((Double, String, Boolean) -> Unit)? = null

        @Volatile
        var pendingStartResult: ((Boolean, String?) -> Unit)? = null

        fun completePendingStart(ok: Boolean, errorDetail: String? = null) {
            val cb = pendingStartResult
            pendingStartResult = null
            cb?.invoke(ok, errorDetail)
        }
    }
}
