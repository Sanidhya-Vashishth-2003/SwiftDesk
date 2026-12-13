package com.swiftdesk.app.session

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Environment
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import com.swiftdesk.app.crypto.E2EECipher
import com.swiftdesk.app.crypto.PasswordAuth
import com.swiftdesk.app.data.AppConfigStore
import com.swiftdesk.app.host.ScreenShareService
import com.swiftdesk.app.host.SwiftDeskAccessibilityService
import com.swiftdesk.app.media.H264SurfaceDecoder
import com.swiftdesk.app.media.PcmAudioPlayer
import com.swiftdesk.app.network.NetworkManager
import com.swiftdesk.app.network.TransportChannel
import com.swiftdesk.app.protocol.MsgType
import com.swiftdesk.app.protocol.WireCodec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class FileItem(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long
)

data class ChatEntry(
    val sender: String,
    val text: String,
    val fromSelf: Boolean
)

data class IncomingSessionRequest(
    val requestId: String,
    val clientId: String,
    val clientName: String,
    val transport: String,
    val fingerprint: String,
    val future: CompletableFuture<Boolean>
)

data class PasswordPromptEvent(
    val remoteName: String,
    val allowSkip: Boolean,
    val future: CompletableFuture<String>
)

class ViewerSession(
    private val context: Context,
    private val configStore: AppConfigStore,
    private val networkManager: NetworkManager,
    @Volatile private var transport: TransportChannel,
    private val target: String,
    private val preset: String,
    private val viewOnly: Boolean,
    val decoder: H264SurfaceDecoder,
    val audioPlayer: PcmAudioPlayer,
    private val onStatusText: (String) -> Unit,
    private val onPasswordPrompt: (PasswordPromptEvent) -> Unit,
    private val onConnected: (remoteName: String, transportKind: String, fingerprint: String, monitors: List<Pair<Int, String>>, platform: String) -> Unit,
    private val onReconnecting: (reconnecting: Boolean, transportKind: String) -> Unit,
    private val onRttMs: (Double) -> Unit,
    private val onRemoteFiles: (path: String, parent: String, items: List<FileItem>) -> Unit,
    private val onFileProgress: (String) -> Unit,
    private val onChat: (ChatEntry) -> Unit,
    private val onClosed: (error: String?) -> Unit
) {
    private val cipher = E2EECipher()
    private val sendQueue = LinkedBlockingQueue<ByteArray>(256)
    private val pingTs = ConcurrentHashMap<String, Long>()
    private val incomingFiles = ConcurrentHashMap<String, Pair<File, FileOutputStream>>()
    @Volatile
    private var stopped = false
    @Volatile
    private var paused = false
    private var remoteName = target
    private var remoteId = target
    private var sessionId = ""
    private var resumeToken = ""

    fun startAsync() {
        Thread({
            try {
                runHandshakeAndLoop()
            } catch (e: Exception) {
                if (!stopped) onClosed(e.message ?: "Connection closed")
            } finally {
                close()
            }
        }, "android-viewer-session").apply { isDaemon = true; start() }
    }

    private fun sendRaw(frame: ByteArray) {
        val out = if (cipher.active) cipher.encrypt(frame) else frame
        transport.send(out)
    }

    private fun recvRaw(timeoutMs: Long = 0): ByteArray {
        val raw = transport.recv(timeoutMs) ?: throw IllegalStateException("Disconnected")
        return if (cipher.active) cipher.decrypt(raw) else raw
    }

    fun enqueue(frame: ByteArray) {
        if (stopped || paused) return
        if (sendQueue.remainingCapacity() == 0) sendQueue.poll()
        sendQueue.offer(frame)
    }

    private fun runHandshakeAndLoop() {
        val hello = WireCodec.encodeJsonFrame(
            MsgType.HELLO,
            JSONObject()
                .put("client_id", configStore.deskId)
                .put("device_name", configStore.deviceName)
                .put("pubkey", Base64.encodeToString(cipher.publicBytes, Base64.NO_WRAP))
                .put("preset", preset)
                .put("view_only", viewOnly)
        )
        transport.send(hello)

        val ackRaw = recvRaw(8000)
        if (WireCodec.decodeType(ackRaw) != MsgType.HELLO_ACK) throw IllegalStateException("Invalid handshake")
        val ack = WireCodec.decodeJsonPayload(ackRaw)
        remoteId = ack.optString("desk_id", target)
        remoteName = ack.optString("device_name", remoteId)
        val peerPub = Base64.decode(ack.getString("pubkey"), Base64.DEFAULT)
        val fingerprint = cipher.deriveSessionKeys(peerPub, isInitiator = true)

        val unattended = ack.optBoolean("unattended_available", false)
        val requireApproval = ack.optBoolean("require_approval", true)
        var password = ""
        if (unattended) {
            val fut = CompletableFuture<String>()
            onPasswordPrompt(PasswordPromptEvent(remoteName, allowSkip = requireApproval, future = fut))
            password = fut.get(45, TimeUnit.SECONDS)
        }

        onStatusText("Waiting for $remoteName approval...")
        sendRaw(WireCodec.encodeJsonFrame(MsgType.AUTH_RESPONSE, JSONObject().put("password", password)))

        val resRaw = recvRaw(45_000)
        if (WireCodec.decodeType(resRaw) != MsgType.AUTH_RESULT) throw IllegalStateException("Auth failed")
        val res = WireCodec.decodeJsonPayload(resRaw)
        if (!res.optBoolean("ok", false)) {
            throw IllegalStateException(res.optString("error", "Connection declined"))
        }

        sessionId = res.optString("session_id")
        resumeToken = res.optString("resume_token")
        val monitors = mutableListOf<Pair<Int, String>>()
        val mArr = res.optJSONArray("monitors")
        if (mArr != null) {
            for (i in 0 until mArr.length()) {
                val m = mArr.getJSONObject(i)
                monitors.add(m.getInt("index") to "Display ${m.getInt("index") + 1} (${m.optInt("width")}x${m.optInt("height")})")
            }
        }
        val platform = res.optString("platform", "windows")
        configStore.recordRecent(remoteId, remoteName, preset)
        onConnected(remoteName, transport.kind, fingerprint, monitors, platform)

        while (!stopped) {
            paused = false
            val explicitClose = runActiveTransport()
            if (explicitClose || stopped || sessionId.isEmpty() || resumeToken.isEmpty()) {
                break
            }
            if (!attemptResume()) {
                throw IllegalStateException("Connection lost and could not reconnect within 35s")
            }
        }
        onClosed(null)
    }

    private fun runActiveTransport(): Boolean {
        val doneLatch = CountDownLatch(1)
        val explicitClose = AtomicBoolean(false)
        val loopBroken = AtomicBoolean(false)

        val sendThread = Thread({
            while (!stopped && !loopBroken.get()) {
                try {
                    val f = sendQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    sendRaw(f)
                } catch (_: Exception) {
                    loopBroken.set(true)
                    doneLatch.countDown()
                    break
                }
            }
        }, "viewer-send").apply { isDaemon = true; start() }

        val pingThread = Thread({
            try { Thread.sleep(350) } catch (_: Exception) {}
            var ticks = 0
            while (!stopped && !loopBroken.get()) {
                try {
                    enqueue(WireCodec.packFrameAck(decoder.lastMeasuredFps, 60, 0, 0))
                    if (ticks % 4 == 0) {
                        val token = (System.nanoTime() and 0xFFFFFFFFFFL).toString(16).toByteArray()
                        pingTs[String(token)] = System.nanoTime()
                        enqueue(WireCodec.encodeFrame(MsgType.PING, token))
                    }
                    ticks++
                    Thread.sleep(350)
                } catch (_: Exception) {
                    break
                }
            }
        }, "viewer-ping").apply { isDaemon = true; start() }

        val recvThread = Thread({
            try {
                while (!stopped && !loopBroken.get()) {
                    val raw = recvRaw(0)
                    when (WireCodec.decodeType(raw)) {
                        MsgType.VIDEO_FRAME -> {
                            val vf = WireCodec.unpackVideoFrame(raw)
                            decoder.decodeFrame(vf.isKeyframe, vf.timestampUs, vf.width, vf.height, vf.nalBytes)
                        }
                        MsgType.IMAGE_FRAME -> {
                            if (raw.size > 1) {
                                decoder.decodeImageFrame(raw.copyOfRange(1, raw.size))
                            }
                        }
                        MsgType.VIDEO_CONFIG -> {
                            val cfg = WireCodec.decodeJsonPayload(raw)
                            decoder.resetStream(cfg.optInt("width", 1280), cfg.optInt("height", 720))
                        }
                        MsgType.AUDIO_CONFIG -> {
                            val cfg = WireCodec.decodeJsonPayload(raw)
                            if (!cfg.has("error")) {
                                audioPlayer.configure(cfg.optInt("sample_rate", 48000), cfg.optInt("channels", 2))
                            }
                        }
                        MsgType.AUDIO_FRAME -> {
                            val af = WireCodec.unpackAudioFrame(raw)
                            audioPlayer.pushPcm(af.sampleRate, af.channels, af.pcmBytes)
                        }
                        MsgType.PONG -> {
                            val key = String(raw, 1, raw.size - 1)
                            pingTs.remove(key)?.let { t0 ->
                                onRttMs((System.nanoTime() - t0) / 1_000_000.0)
                            }
                        }
                        MsgType.CLIPBOARD_TEXT -> {
                            val text = WireCodec.decodeJsonPayload(raw).optString("text")
                            if (text.isNotEmpty()) {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("SwiftDesk", text))
                            }
                        }
                        MsgType.CHAT_MESSAGE -> {
                            val text = WireCodec.decodeJsonPayload(raw).optString("text")
                            onChat(ChatEntry(remoteName, text, fromSelf = false))
                        }
                        MsgType.FILE_LIST_RESP -> {
                            val j = WireCodec.decodeJsonPayload(raw)
                            val entries = j.optJSONArray("entries") ?: JSONArray()
                            val list = mutableListOf<FileItem>()
                            for (i in 0 until entries.length()) {
                                val e = entries.getJSONObject(i)
                                list.add(FileItem(e.getString("name"), e.getString("path"), e.getBoolean("is_dir"), e.optLong("size", 0)))
                            }
                            onRemoteFiles(j.optString("path"), j.optString("parent"), list)
                        }
                        MsgType.FILE_UPLOAD_START -> {
                            val j = WireCodec.decodeJsonPayload(raw)
                            val tid = j.getString("transfer_id")
                            val fname = File(j.getString("filename")).name
                            val dlDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SwiftDesk")
                            dlDir.mkdirs()
                            var dest = File(dlDir, fname)
                            if (dest.exists()) dest = File(dlDir, "${System.currentTimeMillis()}_$fname")
                            incomingFiles[tid] = dest to FileOutputStream(dest)
                            onFileProgress("Downloading $fname...")
                        }
                        MsgType.FILE_CHUNK -> {
                            val (tid, data) = WireCodec.unpackFileChunk(raw)
                            incomingFiles[tid]?.second?.write(data)
                        }
                        MsgType.FILE_DONE -> {
                            val j = WireCodec.decodeJsonPayload(raw)
                            val tid = j.getString("transfer_id")
                            incomingFiles.remove(tid)?.let { (f, fos) ->
                                fos.close()
                                onFileProgress("Saved to Downloads/SwiftDesk/${f.name}")
                            }
                        }
                        MsgType.FILE_ERROR -> {
                            onFileProgress("File error: ${WireCodec.decodeJsonPayload(raw).optString("error")}")
                        }
                        MsgType.SESSION_CLOSE -> {
                            explicitClose.set(true)
                            break
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                loopBroken.set(true)
                doneLatch.countDown()
            }
        }, "viewer-recv").apply { isDaemon = true; start() }

        doneLatch.await()
        loopBroken.set(true)
        sendThread.interrupt()
        pingThread.interrupt()
        recvThread.interrupt()
        return explicitClose.get()
    }

    private fun attemptResume(): Boolean {
        paused = true
        onReconnecting(true, transport.kind)
        try { transport.close() } catch (_: Exception) {}

        val reconnectTarget = if (remoteId.length == 9 && remoteId.all { it.isDigit() }) remoteId else target
        val deadline = System.currentTimeMillis() + 35_000L
        while (!stopped && System.currentTimeMillis() < deadline) {
            try { Thread.sleep(750) } catch (_: Exception) { break }
            if (stopped) return false
            try {
                val newTr = networkManager.connectToTarget(reconnectTarget)
                val req = WireCodec.encodeJsonFrame(
                    MsgType.HELLO_RESUME,
                    JSONObject().put("session_id", sessionId).put("resume_token", resumeToken)
                )
                newTr.send(req)
                val rawAck = newTr.recv(6000)
                if (rawAck != null) {
                    val dec = cipher.decrypt(rawAck)
                    if (WireCodec.decodeType(dec) == MsgType.HELLO_RESUME_ACK &&
                        WireCodec.decodeJsonPayload(dec).optBoolean("ok", false)
                    ) {
                        transport = newTr
                        paused = false
                        enqueue(WireCodec.encodeFrame(MsgType.REQUEST_KEYFRAME))
                        onReconnecting(false, newTr.kind)
                        return true
                    }
                }
                newTr.close()
            } catch (_: Exception) {
            }
        }
        return false
    }

    fun sendChat(text: String) {
        enqueue(WireCodec.encodeJsonFrame(MsgType.CHAT_MESSAGE, JSONObject().put("text", text)))
        onChat(ChatEntry(configStore.deviceName, text, fromSelf = true))
    }

    fun uploadStream(filename: String, size: Long, destDir: String, bytes: ByteArray) {
        Thread({
            val tid = System.nanoTime().toString(16)
            enqueue(
                WireCodec.encodeJsonFrame(
                    MsgType.FILE_UPLOAD_START,
                    JSONObject().put("transfer_id", tid).put("filename", filename).put("size", size).put("dest_dir", destDir)
                )
            )
            var off = 0
            while (off < bytes.size && !stopped) {
                val end = minOf(bytes.size, off + 65536)
                val chunk = bytes.copyOfRange(off, end)
                enqueue(WireCodec.packFileChunk(tid, chunk))
                off = end
                Thread.sleep(2)
            }
            enqueue(WireCodec.encodeJsonFrame(MsgType.FILE_DONE, JSONObject().put("transfer_id", tid).put("filename", filename).put("size", size)))
            onFileProgress("Uploaded $filename")
        }, "android-upload").apply { isDaemon = true; start() }
    }

    fun close() {
        if (stopped) return
        stopped = true
        try { sendRaw(WireCodec.encodeFrame(MsgType.SESSION_CLOSE)) } catch (_: Exception) {}
        incomingFiles.values.forEach { try { it.second.close() } catch (_: Exception) {} }
        incomingFiles.clear()
        audioPlayer.stop()
        transport.close()
    }
}

/**
 * Serves incoming Laptop/Android connections on Android and survives app minimize + 35s breaks.
 */
class AndroidHostSession(
    private val context: Context,
    private val configStore: AppConfigStore,
    @Volatile private var transport: TransportChannel,
    private val hostRegistry: ConcurrentHashMap<String, AndroidHostSession>,
    private val onApprovalNeeded: (IncomingSessionRequest) -> Unit,
    private val onScreenShareNeeded: (preset: String, readyCallback: (Boolean, String?) -> Unit) -> Unit,
    private val onHostStatus: (active: Boolean, peerName: String) -> Unit,
    private val onChat: (ChatEntry) -> Unit
) {
    private val cipher = E2EECipher()
    private val sessionId = UUID.randomUUID().toString().replace("-", "").take(16)
    private val resumeToken = UUID.randomUUID().toString().replace("-", "") + System.nanoTime().toString(16)
    private val sendQueue = LinkedBlockingQueue<ByteArray>(128)
    private val incomingFiles = ConcurrentHashMap<String, Pair<File, FileOutputStream>>()
    private val gesturePoints = mutableListOf<Pair<Float, Float>>()
    private var pointerDownTime = 0L
    private var cachedWidth = 1080
    private var cachedHeight = 2400
    private var lastMetricsMs = 0L
    private var clientName = "Remote User"
    @Volatile
    private var stopped = false
    @Volatile
    private var paused = false
    @Volatile
    private var ownsProjection = false
    @Volatile
    private var dropUntilKeyframe = false
    @Volatile
    private var lastKeyframeReqMs = 0L
    @Volatile
    private var resumeSignal = CompletableFuture<Boolean>()

    fun startAsync() {
        Thread({
            var registered = false
            var handedOver = false
            try {
                val res = runHandshake()
                if (res == "resumed") {
                    handedOver = true
                    return@Thread
                }
                if (res != "started") return@Thread
                hostRegistry[sessionId] = this
                registered = true
                runSessionWithResume()
            } catch (_: Exception) {
            } finally {
                if (registered) hostRegistry.remove(sessionId)
                if (!handedOver) close()
            }
        }, "android-host-session").apply { isDaemon = true; start() }
    }

    private fun attachResumedTransport(newTr: TransportChannel) {
        val old = transport
        transport = newTr
        try { old.close() } catch (_: Exception) {}
        paused = false
        resumeSignal.complete(true)
        onHostStatus(true, "$clientName (Resumed)")
    }

    private fun sendRaw(frame: ByteArray) {
        val out = if (cipher.active) cipher.encrypt(frame) else frame
        transport.send(out)
    }

    private fun recvRaw(timeoutMs: Long = 0): ByteArray {
        val raw = transport.recv(timeoutMs) ?: throw IllegalStateException("Closed")
        return if (cipher.active) cipher.decrypt(raw) else raw
    }

    private fun enqueue(frame: ByteArray, droppable: Boolean = false) {
        if (stopped || paused) return
        val mtype = if (frame.isNotEmpty()) (frame[0].toInt() and 0xFF) else 0
        if (mtype == MsgType.IMAGE_FRAME) {
            // Keep at most 1 latest JPEG frame queued so slow Wi-Fi never builds latency backlog
            if (sendQueue.isNotEmpty()) {
                sendQueue.removeIf { q -> q.isNotEmpty() && (q[0].toInt() and 0xFF) == MsgType.IMAGE_FRAME }
            }
            if (sendQueue.size >= 4) {
                ScreenShareService.activeService?.updateAdaptivePacing(0, 60, 1, sendQueue.size)
            }
        } else {
            val isVideo = mtype == MsgType.VIDEO_FRAME
            val isKeyVideo = isVideo && frame.size > 1 && (frame[1].toInt() and 1) == 1
            if (isVideo && !isKeyVideo) {
                if (dropUntilKeyframe) return
                if (sendQueue.size >= 4) {
                    ScreenShareService.activeService?.updateAdaptivePacing(0, 60, 1, sendQueue.size)
                }
                if (sendQueue.size >= 18) {
                    dropUntilKeyframe = true
                    ScreenShareService.activeService?.updateAdaptivePacing(0, 60, 2, sendQueue.size)
                    val now = System.currentTimeMillis()
                    if (now - lastKeyframeReqMs > 250L) {
                        lastKeyframeReqMs = now
                        ScreenShareService.activeService?.requestKeyframe()
                    }
                    return
                }
            } else if (isKeyVideo) {
                dropUntilKeyframe = false
                sendQueue.removeIf { queued -> queued.isNotEmpty() && (queued[0].toInt() and 0xFF) == MsgType.VIDEO_FRAME }
            } else if (droppable && sendQueue.size > 24) {
                return
            }
        }
        if (sendQueue.remainingCapacity() == 0) sendQueue.poll()
        sendQueue.offer(frame)
    }

    private fun runHandshake(): String {
        val helloRaw = recvRaw(8000)
        val mtype = WireCodec.decodeType(helloRaw)

        if (mtype == MsgType.HELLO_RESUME) {
            val info = WireCodec.decodeJsonPayload(helloRaw)
            val sid = info.optString("session_id")
            val rtok = info.optString("resume_token")
            val existing = hostRegistry[sid]
            if (existing != null && MessageDigest.isEqual(existing.resumeToken.toByteArray(), rtok.toByteArray())) {
                val ack = WireCodec.encodeJsonFrame(MsgType.HELLO_RESUME_ACK, JSONObject().put("ok", true))
                transport.send(existing.cipher.encrypt(ack))
                existing.attachResumedTransport(transport)
                return "resumed"
            }
            transport.send(WireCodec.encodeJsonFrame(MsgType.HELLO_RESUME_ACK, JSONObject().put("ok", false)))
            return "failed"
        }

        if (mtype != MsgType.HELLO) return "failed"
        val hello = WireCodec.decodeJsonPayload(helloRaw)
        val clientId = hello.optString("client_id")
        clientName = hello.optString("device_name", clientId)
        val preset = hello.optString("preset", configStore.defaultPreset)
        val viewOnly = hello.optBoolean("view_only", false)
        val peerPub = Base64.decode(hello.getString("pubkey"), Base64.DEFAULT)
        val fingerprint = cipher.deriveSessionKeys(peerPub, isInitiator = false)

        transport.send(
            WireCodec.encodeJsonFrame(
                MsgType.HELLO_ACK,
                JSONObject()
                    .put("desk_id", configStore.deskId)
                    .put("device_name", configStore.deviceName)
                    .put("pubkey", Base64.encodeToString(cipher.publicBytes, Base64.NO_WRAP))
                    .put("unattended_available", configStore.unattendedEnabled)
                    .put("require_approval", configStore.requireApproval)
                    .put("transport", transport.kind)
            )
        )

        val authRaw = recvRaw(20_000)
        if (WireCodec.decodeType(authRaw) != MsgType.AUTH_RESPONSE) return "failed"
        val pwd = WireCodec.decodeJsonPayload(authRaw).optString("password")

        val approved = when {
            pwd.isNotEmpty() && PasswordAuth.verifyPassword(pwd, configStore.unattendedHash) -> true
            !configStore.requireApproval && !configStore.unattendedEnabled -> true
            else -> {
                val fut = CompletableFuture<Boolean>()
                onApprovalNeeded(IncomingSessionRequest(System.nanoTime().toString(), clientId, clientName, transport.kind, fingerprint, fut))
                try { fut.get(35, TimeUnit.SECONDS) } catch (_: Exception) { false }
            }
        }

        if (!approved) {
            sendRaw(WireCodec.encodeJsonFrame(MsgType.AUTH_RESULT, JSONObject().put("ok", false).put("error", "Declined")))
            return "failed"
        }

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)

        // Wire callbacks BEFORE starting MediaProjection so initial CODEC_CONFIG and IDR frame are never dropped
        ownsProjection = true
        ScreenShareService.claimOwner(sessionId)
        ScreenShareService.onVideoConfigured = { codecStr, w, h, fps, encName ->
            val curDm = currentMetrics()
            enqueue(
                WireCodec.encodeJsonFrame(
                    MsgType.VIDEO_CONFIG,
                    JSONObject()
                        .put("codec", codecStr)
                        .put("encoder_name", encName)
                        .put("capture_backend", "mediaprojection")
                        .put("width", w)
                        .put("height", h)
                        .put("src_width", curDm.widthPixels)
                        .put("src_height", curDm.heightPixels)
                        .put("fps", fps)
                        .put("preset", preset)
                )
            )
        }
        ScreenShareService.onEncodedPacket = { isKey, tsUs, w, h, nal ->
            enqueue(WireCodec.packVideoFrame(isKey, tsUs, w, h, 2000, nal), droppable = !isKey)
        }
        ScreenShareService.onEncodedImageFrame = { jpeg ->
            enqueue(WireCodec.encodeFrame(MsgType.IMAGE_FRAME, jpeg), droppable = true)
        }
        ScreenShareService.onHostStats = { fps, encName, displayPaused ->
            enqueue(
                WireCodec.encodeJsonFrame(
                    MsgType.HOST_STATS,
                    JSONObject()
                        .put("fps", String.format(java.util.Locale.US, "%.1f", fps).toDouble())
                        .put("encoder", encName)
                        .put("capture", "mediaprojection")
                        .put("accessibility_enabled", SwiftDeskAccessibilityService.instance != null)
                        .put("display_paused", displayPaused)
                ),
                droppable = true
            )
        }

        val readyFut = CompletableFuture<Pair<Boolean, String?>>()
        onScreenShareNeeded(preset) { ok, err -> readyFut.complete(ok to err) }
        val (shareOk, shareErr) = try {
            readyFut.get(45, TimeUnit.SECONDS)
        } catch (_: Exception) {
            false to "Timed out waiting for phone screen-share approval (45s)"
        }
        if (!shareOk) {
            ownsProjection = false
            if (ScreenShareService.releaseOwner(sessionId)) {
                ScreenShareService.onVideoConfigured = null
                ScreenShareService.onEncodedPacket = null
                ScreenShareService.onEncodedImageFrame = null
                ScreenShareService.onHostStats = null
            }
            val msg = shareErr ?: "Screen share permission denied or failed to start"
            sendRaw(WireCodec.encodeJsonFrame(MsgType.AUTH_RESULT, JSONObject().put("ok", false).put("error", msg)))
            return "failed"
        }

        sendRaw(
            WireCodec.encodeJsonFrame(
                MsgType.AUTH_RESULT,
                JSONObject()
                    .put("ok", true)
                    .put("session_id", sessionId)
                    .put("resume_token", resumeToken)
                    .put("platform", "android")
                    .put("accessibility_enabled", SwiftDeskAccessibilityService.instance != null)
                    .put("transport", transport.kind)
                    .put("fingerprint", fingerprint)
                    .put(
                        "permissions",
                        JSONObject()
                            .put("allow_input", !viewOnly && configStore.permissions.allowInput)
                            .put("allow_clipboard", configStore.permissions.allowClipboard)
                            .put("allow_audio", false)
                            .put("allow_files", configStore.permissions.allowFiles)
                    )
                    .put(
                        "monitors",
                        JSONArray().put(
                            JSONObject()
                                .put("index", 0)
                                .put("name", "Phone Screen")
                                .put("width", dm.widthPixels)
                                .put("height", dm.heightPixels)
                                .put("is_primary", true)
                        )
                    )
            )
        )

        onHostStatus(true, clientName)
        ScreenShareService.activeService?.let { svc ->
            ScreenShareService.onVideoConfigured?.invoke(svc.latestCodecString, svc.outWidth, svc.outHeight, svc.outFps, svc.activeEncoderName)
            svc.deliverCachedKeyframeIfNeeded()
            svc.requestKeyframe()
        }
        return "started"
    }

    private fun currentMetrics(): DisplayMetrics {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        cachedWidth = dm.widthPixels
        cachedHeight = dm.heightPixels
        lastMetricsMs = System.currentTimeMillis()
        return dm
    }

    private fun refreshCachedDimsIfStale(): Pair<Int, Int> {
        val now = System.currentTimeMillis()
        if (now - lastMetricsMs > 350L) {
            currentMetrics()
        }
        return cachedWidth to cachedHeight
    }

    private fun runSessionWithResume() {
        while (!stopped) {
            val curTr = transport
            paused = false
            var explicitClose = false
            val broken = AtomicBoolean(false)
            val sendThread = Thread({
                while (!stopped && !broken.get()) {
                    try {
                        val f = sendQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                        sendRaw(f)
                    } catch (_: Exception) {
                        broken.set(true)
                        break
                    }
                }
            }, "android-host-send").apply { isDaemon = true; start() }

            try {
                while (!stopped && !broken.get()) {
                    val raw = recvRaw(0)
                    when (WireCodec.decodeType(raw)) {
                        MsgType.PING -> enqueue(WireCodec.encodeFrame(MsgType.PONG, raw.copyOfRange(1, raw.size)))
                        MsgType.FRAME_ACK -> {
                            if (raw.size >= 6) {
                                val (renderedFps, capFps, qDepth, _) = WireCodec.unpackFrameAck(raw)
                                ScreenShareService.activeService?.updateAdaptivePacing(
                                    renderedFps,
                                    capFps,
                                    qDepth,
                                    sendQueue.size
                                )
                            }
                        }
                        MsgType.REQUEST_KEYFRAME -> ScreenShareService.activeService?.requestKeyframe()
                        MsgType.SET_QUALITY -> {
                            val p = WireCodec.decodeJsonPayload(raw).optString("preset", "ultra")
                            ScreenShareService.activeService?.reconfigurePreset(p)
                        }
                        MsgType.TOGGLE_AUDIO -> {
                            enqueue(WireCodec.encodeJsonFrame(MsgType.AUDIO_CONFIG, JSONObject().put("error", "Phone audio streaming unavailable on Android host")))
                        }
                        MsgType.MOUSE_MOVE -> {
                            val (nx, ny) = WireCodec.unpackMouseMove(raw)
                            SwiftDeskAccessibilityService.instance?.updateCursorNormalized(nx, ny, pointerDownTime > 0, clickPulse = false)
                            if (pointerDownTime > 0) {
                                val (dw, dh) = refreshCachedDimsIfStale()
                                val px = nx * dw
                                val py = ny * dh
                                if (gesturePoints.size >= 80) {
                                    gesturePoints.removeAt(1)
                                }
                                gesturePoints.add(px to py)
                            }
                        }
                        MsgType.MOUSE_BUTTON -> {
                            val (btn, down, nx, ny) = WireCodec.unpackMouseButton(raw)
                            val (dw, dh) = refreshCachedDimsIfStale()
                            val px = nx * dw
                            val py = ny * dh
                            SwiftDeskAccessibilityService.instance?.updateCursorNormalized(nx, ny, down, clickPulse = down)
                            if (btn == 1 && !down) {
                                SwiftDeskAccessibilityService.instance?.performNavAction("android_back")
                            } else if (down) {
                                pointerDownTime = System.currentTimeMillis()
                                gesturePoints.clear()
                                gesturePoints.add(px to py)
                            } else if (pointerDownTime > 0) {
                                val dt = System.currentTimeMillis() - pointerDownTime
                                pointerDownTime = 0
                                val start = gesturePoints.firstOrNull() ?: (px to py)
                                val dist = kotlin.math.hypot((px - start.first).toDouble(), (py - start.second).toDouble())
                                if (dist < 30.0) {
                                    if (dt >= 450L) {
                                        SwiftDeskAccessibilityService.instance?.dispatchLongPress(px, py, dt.coerceIn(450L, 1000L))
                                    } else {
                                        SwiftDeskAccessibilityService.instance?.dispatchTap(px, py)
                                    }
                                } else {
                                    gesturePoints.add(px to py)
                                    SwiftDeskAccessibilityService.instance?.dispatchSwipe(gesturePoints.toList(), minOf(160L, dt.coerceIn(50L, 160L)))
                                }
                                gesturePoints.clear()
                            }
                        }
                        MsgType.MOUSE_WHEEL -> {
                            val (_, dy, nx, ny) = WireCodec.unpackMouseWheel(raw)
                            val (dw, dh) = refreshCachedDimsIfStale()
                            val px = nx * dw
                            val py = ny * dh
                            SwiftDeskAccessibilityService.instance?.updateCursorNormalized(nx, ny, pressed = false, clickPulse = false)
                            val shift = (dy * 1.6f).coerceIn(-540f, 540f).let { if (kotlin.math.abs(it) < 150f) (if (dy > 0) 280f else -280f) else it }
                            SwiftDeskAccessibilityService.instance?.dispatchSwipe(
                                listOf(px to py, px to (py + shift).coerceIn(10f, dh - 10f)),
                                75
                            )
                        }
                        MsgType.KEY_EVENT -> {
                            if (raw.size >= 4) {
                                val vk = ((raw[1].toInt() and 0xFF) shl 8) or (raw[2].toInt() and 0xFF)
                                val down = raw[3].toInt() != 0
                                if (down) {
                                    SwiftDeskAccessibilityService.instance?.injectKey(vk)
                                }
                            }
                        }
                        MsgType.TEXT_INPUT -> {
                            val text = WireCodec.decodeJsonPayload(raw).optString("text")
                            if (text.isNotEmpty()) {
                                SwiftDeskAccessibilityService.instance?.injectText(text)
                            }
                        }
                        MsgType.SPECIAL_ACTION -> {
                            val act = WireCodec.decodeJsonPayload(raw).optString("action")
                            if (act == "fallback_image_stream") {
                                ScreenShareService.activeService?.switchToImageStream()
                            } else {
                                SwiftDeskAccessibilityService.instance?.performNavAction(act)
                            }
                        }
                        MsgType.CHAT_MESSAGE -> {
                            val txt = WireCodec.decodeJsonPayload(raw).optString("text")
                            onChat(ChatEntry(clientName, txt, fromSelf = false))
                        }
                        MsgType.FILE_LIST_REQ -> {
                            val j = WireCodec.decodeJsonPayload(raw)
                            val reqId = j.optString("req_id")
                            val dirPath = j.optString("path").ifBlank {
                                Environment.getExternalStorageDirectory().absolutePath
                            }
                            val dir = File(dirPath)
                            val entries = JSONArray()
                            dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))?.take(300)?.forEach { f ->
                                entries.put(
                                    JSONObject()
                                        .put("name", f.name)
                                        .put("path", f.absolutePath)
                                        .put("is_dir", f.isDirectory)
                                        .put("size", if (f.isDirectory) 0 else f.length())
                                )
                            }
                            enqueue(
                                WireCodec.encodeJsonFrame(
                                    MsgType.FILE_LIST_RESP,
                                    JSONObject()
                                        .put("req_id", reqId)
                                        .put("path", dir.absolutePath)
                                        .put("parent", dir.parent ?: "")
                                        .put("quick", JSONArray())
                                        .put("entries", entries)
                                )
                            )
                        }
                        MsgType.FILE_UPLOAD_START -> {
                            val j = WireCodec.decodeJsonPayload(raw)
                            val tid = j.getString("transfer_id")
                            val fname = File(j.getString("filename")).name
                            val dlDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SwiftDesk")
                            dlDir.mkdirs()
                            val dest = File(dlDir, fname)
                            incomingFiles[tid] = dest to FileOutputStream(dest)
                        }
                        MsgType.FILE_CHUNK -> {
                            val (tid, data) = WireCodec.unpackFileChunk(raw)
                            incomingFiles[tid]?.second?.write(data)
                        }
                        MsgType.FILE_DONE -> {
                            val tid = WireCodec.decodeJsonPayload(raw).getString("transfer_id")
                            incomingFiles.remove(tid)?.second?.close()
                        }
                        MsgType.FILE_DOWNLOAD_REQ -> {
                            val j = WireCodec.decodeJsonPayload(raw)
                            val tid = j.getString("transfer_id")
                            val f = File(j.getString("path"))
                            if (f.exists() && f.isFile) {
                                Thread({
                                    enqueue(
                                        WireCodec.encodeJsonFrame(
                                            MsgType.FILE_UPLOAD_START,
                                            JSONObject().put("transfer_id", tid).put("filename", f.name).put("size", f.length())
                                        )
                                    )
                                    val buf = ByteArray(65536)
                                    f.inputStream().use { fis ->
                                        while (!stopped) {
                                            val n = fis.read(buf)
                                            if (n <= 0) break
                                            enqueue(WireCodec.packFileChunk(tid, buf, n))
                                            Thread.sleep(2)
                                        }
                                    }
                                    enqueue(
                                        WireCodec.encodeJsonFrame(
                                            MsgType.FILE_DONE,
                                            JSONObject().put("transfer_id", tid).put("filename", f.name).put("size", f.length())
                                        )
                                    )
                                }, "android-host-sendfile").apply { isDaemon = true; start() }
                            } else {
                                enqueue(
                                    WireCodec.encodeJsonFrame(
                                        MsgType.FILE_ERROR,
                                        JSONObject().put("transfer_id", tid).put("error", "File not found")
                                    )
                                )
                            }
                        }
                        MsgType.SESSION_CLOSE -> {
                            explicitClose = true
                            break
                        }
                    }
                }
            } catch (_: Exception) {
            }

            broken.set(true)
            sendThread.interrupt()
            if (explicitClose || stopped) break

            try { curTr.close() } catch (_: Exception) {}
            if (transport === curTr) {
                // 35-second reconnect grace window (keeps ScreenShareService alive!)
                paused = true
                resumeSignal = CompletableFuture()
                onHostStatus(true, "$clientName (Reconnecting...)")
                val resumed = try { resumeSignal.get(35, TimeUnit.SECONDS) } catch (_: Exception) { false }
                if (!resumed || stopped) break
            }

            paused = false
            sendQueue.clear()
            ScreenShareService.activeService?.let { svc ->
                ScreenShareService.onVideoConfigured?.invoke(svc.latestCodecString, svc.outWidth, svc.outHeight, svc.outFps, svc.activeEncoderName)
                svc.deliverCachedKeyframeIfNeeded()
                svc.requestKeyframe()
            }
        }
    }

    fun sendChat(text: String) {
        enqueue(WireCodec.encodeJsonFrame(MsgType.CHAT_MESSAGE, JSONObject().put("text", text)))
        onChat(ChatEntry(configStore.deviceName, text, fromSelf = true))
    }

    fun close() {
        if (stopped) return
        stopped = true
        paused = false
        resumeSignal.complete(false)
        val wasOwner = ownsProjection && ScreenShareService.releaseOwner(sessionId)
        if (wasOwner) {
            SwiftDeskAccessibilityService.instance?.hideCursor()
            ScreenShareService.onEncodedPacket = null
            ScreenShareService.onEncodedImageFrame = null
            ScreenShareService.onVideoConfigured = null
            ScreenShareService.onHostStats = null
            ScreenShareService.activeService?.stopProjection()
            try { sendRaw(WireCodec.encodeFrame(MsgType.SESSION_CLOSE)) } catch (_: Exception) {}
        }
        incomingFiles.values.forEach { try { it.second.close() } catch (_: Exception) {} }
        incomingFiles.clear()
        try { transport.close() } catch (_: Exception) {}
        if (wasOwner) {
            onHostStatus(false, "")
        }
    }
}
