package com.swiftdesk.app.network

import com.swiftdesk.app.data.AppConfigStore
import com.swiftdesk.app.data.NearbyDesk
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class OkHttpWsTransport(
    override val kind: String,
    private val client: OkHttpClient,
    url: String
) : TransportChannel {
    private val recvQueue = LinkedBlockingQueue<ByteArray>(512)
    private val openLatch = CompletableFuture<Boolean>()
    @Volatile
    private var closed = false
    private val ws: WebSocket

    init {
        val req = Request.Builder().url(url).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                openLatch.complete(true)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                recvQueue.offer(bytes.toByteArray())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                recvQueue.offer(text.toByteArray(Charsets.UTF_8))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!openLatch.isDone) openLatch.completeExceptionally(t)
                closed = true
                recvQueue.offer(ByteArray(0))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed = true
                recvQueue.offer(ByteArray(0))
            }
        })
    }

    fun awaitOpen(timeoutMs: Long = 3500): Boolean {
        return try {
            openLatch.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            close()
            false
        }
    }

    override fun send(data: ByteArray) {
        if (closed) throw IllegalStateException("WebSocket closed")
        if (!ws.send(data.toByteString(0, data.size))) {
            throw IllegalStateException("WebSocket send failed")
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
        try { ws.close(1000, "bye") } catch (_: Exception) {}
        recvQueue.offer(ByteArray(0))
    }
}

object NetUtils {
    fun getLocalLanIps(): List<String> {
        val ips = mutableListOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        val s = a.hostAddress ?: continue
                        if (!s.startsWith("169.254.") && s !in ips) ips.add(s)
                    }
                }
            }
        } catch (_: Exception) {}
        return ips.ifEmpty { listOf("127.0.0.1") }
    }

    fun getPublicIpv6s(): List<String> {
        val ips = mutableListOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet6Address && !a.isLoopbackAddress && !a.isLinkLocalAddress && !a.isSiteLocalAddress) {
                        val raw = (a.hostAddress ?: continue).substringBefore("%")
                        if (!raw.lowercase().startsWith("fc") && !raw.lowercase().startsWith("fd") && raw !in ips) {
                            ips.add(raw)
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return ips.take(4)
    }

    fun stunProbe(sock: DatagramSocket, timeoutMs: Int = 550): Pair<String, Int>? {
        val prevTimeout = sock.soTimeout
        sock.soTimeout = timeoutMs
        try {
            val tid = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val magic = 0x2112A442
            val req = ByteBuffer.allocate(20).putShort(1).putShort(0).putInt(magic).put(tid).array()
            val servers = listOf("stun.l.google.com" to 19302, "stun.cloudflare.com" to 3478)
            val rxBuf = ByteArray(1024)
            for ((host, port) in servers) {
                try {
                    val addr = InetAddress.getByName(host)
                    sock.send(DatagramPacket(req, req.size, addr, port))
                    val pkt = DatagramPacket(rxBuf, rxBuf.size)
                    sock.receive(pkt)
                    if (pkt.length < 20) continue
                    val bb = ByteBuffer.wrap(pkt.data, 0, pkt.length)
                    var pos = 20
                    while (pos + 4 <= pkt.length) {
                        val aType = bb.getShort(pos).toInt() and 0xFFFF
                        val aLen = bb.getShort(pos + 2).toInt() and 0xFFFF
                        pos += 4
                        if (pos + aLen > pkt.length) break
                        if (aType == 0x0020 && aLen >= 8 && pkt.data[pos + 1].toInt() == 1) {
                            val xPort = (bb.getShort(pos + 2).toInt() and 0xFFFF) xor (magic ushr 16)
                            val xIp = bb.getInt(pos + 4) xor magic
                            val ipBytes = ByteBuffer.allocate(4).putInt(xIp).array()
                            return InetAddress.getByAddress(ipBytes).hostAddress!! to xPort
                        }
                        if (aType == 0x0001 && aLen >= 8 && pkt.data[pos + 1].toInt() == 1) {
                            val mPort = bb.getShort(pos + 2).toInt() and 0xFFFF
                            val ipBytes = pkt.data.copyOfRange(pos + 4, pos + 8)
                            return InetAddress.getByAddress(ipBytes).hostAddress!! to mPort
                        }
                        pos += (aLen + 3) and 3.inv()
                    }
                } catch (_: Exception) {}
            }
        } finally {
            sock.soTimeout = prevTimeout
        }
        return null
    }
}

