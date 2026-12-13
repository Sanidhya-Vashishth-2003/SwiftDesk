package com.swiftdesk.app.network

import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * E2EE encrypted global signaling over HTTPS/WSS (port 443) matching Python global_signaling.py.
 */
object GlobalSignalingCrypto {
    fun topicForDesk(deskId: String): String {
        val clean = deskId.filter { !it.isWhitespace() && it != '-' }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest("SwiftDesk-Sig-v1:$clean".toByteArray(Charsets.UTF_8))
        val hex = hash.joinToString("") { "%02x".format(it) }.take(24)
        return "sd_sig_$hex"
    }

    private fun keyForDesk(deskId: String): SecretKeySpec {
        val clean = deskId.filter { !it.isWhitespace() && it != '-' }
        val keyBytes = MessageDigest.getInstance("SHA-256")
            .digest("SwiftDesk-SigKey-v1:$clean".toByteArray(Charsets.UTF_8))
        return SecretKeySpec(keyBytes, "AES")
    }

    fun encryptSignal(targetDeskId: String, payload: JSONObject): String {
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val pt = payload.toString().toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyForDesk(targetDeskId), GCMParameterSpec(128, nonce))
        val ct = cipher.doFinal(pt)
        val combined = ByteArray(12 + ct.size)
        System.arraycopy(nonce, 0, combined, 0, 12)
        System.arraycopy(ct, 0, combined, 12, ct.size)
        return Base64.encodeToString(combined, Base64.URL_SAFE or Base64.NO_WRAP)
    }

    fun decryptSignal(myDeskId: String, encoded: String): JSONObject? {
        return try {
            val raw = Base64.decode(encoded.trim(), Base64.URL_SAFE)
            if (raw.size < 28) return null
            val nonce = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keyForDesk(myDeskId), GCMParameterSpec(128, nonce))
            val pt = cipher.doFinal(ct)
            JSONObject(String(pt, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }
}

class GlobalSignalingClient(
    private val myDeskId: String,
    private val client: OkHttpClient,
    private val onSignal: (JSONObject) -> Unit,
    private val onStatus: (Boolean) -> Unit
) {
    @Volatile
    private var running = false
    @Volatile
    var connected = false
        private set
    private var ws: WebSocket? = null
    private val seenIds = Collections.synchronizedSet(HashSet<String>())

    fun start() {
        running = true
        val topic = GlobalSignalingCrypto.topicForDesk(myDeskId)
        val wsUrl = "wss://ntfy.sh/$topic/ws"
        Thread({
            while (running) {
                val latch = java.util.concurrent.CountDownLatch(1)
                val req = Request.Builder().url(wsUrl).build()
                ws = client.newWebSocket(req, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        connected = true
                        onStatus(true)
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        try {
                            val env = JSONObject(text)
                            if (env.optString("event") != "message") return
                            val mid = env.optString("id")
                            if (mid.isNotEmpty() && !seenIds.add(mid)) return
                            if (seenIds.size > 200) seenIds.clear()
                            val ts = env.optLong("time", 0)
                            if (ts > 0 && (System.currentTimeMillis() / 1000L - ts) > 25L) return
                            val decoded = GlobalSignalingCrypto.decryptSignal(myDeskId, env.optString("message"))
                            if (decoded != null) onSignal(decoded)
                        } catch (_: Exception) {
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        connected = false
                        onStatus(false)
                        latch.countDown()
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        connected = false
                        onStatus(false)
                        latch.countDown()
                    }
                })
                try { latch.await() } catch (_: Exception) {}
                if (running) try { Thread.sleep(1500) } catch (_: Exception) {}
            }
        }, "android-global-sig").apply { isDaemon = true; start() }
    }

    fun postSignal(targetDeskId: String, payload: JSONObject) {
        Thread({
            try {
                val topic = GlobalSignalingCrypto.topicForDesk(targetDeskId)
                val enc = GlobalSignalingCrypto.encryptSignal(targetDeskId, payload)
                val req = Request.Builder()
                    .url("https://ntfy.sh/$topic")
                    .post(enc.toRequestBody("text/plain".toMediaType()))
                    .header("User-Agent", "SwiftDesk/1.0")
                    .build()
                client.newCall(req).execute().use { }
            } catch (_: Exception) {
            }
        }, "android-global-post").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        try { ws?.close(1000, "stop") } catch (_: Exception) {}
    }
}
