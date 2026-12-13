package com.swiftdesk.app.network

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import android.util.Base64

interface TransportChannel {
    val kind: String
    fun send(data: ByteArray)
    fun recv(timeoutMs: Long = 0): ByteArray?
    fun close()
}

/**
 * Minimal RFC 6455 binary WebSocket peer connection over an accepted Socket (TCP_NODELAY=true).
 */
class ServerSocketWsTransport(private val socket: Socket) : TransportChannel {
    override val kind: String = "direct_lan"
    private val inStream = DataInputStream(BufferedInputStream(socket.getInputStream(), 65536))
    private val outStream: OutputStream = BufferedOutputStream(socket.getOutputStream(), 65536)
    private val writeLock = Any()
    @Volatile
    private var closed = false

    init {
        socket.tcpNoDelay = true
        runCatching { socket.sendBufferSize = 524288 }
    }

    fun performHandshake(): Boolean {
        val reqLines = mutableListOf<String>()
        val sb = StringBuilder()
        while (true) {
            val b = inStream.read()
            if (b == -1) return false
            sb.append(b.toChar())
            if (sb.endsWith("\r\n\r\n")) break
            if (sb.length > 16384) return false
        }
        val headers = sb.toString().split("\r\n")
        var key: String? = null
        for (line in headers) {
            if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                key = line.substringAfter(":").trim()
                break
            }
        }
        if (key.isNullOrEmpty()) return false
        val acceptRaw = MessageDigest.getInstance("SHA-1")
            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.UTF_8))
        val accept = Base64.encodeToString(acceptRaw, Base64.NO_WRAP)
        val resp = (
            "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n\r\n"
            ).toByteArray(Charsets.UTF_8)
        synchronized(writeLock) {
            outStream.write(resp)
            outStream.flush()
        }
        return true
    }

    override fun send(data: ByteArray) {
        if (closed) throw IllegalStateException("Closed")
        sendWsFrame(0x82, data)
    }

    private fun sendWsFrame(firstByte: Int, payload: ByteArray) {
        synchronized(writeLock) {
            if (closed) return
            val len = payload.size
            val hdr = ByteArray(10)
            var hLen = 2
            hdr[0] = firstByte.toByte()
            when {
                len <= 125 -> hdr[1] = len.toByte()
                len <= 65535 -> {
                    hdr[1] = 126.toByte()
                    hdr[2] = ((len ushr 8) and 0xFF).toByte()
                    hdr[3] = (len and 0xFF).toByte()
                    hLen = 4
                }
                else -> {
                    hdr[1] = 127.toByte()
                    val l = len.toLong()
                    for (i in 0 until 8) {
                        hdr[2 + i] = ((l ushr (56 - i * 8)) and 0xFFL).toByte()
                    }
                    hLen = 10
                }
            }
            outStream.write(hdr, 0, hLen)
            outStream.write(payload)
            outStream.flush()
        }
    }

    override fun recv(timeoutMs: Long): ByteArray? {
        if (closed) return null
        if (timeoutMs > 0) socket.soTimeout = timeoutMs.toInt() else socket.soTimeout = 0
        while (!closed) {
            val b1 = inStream.readUnsignedByte()
            val b2 = inStream.readUnsignedByte()
            val opcode = b1 and 0x0F
            val masked = (b2 and 0x80) != 0
            var len = (b2 and 0x7F).toLong()
            if (len == 126L) {
                len = inStream.readUnsignedShort().toLong()
            } else if (len == 127L) {
                len = inStream.readLong()
            }
            if (len < 0 || len > 32 * 1024 * 1024) throw IllegalStateException("Oversize frame")
            val maskKey = if (masked) ByteArray(4).also { inStream.readFully(it) } else null
            val payload = ByteArray(len.toInt())
            inStream.readFully(payload)
            if (maskKey != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                }
            }
            when (opcode) {
                0x8 -> { close(); return null }
                0x9 -> sendWsFrame(0x8A, payload) // Pong
                0xA -> continue
                0x1, 0x2 -> return payload
                else -> continue
            }
        }
        return null
    }

    override fun close() {
        if (closed) return
        closed = true
        try { socket.close() } catch (_: Exception) {}
    }
}

/**
 * Listens for direct LAN WebSocket connections on port 19820+ so laptops can connect directly.
 */
class DirectPeerServer(
    private val preferredPort: Int = 19820,
    private val onClient: (TransportChannel) -> Unit
) {
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var running = false
    var boundPort: Int = preferredPort
        private set

    fun start(): Int {
        var ss: ServerSocket? = null
        for (offset in 0..20) {
            try {
                ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", preferredPort + offset))
                }
                boundPort = preferredPort + offset
                break
            } catch (_: Exception) {
            }
        }
        if (ss == null) {
            ss = ServerSocket(0)
            boundPort = ss.localPort
        }
        serverSocket = ss
        running = true
        Thread({
            while (running) {
                try {
                    val sock = ss.accept()
                    Thread({
                        val tr = ServerSocketWsTransport(sock)
                        try {
                            if (tr.performHandshake()) {
                                onClient(tr)
                            } else {
                                tr.close()
                            }
                        } catch (_: Exception) {
                            tr.close()
                        }
                    }, "peer-ws-conn").apply { isDaemon = true; start() }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }, "peer-ws-accept").apply { isDaemon = true; start() }
        return boundPort
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
    }
}