class NetworkManager(
    private val deskId: String,
    private val deviceName: String,
    private val onIncomingTransport: (TransportChannel) -> Unit,
    private val onNearbyChanged: (List<NearbyDesk>) -> Unit,
    private val onRelayStatus: (Boolean, String) -> Unit
) {
    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(4, TimeUnit.SECONDS)
        .build()

    private val lanClient = OkHttpClient.Builder()
        .connectTimeout(650, TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(4, TimeUnit.SECONDS)
        .build()

    private val ipv6Client = OkHttpClient.Builder()
        .connectTimeout(1100, TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(4, TimeUnit.SECONDS)
        .build()

    private val sigHttp = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private val peerServer = DirectPeerServer(19820, onIncomingTransport)
    private val nearby = ConcurrentHashMap<String, NearbyDesk>()
    private val pendingOffers = ConcurrentHashMap<String, CompletableFuture<JSONObject>>()
    private val globalSig = GlobalSignalingClient(
        myDeskId = deskId,
        client = sigHttp,
        onSignal = { msg -> handleSignalMessage(msg) },
        onStatus = { ok ->
            globalConnected = ok
            onRelayStatus(relayConnected || ok, relayUrl)
        }
    )

    @Volatile
    private var running = false
    @Volatile
    var relayUrl: String = ""
        private set
    @Volatile
    var relayConnected: Boolean = false
        private set
    @Volatile
    var globalConnected: Boolean = false
        private set
    private var relayWs: WebSocket? = null
    private val handledSignalIds = LinkedHashSet<String>()
    var boundPort: Int = 19820
        private set

    fun start(initialRelayUrl: String) {
        relayUrl = initialRelayUrl
        running = true
        boundPort = peerServer.start()
        startLanDiscovery()
        startRelayLoop()
        globalSig.start()
    }

    fun setRelayUrl(url: String) {
        val clean = url.trim().trimEnd('/')
        if (clean != relayUrl.trim().trimEnd('/')) {
            relayUrl = clean
            relayConnected = false
            val old = relayWs
            relayWs = null
            try { old?.close(1000, "reconfigure") } catch (_: Exception) {}
        }
    }

    fun stop() {
        running = false
        globalSig.stop()
        peerServer.stop()
        try { relayWs?.close(1000, "stop") } catch (_: Exception) {}
    }

    private fun startLanDiscovery() {
        Thread({
            val sock = try { DatagramSocket().apply { broadcast = true } } catch (_: Exception) { return@Thread }
            while (running) {
                try {
                    val ips = NetUtils.getLocalLanIps()
                    val json = JSONObject()
                        .put("app", "SwiftDesk")
                        .put("desk_id", deskId)
                        .put("device_name", deviceName)
                        .put("port", boundPort)
                        .put("ip", ips.first())
                        .toString()
                        .toByteArray(Charsets.UTF_8)
                    sock.send(DatagramPacket(json, json.size, InetAddress.getByName("255.255.255.255"), 19821))
                } catch (_: Exception) {}
                try { Thread.sleep(2300) } catch (_: Exception) {}
            }
            sock.close()
        }, "android-lan-bcast").apply { isDaemon = true; start() }

        Thread({
            val sock = try {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(java.net.InetSocketAddress("0.0.0.0", 19821))
                    soTimeout = 1200
                }
            } catch (_: Exception) { return@Thread }
            val buf = ByteArray(2048)
            while (running) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val info = JSONObject(String(pkt.data, 0, pkt.length, Charsets.UTF_8))
                    if (info.optString("app") != "SwiftDesk") continue
                    val did = info.optString("desk_id").trim()
                    if (did.isEmpty() || did == deskId) continue
                    val ip = pkt.address.hostAddress ?: info.optString("ip")
                    nearby[did] = NearbyDesk(
                        deskId = did,
                        deviceName = info.optString("device_name", did),
                        ip = ip,
                        port = info.optInt("port", 19820),
                        lastSeenMs = System.currentTimeMillis()
                    )
                    emitNearby()
                } catch (_: Exception) {
                    val now = System.currentTimeMillis()
                    if (nearby.entries.removeIf { now - it.value.lastSeenMs > 9500 }) {
                        emitNearby()
                    }
                }
            }
            sock.close()
        }, "android-lan-listen").apply { isDaemon = true; start() }
    }

    private fun emitNearby() {
        onNearbyChanged(nearby.values.sortedBy { it.deviceName.lowercase() })
    }

    private fun startRelayLoop() {
        Thread({
            while (running) {
                val base = relayUrl.trim().trimEnd('/')
                if (base.isEmpty()) {
                    relayConnected = false
                    onRelayStatus(globalConnected, "Global Internet + LAN Ready")
                    try { Thread.sleep(2500) } catch (_: Exception) {}
                    continue
                }
                val done = CompletableFuture<Unit>()
                val req = Request.Builder().url("$base/signal/$deskId").build()
                relayWs = okHttp.newWebSocket(req, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val reg = JSONObject()
                            .put("type", "register")
                            .put("desk_id", deskId)
                            .put("device_name", deviceName)
                            .put("lan_ips", JSONArray(NetUtils.getLocalLanIps()))
                            .put("public_ipv6s", JSONArray(NetUtils.getPublicIpv6s()))
                            .put("listen_port", boundPort)
                        webSocket.send(reg.toString())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val msg = JSONObject(text)
                        handleSignalMessage(msg)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        relayConnected = false
                        onRelayStatus(globalConnected, t.message ?: "Relay disconnected")
                        done.complete(Unit)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        relayConnected = false
                        onRelayStatus(globalConnected, "Relay closed")
                        done.complete(Unit)
                    }
                })
                try { done.get() } catch (_: Exception) {}
                if (relayUrl.trim().trimEnd('/') != base) continue
                try { Thread.sleep(2000) } catch (_: Exception) {}
            }
        }, "android-relay-signal").apply { isDaemon = true; start() }
    }

    private fun handleSignalMessage(msg: JSONObject) {
        when (msg.optString("type")) {
            "registered" -> {
                relayConnected = true
                onRelayStatus(true, relayUrl)
            }
            "incoming_signal", "global_connect" -> prepareHostPaths(msg)
            "signal_offer" -> pendingOffers.remove(msg.optString("host_id"))?.complete(msg)
            "connect_error" -> {
                if (!globalConnected) {
                    val err = msg.optString("error", "Relay error")
                    pendingOffers.values.forEach { it.completeExceptionally(IllegalStateException(err)) }
                    pendingOffers.clear()
                }
            }
        }
    }

    private fun prepareHostPaths(msg: JSONObject) {
        val sid = msg.optString("session_id")
        if (sid.isNotEmpty()) {
            synchronized(handledSignalIds) {
                if (handledSignalIds.contains(sid)) return
                handledSignalIds.add(sid)
                if (handledSignalIds.size > 64) {
                    val it = handledSignalIds.iterator()
                    if (it.hasNext()) { it.next(); it.remove() }
                }
            }
        }
        Thread({
            val sessionId = msg.getString("session_id")
            val token = msg.getString("token")
            val isGlobal = msg.optString("type") == "global_connect"
            val clientStun = msg.optJSONArray("client_stun") ?: msg.optJSONArray("stun_addr")
            var udpSock: DatagramSocket? = null
            var hostStun: JSONArray? = null
            if (clientStun != null && clientStun.length() >= 2) {
                udpSock = DatagramSocket()
                val res = NetUtils.stunProbe(udpSock, 550)
                if (res != null) {
                    hostStun = JSONArray().put(res.first).put(res.second)
                } else {
                    udpSock.close()
                    udpSock = null
                }
            }

            val clientRelay = msg.optString("client_relay_wss").trim().trimEnd('/')
            val chosenRelay = clientRelay.ifEmpty { relayUrl.trim().trimEnd('/') }

            val offer = JSONObject()
                .put("type", "signal_offer")
                .put("session_id", sessionId)
                .put("token", token)
                .put("host_id", deskId)
                .put("device_name", deviceName)
                .put("lan_ips", JSONArray(NetUtils.getLocalLanIps()))
                .put("public_ipv6s", JSONArray(NetUtils.getPublicIpv6s()))
                .put("listen_port", boundPort)
                .put("stun_addr", hostStun)
                .put("host_relay_wss", chosenRelay)

            if (!isGlobal && relayConnected) {
                relayWs?.send(offer.toString())
            } else if (isGlobal) {
                val cid = msg.optString("client_id")
                if (cid.isNotEmpty()) globalSig.postSignal(cid, offer)
            }

            if (udpSock != null && clientStun != null) {
                Thread({
                    val tunnel = P2PUdpTunnel.performHolePunch(
                        udpSock,
                        clientStun.getString(0),
                        clientStun.getInt(1),
                        1200
                    )
                    if (tunnel != null) onIncomingTransport(tunnel) else udpSock.close()
                }, "host-udp-punch").apply { isDaemon = true; start() }
            }
            if (chosenRelay.isNotEmpty()) {
                Thread({
                    val tr = OkHttpWsTransport("relay", okHttp, "$chosenRelay/tunnel/$sessionId/host?token=$token")
                    if (tr.awaitOpen(7000)) onIncomingTransport(tr)
                }, "host-relay-attach").apply { isDaemon = true; start() }
            }
        }, "prepare-host").apply { isDaemon = true; start() }
    }

    fun connectToTarget(rawTarget: String, onRelayAutoConfigured: ((String) -> Unit)? = null): TransportChannel {
        val (inviteRelay, parsedTarget) = AppConfigStore.parseInternetInvite(rawTarget)
        if (inviteRelay != null) {
            setRelayUrl(inviteRelay)
            onRelayAutoConfigured?.invoke(inviteRelay)
            val deadline = System.currentTimeMillis() + 7000
            while (System.currentTimeMillis() < deadline && !relayConnected) {
                Thread.sleep(100)
            }
        }
        val target = parsedTarget
        val clean = target.trim().replace(" ", "").replace("-", "")

        // Direct IP[:port] or [IPv6]:port
        if (!(clean.length == 9 && clean.all { it.isDigit() })) {
            var host = target.trim()
            var port = 19820
            if (host.startsWith("[") && host.contains("]:")) {
                val idx = host.lastIndexOf(":")
                val p = host.substring(idx + 1).toIntOrNull()
                if (p != null) {
                    host = host.substring(0, idx)
                    port = p
                }
            } else if (host.count { it == ':' } == 1) {
                val idx = host.lastIndexOf(":")
                val p = host.substring(idx + 1).toIntOrNull()
                if (p != null) {
                    host = host.substring(0, idx)
                    port = p
                }
            }
            val tr = OkHttpWsTransport("direct_lan", okHttp, "ws://$host:$port/peer")
            if (!tr.awaitOpen(5000)) throw IllegalStateException("Cannot reach $host:$port")
            return tr
        }

        if (!relayConnected && !globalConnected) {
            throw IllegalStateException("No internet or relay signal. Check data/Wi-Fi or enter LAN IP.")
        }

        val udpSock = DatagramSocket()
        val clientStun = NetUtils.stunProbe(udpSock, 500)
        val fut = CompletableFuture<JSONObject>()
        pendingOffers[clean] = fut
        val sessionId = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
        val token = java.util.UUID.randomUUID().toString().replace("-", "") + System.nanoTime().toString(16)

        if (relayConnected && relayWs != null) {
            relayWs?.send(
                JSONObject()
                    .put("type", "connect_request")
                    .put("request_id", sessionId)
                    .put("session_id", sessionId)
                    .put("token", token)
                    .put("target_id", clean)
                    .put("device_name", deviceName)
                    .put("lan_ips", JSONArray(NetUtils.getLocalLanIps()))
                    .put("public_ipv6s", JSONArray(NetUtils.getPublicIpv6s()))
                    .put("stun_addr", clientStun?.let { JSONArray().put(it.first).put(it.second) })
                    .toString()
            )
        }
        if (globalConnected && inviteRelay == null) {
            globalSig.postSignal(
                clean,
                JSONObject()
                    .put("type", "global_connect")
                    .put("session_id", sessionId)
                    .put("token", token)
                    .put("client_id", deskId)
                    .put("device_name", deviceName)
                    .put("lan_ips", JSONArray(NetUtils.getLocalLanIps()))
                    .put("public_ipv6s", JSONArray(NetUtils.getPublicIpv6s()))
                    .put("stun_addr", clientStun?.let { JSONArray().put(it.first).put(it.second) })
                    .put("client_relay_wss", relayUrl.trim().trimEnd('/'))
            )
        }

        val offer = try {
            fut.get(7500, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            pendingOffers.remove(clean)
            udpSock.close()
            throw IllegalStateException(e.cause?.message ?: "Desk $clean is offline or unreachable")
        }

        val offerSid = offer.optString("session_id", sessionId)
        val offerTok = offer.optString("token", token)
        val hostPort = offer.optInt("host_port", 0).takeIf { it > 0 } ?: offer.optInt("listen_port", 19820)
        val hostLanIps = offer.optJSONArray("host_lan_ips") ?: offer.optJSONArray("lan_ips")
        val hostIpv6s = offer.optJSONArray("host_ipv6s") ?: offer.optJSONArray("public_ipv6s")
        val hostStun = offer.optJSONArray("host_stun") ?: offer.optJSONArray("stun_addr")
        val hostRelay = offer.optString("host_relay_wss").trim().trimEnd('/')

        // Tier 1: Direct LAN IPv4 (never try 127.0.0.1 for remote Desk!)
        if (hostLanIps != null) {
            for (i in 0 until hostLanIps.length()) {
                val ip = hostLanIps.getString(i)
                if (ip == "127.0.0.1" && clean != deskId) continue
                val tr = OkHttpWsTransport("direct_lan", lanClient, "ws://$ip:$hostPort/peer")
                if (tr.awaitOpen(650)) {
                    udpSock.close()
                    return tr
                }
            }
        }

        // Tier 2: Direct Public IPv6 (cross-internet mobile <-> mobile / laptop!)
        if (hostIpv6s != null) {
            for (i in 0 until hostIpv6s.length()) {
                val v6 = hostIpv6s.getString(i)
                val tr = OkHttpWsTransport("direct_ipv6", ipv6Client, "ws://[$v6]:$hostPort/peer")
                if (tr.awaitOpen(1100)) {
                    udpSock.close()
                    return tr
                }
            }
        }

        // Tier 3: Direct Internet STUN P2P UDP Hole Punch
        if (clientStun != null && hostStun != null && hostStun.length() >= 2) {
            val tunnel = P2PUdpTunnel.performHolePunch(udpSock, hostStun.getString(0), hostStun.getInt(1), 1100)
            if (tunnel != null) return tunnel
        }
        udpSock.close()

        // Tier 4: Encrypted Relay Tunnel Fallback
        val relayBase = hostRelay.ifEmpty { relayUrl.trim().trimEnd('/') }
        if (relayBase.isEmpty()) {
            throw IllegalStateException("P2P blocked by strict carrier NAT and no Relay Hub active.")
        }
        val relayTr = OkHttpWsTransport("relay", okHttp, "$relayBase/tunnel/$offerSid/client?token=$offerTok")
        if (!relayTr.awaitOpen(7000)) throw IllegalStateException("Relay tunnel timed out")
        return relayTr
    }
}
