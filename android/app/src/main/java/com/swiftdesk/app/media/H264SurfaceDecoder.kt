package com.swiftdesk.app.media

import android.graphics.BitmapFactory
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hardware-accelerated H.264 Annex-B decoder rendering directly onto a SurfaceView.
 */
class H264SurfaceDecoder(
    private val onStatsFps: (Int) -> Unit,
    private val onVideoSize: (Int, Int) -> Unit,
    private val onRequestKeyframe: () -> Unit
) {
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var curWidth = 0
    private var curHeight = 0
    private var waitingForKey = true
    private val codecLock = Any()
    private val fpsCount = AtomicInteger(0)
    @Volatile
    var lastMeasuredFps: Int = 0
        private set
    @Volatile
    private var running = true

    init {
        Thread({
            while (running) {
                try {
                    Thread.sleep(1000)
                    val measured = fpsCount.getAndSet(0)
                    lastMeasuredFps = measured
                    onStatsFps(measured)
                } catch (_: Exception) {
                }
            }
        }, "decode-fps-ticker").apply { isDaemon = true; start() }
    }

    fun attachSurface(s: Surface?) {
        synchronized(codecLock) {
            surface = s
            if (s == null) {
                releaseCodecLocked()
            } else {
                waitingForKey = true
                onRequestKeyframe()
            }
        }
    }

    fun resetStream(width: Int, height: Int) {
        synchronized(codecLock) {
            if (width != curWidth || height != curHeight) {
                releaseCodecLocked()
                curWidth = width
                curHeight = height
            }
            waitingForKey = true
        }
    }

    fun decodeImageFrame(jpegBytes: ByteArray) {
        synchronized(codecLock) {
            val surf = surface ?: return
            if (codec != null) {
                releaseCodecLocked()
            }
            val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size) ?: return
            try {
                if (bmp.width != curWidth || bmp.height != curHeight) {
                    curWidth = bmp.width
                    curHeight = bmp.height
                    onVideoSize(curWidth, curHeight)
                }
                val canvas = surf.lockCanvas(null)
                try {
                    val dst = Rect(0, 0, canvas.width, canvas.height)
                    canvas.drawBitmap(bmp, null, dst, null)
                } finally {
                    surf.unlockCanvasAndPost(canvas)
                }
                fpsCount.incrementAndGet()
            } catch (_: Exception) {
            } finally {
                bmp.recycle()
            }
        }
    }

    fun decodeFrame(isKeyframe: Boolean, tsUs: Long, width: Int, height: Int, annexB: ByteArray) {
        synchronized(codecLock) {
            val surf = surface ?: return
            if (width != curWidth || height != curHeight) {
                releaseCodecLocked()
                curWidth = width
                curHeight = height
                waitingForKey = true
            }
            if (waitingForKey) {
                if (!isKeyframe) return
                val (sps, pps) = extractSpsPps(annexB)
                if (!configureCodecLocked(surf, maxOf(64, width), maxOf(64, height), sps, pps)) {
                    return
                }
                waitingForKey = false
                onVideoSize(width, height)
            }

            val mc = codec ?: return
            try {
                val inIdx = mc.dequeueInputBuffer(8_000)
                if (inIdx >= 0) {
                    val inBuf = mc.getInputBuffer(inIdx) ?: return
                    inBuf.clear()
                    if (inBuf.capacity() >= annexB.size) {
                        inBuf.put(annexB)
                        val flags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        mc.queueInputBuffer(inIdx, 0, annexB.size, tsUs, flags)
                    } else {
                        mc.queueInputBuffer(inIdx, 0, 0, tsUs, 0)
                    }
                }
                val info = MediaCodec.BufferInfo()
                while (true) {
                    val outIdx = mc.dequeueOutputBuffer(info, 0)
                    if (outIdx >= 0) {
                        mc.releaseOutputBuffer(outIdx, true)
                        fpsCount.incrementAndGet()
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val fmt = mc.outputFormat
                        val ow = fmt.getInteger(MediaFormat.KEY_WIDTH)
                        val oh = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                        onVideoSize(ow, oh)
                    } else {
                        break
                    }
                }
            } catch (_: Exception) {
                releaseCodecLocked()
                waitingForKey = true
                onRequestKeyframe()
            }
        }
    }

    private fun configureCodecLocked(
        surf: Surface,
        width: Int,
        height: Int,
        sps: ByteArray?,
        pps: ByteArray?
    ): Boolean {
        releaseCodecLocked()
        return try {
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            if (sps != null) fmt.setByteBuffer("csd-0", ByteBuffer.wrap(sps))
            if (pps != null) fmt.setByteBuffer("csd-1", ByteBuffer.wrap(pps))
            val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            mc.configure(fmt, surf, null, 0)
            mc.start()
            codec = mc
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun releaseCodecLocked() {
        val mc = codec
        codec = null
        if (mc != null) {
            try { mc.stop() } catch (_: Exception) {}
            try { mc.release() } catch (_: Exception) {}
        }
    }

    fun release() {
        running = false
        synchronized(codecLock) {
            releaseCodecLocked()
            surface = null
        }
    }

    companion object {
        fun extractSpsPps(annexB: ByteArray): Pair<ByteArray?, ByteArray?> {
            val nalSlices = mutableListOf<Pair<Int, Int>>()
            var i = 0
            val n = annexB.size
            var curStart = -1
            while (i < n - 3) {
                val scLen = when {
                    annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() && annexB[i + 2] == 1.toByte() -> 3
                    i + 3 < n && annexB[i] == 0.toByte() && annexB[i + 1] == 0.toByte() &&
                        annexB[i + 2] == 0.toByte() && annexB[i + 3] == 1.toByte() -> 4
                    else -> 0
                }
                if (scLen > 0) {
                    if (curStart >= 0) nalSlices.add(curStart to i)
                    curStart = i
                    i += scLen
                } else {
                    i++
                }
            }
            if (curStart >= 0) nalSlices.add(curStart to n)

            var sps: ByteArray? = null
            var pps: ByteArray? = null
            for ((s, e) in nalSlices) {
                val hdrOff = if (s + 3 < e && annexB[s + 2] == 1.toByte()) s + 3 else s + 4
                if (hdrOff >= e) continue
                val nalType = annexB[hdrOff].toInt() and 0x1F
                if (nalType == 7 && sps == null) sps = annexB.copyOfRange(s, e)
                if (nalType == 8 && pps == null) pps = annexB.copyOfRange(s, e)
            }
            return sps to pps
        }
    }
}
