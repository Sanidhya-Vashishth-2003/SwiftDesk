package com.swiftdesk.app.network

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Chunked UDP hole-punching tunnel compatible with Python P2PUdpTunnel ('SD' header).
 */
class P2PUdpTunnel(
    private val sock: DatagramSocket,
    private var peerIp: InetAddress,
    private var peerPort: Int
) : TransportChannel {
    override val kind: String = "p2p_udp"

    private val msgSeq = AtomicInteger(1)
    private val recvQueue = LinkedBlockingQueue<ByteArray>(512)
    private val reassembly = ConcurrentHashMap<Int, Triple<Long, Int, ConcurrentHashMap<Int, ByteArray>>>()
    @Volatile
    private var lastRxMs = System.currentTimeMillis()
    @Volatile
    private var closed = false

    fun start() {
        sock.soTimeout = 0
        Thread({
            val buf = ByteArray(2048)
            val pkt = DatagramPacket(buf, buf.size)
            while (!closed) {
                try {
                    sock.receive(pkt)
                    if (pkt.address == peerIp) peerPort = pkt.port else continue
                    if (pkt.length < 11) continue
                    val bb = ByteBuffer.wrap(pkt.data, 0, pkt.length).order(ByteOrder.BIG_ENDIAN)
                    if (bb.get() != 'S'.code.toByte() || bb.get() != 'D'.code.toByte()) continue
                    val kind = bb.get().toInt() and 0xFF
                    val msgId = bb.int
                    val idx = bb.short.toInt() and 0xFFFF
                    val total = bb.short.toInt() and 0xFFFF
                    lastRxMs = System.currentTimeMillis()
                    if (kind == 0) {
                        sendControl(1)
                        continue
                    } else if (kind == 1) {
                        continue
                    } else if (kind == 2) {
                        val chunk = pkt.data.copyOfRange(11, pkt.length)
                        if (total == 1) {
                            recvQueue.offer(chunk)
                            continue
                        }
                        val now = System.currentTimeMillis()
                        val entry = reassembly.getOrPut(msgId) {
                            Triple(now, total, ConcurrentHashMap())
                        }
                        entry.third[idx] = chunk
                        if (entry.third.size == total) {
                            reassembly.remove(msgId)
                            val totalBytes = (0 until total).sumOf { entry.third[it]?.size ?: 0 }
                            val out = ByteArray(totalBytes)
                            var pos = 0
                            for (i in 0 until total) {
                                val c = entry.third[i] ?: break
                                System.arraycopy(c, 0, out, pos, c.size)
                                pos += c.size
                            }
                            recvQueue.offer(out)
                        }
                        if (reassembly.size > 32) {
                            reassembly.entries.removeIf { now - it.value.first > 300 }
                        }
                    }
                } catch (_: Exception) {
                    if (closed) break
                }
            }
        }, "udp-p2p-recv").apply { isDaemon = true; start() }

        Thread({
            while (!closed) {
                try {
                    Thread.sleep(2500)
                    if (System.currentTimeMillis() - lastRxMs > 10_000) {
                        closed = true
                        recvQueue.offer(ByteArray(0))
                        break
                    }
                    sendControl(0)
                } catch (_: Exception) {
                }
            }
        }, "udp-p2p-keepalive").apply { isDaemon = true; start() }
    }

    private fun sendControl(kind: Int) {
        val pkt = ByteBuffer.allocate(11).order(ByteOrder.BIG_ENDIAN)
            .put('S'.code.toByte()).put('D'.code.toByte())
            .put(kind.toByte()).putInt(0).putShort(0).putShort(1).array()
        try {
            sock.send(DatagramPacket(pkt, pkt.size, peerIp, peerPort))
        } catch (_: Exception) {
        }
    }

    override fun send(data: ByteArray) {
        if (closed) throw IllegalStateException("UDP tunnel closed")
        val id = msgSeq.getAndIncrement()
        val maxChunk = 1150
        val total = maxOf(1, (data.size + maxChunk - 1) / maxChunk)
        for (idx in 0 until total) {
            val start = idx * maxChunk
            val end = minOf(data.size, start + maxChunk)
            val partLen = end - start
            val bb = ByteBuffer.allocate(11 + partLen).order(ByteOrder.BIG_ENDIAN)
                .put('S'.code.toByte()).put('D'.code.toByte())
                .put(2.toByte()).putInt(id).putShort(idx.toShort()).putShort(total.toShort())
                .put(data, start, partLen)
            val bytes = bb.array()
            sock.send(DatagramPacket(bytes, bytes.size, peerIp, peerPort))
        }
    }

    override fun recv(timeoutMs: Long): ByteArray? {
        if (closed && recvQueue.isEmpty()) return null
        val item = if (timeoutMs > 0) recvQueue.poll(timeoutMs, TimeUnit.MILLISECONDS) else recvQueue.take()
        if (item == null || item.isEmpty()) return null
        return item
    }

    override fun close() {
        closed = true
        try { sock.close() } catch (_: Exception) {}
    }

    companion object {
        fun performHolePunch(sock: DatagramSocket, ipStr: String, port: Int, timeoutMs: Long = 850): P2PUdpTunnel? {
            return try {
                val targetIp = InetAddress.getByName(ipStr)
                val punch = ByteBuffer.allocate(11).order(ByteOrder.BIG_ENDIAN)
                    .put('S'.code.toByte()).put('D'.code.toByte()).put(0).putInt(0).putShort(0).putShort(1).array()
                val ack = ByteBuffer.allocate(11).order(ByteOrder.BIG_ENDIAN)
                    .put('S'.code.toByte()).put('D'.code.toByte()).put(1).putInt(0).putShort(0).putShort(1).array()
                val deadline = System.currentTimeMillis() + timeoutMs
                sock.soTimeout = 100
                val buf = ByteArray(512)
                while (System.currentTimeMillis() < deadline) {
                    try {
                        sock.send(DatagramPacket(punch, punch.size, targetIp, port))
                        val rx = DatagramPacket(buf, buf.size)
                        sock.receive(rx)
                        if (rx.length >= 11 && rx.data[0] == 'S'.code.toByte() && rx.data[1] == 'D'.code.toByte()) {
                            sock.send(DatagramPacket(ack, ack.size, rx.address, rx.port))
                            return P2PUdpTunnel(sock, rx.address, rx.port).also { it.start() }
                        }
                    } catch (_: Exception) {
                    }
                }
                null
            } catch (_: Exception) {
                null
            }
        }
    }
}
