"""Dual-stack LAN/IPv6 discovery, STUN UDP hole punching, Global Signaling, and 4-tier connect."""

from __future__ import annotations

import asyncio
import contextlib
import json
import os
import secrets
import socket
import struct
import threading
import time
from dataclasses import dataclass
from typing import Any, Awaitable, Callable

import websockets
from websockets.asyncio.client import connect as ws_connect
from websockets.asyncio.server import serve as ws_serve

from .global_signaling import GlobalSignalingClient, post_global_signal

STUN_SERVERS = [
    ("stun.l.google.com", 19302),
    ("stun1.l.google.com", 19302),
    ("stun.cloudflare.com", 3478),
]


def get_local_lan_ips() -> list[str]:
    """Return non-loopback IPv4 LAN addresses for direct connection racing."""
    ips: list[str] = []
    try:
        hostname = socket.gethostname()
        for info in socket.getaddrinfo(hostname, None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and not ip.startswith("169.254.") and ip not in ips:
                ips.append(ip)
    except Exception:
        pass
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(0.2)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        if not ip.startswith("127.") and ip not in ips:
            ips.insert(0, ip)
    except Exception:
        pass
    return ips or ["127.0.0.1"]


def get_public_ipv6s() -> list[str]:
    """Return global unicast IPv6 addresses (enables direct cellular/fiber P2P)."""
    ips: list[str] = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET6):
            ip = info[4][0].split("%")[0]
            if ip == "::1" or ip.lower().startswith("fe80:") or ip.lower().startswith("fc") or ip.lower().startswith("fd"):
                continue
            if ip not in ips:
                ips.append(ip)
    except Exception:
        pass
    return ips[:4]


def stun_probe(sock: socket.socket | None = None, timeout: float = 0.8) -> tuple[str, int] | None:
    """Query public IP:port mapped to a UDP socket via RFC 5389 STUN."""
    own_sock = sock is None
    if sock is None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.bind(("0.0.0.0", 0))
    prev_timeout = sock.gettimeout()
    sock.settimeout(timeout)
    try:
        tid = os.urandom(12)
        magic = 0x2112A442
        req = struct.pack(">HHI12s", 0x0001, 0, magic, tid)
        for host, port in STUN_SERVERS:
            try:
                sock.sendto(req, (host, port))
                data, _ = sock.recvfrom(2048)
                if len(data) < 20 or data[8:20] != tid:
                    continue
                pos = 20
                while pos + 4 <= len(data):
                    attr_type, attr_len = struct.unpack(">HH", data[pos : pos + 4])
                    pos += 4
                    val = data[pos : pos + attr_len]
                    pos += (attr_len + 3) & ~3
                    if attr_type == 0x0020 and len(val) >= 8 and val[1] == 0x01:
                        xport = struct.unpack(">H", val[2:4])[0] ^ (magic >> 16)
                        xip_int = struct.unpack(">I", val[4:8])[0] ^ magic
                        ip_str = socket.inet_ntoa(struct.pack(">I", xip_int))
                        return ip_str, xport
                    if attr_type == 0x0001 and len(val) >= 8 and val[1] == 0x01:
                        mport = struct.unpack(">H", val[2:4])[0]
                        ip_str = socket.inet_ntoa(val[4:8])
                        return ip_str, mport
            except Exception:
                continue
        return None
    finally:
        sock.settimeout(prev_timeout)
        if own_sock:
            sock.close()


def _set_tcp_nodelay(ws_obj: Any) -> None:
    try:
        transport = getattr(ws_obj, "transport", None)
        if transport is not None:
            sock = transport.get_extra_info("socket")
            if sock is not None:
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    except Exception:
        pass


class TransportChannel:
    """Unified async binary frame transport (Direct LAN/IPv6 WS, P2P UDP, or Encrypted Relay WS)."""

    def __init__(self, kind: str) -> None:
        self.kind = kind  # "direct_lan" | "direct_ipv6" | "p2p_udp" | "relay"

    async def send(self, data: bytes) -> None:
        raise NotImplementedError

    async def recv(self) -> bytes:
        raise NotImplementedError

    async def close(self) -> None:
        raise NotImplementedError


class WebSocketTransport(TransportChannel):
    """WebSocket transport with TCP_NODELAY enabled."""

    def __init__(self, ws: Any, kind: str) -> None:
        super().__init__(kind)
        self.ws = ws
        _set_tcp_nodelay(ws)

    async def send(self, data: bytes) -> None:
        await self.ws.send(data)

    async def recv(self) -> bytes:
        msg = await self.ws.recv()
        if isinstance(msg, str):
            return msg.encode("utf-8")
        return bytes(msg)

    async def close(self) -> None:
        with contextlib.suppress(Exception):
            await self.ws.close()


class P2PUdpTunnel(TransportChannel):
    """Lightweight chunked UDP P2P transport over a hole-punched UDP socket."""

    _HDR = struct.Struct(">2sBIHH")
    _MAX_CHUNK = 1150

    def __init__(self, sock: socket.socket, peer_addr: tuple[str, int]) -> None:
        super().__init__("p2p_udp")
        self.sock = sock
        self.sock.setblocking(False)
        self.peer_addr = peer_addr
        self._msg_seq = 1
        self._recv_queue: asyncio.Queue[bytes] = asyncio.Queue(maxsize=512)
        self._reassembly: dict[int, tuple[float, int, dict[int, bytes]]] = {}
        self._closed = False
        self._last_rx = time.monotonic()
        self._reader_task: asyncio.Task[None] | None = None
        self._keepalive_task: asyncio.Task[None] | None = None
        self._loop = asyncio.get_running_loop()

    def start(self) -> None:
        self._reader_task = asyncio.create_task(self._read_loop())
        self._keepalive_task = asyncio.create_task(self._keepalive_loop())

    async def _keepalive_loop(self) -> None:
        try:
            while not self._closed:
                await asyncio.sleep(2.5)
                if time.monotonic() - self._last_rx > 10.0:
                    # Dead peer detection within 10s so session resume kicks in quickly
                    self._closed = True
                    with contextlib.suppress(asyncio.QueueFull):
                        self._recv_queue.put_nowait(b"")
                    break
                pkt = self._HDR.pack(b"SD", 0, 0, 0, 1)
                with contextlib.suppress(Exception):
                    self.sock.sendto(pkt, self.peer_addr)
        except asyncio.CancelledError:
            pass

    async def _read_loop(self) -> None:
        try:
            while not self._closed:
                data, addr = await self._loop.sock_recvfrom(self.sock, 2048)
                if addr[0] != self.peer_addr[0]:
                    continue
                if addr[1] != self.peer_addr[1]:
                    self.peer_addr = addr
                if len(data) < self._HDR.size:
                    continue
                magic, kind, msg_id, idx, total = self._HDR.unpack_from(data, 0)
                if magic != b"SD":
                    continue
                self._last_rx = time.monotonic()
                if kind in (0, 1):
                    if kind == 0:
                        ack = self._HDR.pack(b"SD", 1, 0, 0, 1)
                        with contextlib.suppress(Exception):
                            self.sock.sendto(ack, self.peer_addr)
                    continue
                if kind == 2:
                    chunk = data[self._HDR.size :]
                    if total == 1:
                        if not self._recv_queue.full():
                            await self._recv_queue.put(chunk)
                        continue
                    now = time.monotonic()
                    entry = self._reassembly.get(msg_id)
                    if entry is None:
                        entry = (now, total, {})
                        self._reassembly[msg_id] = entry
                    entry[2][idx] = chunk
                    if len(entry[2]) == total:
                        self._reassembly.pop(msg_id, None)
                        assembled = b"".join(entry[2][i] for i in range(total))
                        if not self._recv_queue.full():
                            await self._recv_queue.put(assembled)
                    if len(self._reassembly) > 32:
                        stale = [k for k, (ts, _, _) in self._reassembly.items() if now - ts > 0.25]
                        for k in stale:
                            self._reassembly.pop(k, None)
        except asyncio.CancelledError:
            pass
        except Exception:
            self._closed = True
            with contextlib.suppress(asyncio.QueueFull):
                self._recv_queue.put_nowait(b"")

    async def send(self, data: bytes) -> None:
        if self._closed:
            raise ConnectionError("UDP tunnel closed")
        msg_id = self._msg_seq
        self._msg_seq = (self._msg_seq + 1) & 0xFFFFFFFF
        total = max(1, (len(data) + self._MAX_CHUNK - 1) // self._MAX_CHUNK)
        for idx in range(total):
            start = idx * self._MAX_CHUNK
            part = data[start : start + self._MAX_CHUNK]
            pkt = self._HDR.pack(b"SD", 2, msg_id, idx, total) + part
            await self._loop.sock_sendto(self.sock, pkt, self.peer_addr)

    async def recv(self) -> bytes:
        if self._closed and self._recv_queue.empty():
            raise ConnectionError("UDP tunnel closed")
        item = await self._recv_queue.get()
        if not item and self._closed:
            raise ConnectionError("UDP tunnel closed")
        return item

    async def close(self) -> None:
        self._closed = True
        for t in (self._reader_task, self._keepalive_task):
            if t:
                t.cancel()
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await t
        with contextlib.suppress(Exception):
            self.sock.close()


async def perform_udp_hole_punch(
    sock: socket.socket,
    peer_ip: str,
    peer_port: int,
    timeout: float = 1.0,
) -> P2PUdpTunnel | None:
    """Attempt simultaneous UDP hole punching toward peer's STUN endpoint."""
    loop = asyncio.get_running_loop()
    sock.setblocking(False)
    punch_pkt = P2PUdpTunnel._HDR.pack(b"SD", 0, 0, 0, 1)
    ack_pkt = P2PUdpTunnel._HDR.pack(b"SD", 1, 0, 0, 1)
    deadline = time.monotonic() + timeout
    got_peer = False

    async def sender() -> None:
        while time.monotonic() < deadline and not got_peer:
            with contextlib.suppress(Exception):
                await loop.sock_sendto(sock, punch_pkt, (peer_ip, peer_port))
            await asyncio.sleep(0.05)

    send_task = asyncio.create_task(sender())
    try:
        while time.monotonic() < deadline:
            rem = max(0.02, deadline - time.monotonic())
            try:
                data, addr = await asyncio.wait_for(loop.sock_recvfrom(sock, 512), timeout=rem)
            except asyncio.TimeoutError:
                break
            if len(data) >= P2PUdpTunnel._HDR.size and data[:2] == b"SD":
                kind = data[2]
                if kind in (0, 1):
                    got_peer = True
                    with contextlib.suppress(Exception):
                        await loop.sock_sendto(sock, ack_pkt, addr)
                    tunnel = P2PUdpTunnel(sock, addr)
                    tunnel.start()
                    return tunnel
        return None
    finally:
        send_task.cancel()
        with contextlib.suppress(asyncio.CancelledError, Exception):
            await send_task


@dataclass
class NearbyDesk:
    desk_id: str
    device_name: str
    ip: str
    port: int
    last_seen: float


class LanDiscoveryService:
    """Zero-config UDP broadcast discovery for SwiftDesk peers on the same Wi-Fi/LAN."""

    def __init__(self, desk_id: str, device_name: str, listen_port: int, discovery_port: int = 19821) -> None:
        self.desk_id = desk_id
        self.device_name = device_name
        self.listen_port = listen_port
        self.discovery_port = discovery_port
        self.nearby: dict[str, NearbyDesk] = {}
        self._stop = threading.Event()
        self._threads: list[threading.Thread] = []
        self._on_change: Callable[[list[NearbyDesk]], None] | None = None

    def start(self, on_change: Callable[[list[NearbyDesk]], None] | None = None) -> None:
        self._on_change = on_change
        self._stop.clear()
        t_bcast = threading.Thread(target=self._broadcast_loop, daemon=True, name="lan-bcast")
        t_listen = threading.Thread(target=self._listen_loop, daemon=True, name="lan-listen")
        self._threads = [t_bcast, t_listen]
        t_bcast.start()
        t_listen.start()

    def stop(self) -> None:
        self._stop.set()

    def get_nearby(self) -> list[NearbyDesk]:
        now = time.time()
        stale = [k for k, v in self.nearby.items() if now - v.last_seen > 9.0]
        for k in stale:
            self.nearby.pop(k, None)
        return sorted(self.nearby.values(), key=lambda x: x.device_name.lower())

    def _broadcast_loop(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        try:
            while not self._stop.is_set():
                ips = get_local_lan_ips()
                payload = json.dumps(
                    {
                        "app": "SwiftDesk",
                        "desk_id": self.desk_id,
                        "device_name": self.device_name,
                        "port": self.listen_port,
                        "ip": ips[0],
                    }
                ).encode("utf-8")
                with contextlib.suppress(Exception):
                    sock.sendto(payload, ("255.255.255.255", self.discovery_port))
                with contextlib.suppress(Exception):
                    sock.sendto(payload, ("127.0.0.1", self.discovery_port))
                self._stop.wait(2.2)
        finally:
            sock.close()

    def _listen_loop(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.bind(("0.0.0.0", self.discovery_port))
        except Exception:
            sock.close()
            return
        sock.settimeout(1.0)
        try:
            while not self._stop.is_set():
                try:
                    data, addr = sock.recvfrom(2048)
                except socket.timeout:
                    before = len(self.nearby)
                    items = self.get_nearby()
                    if len(items) != before and self._on_change:
                        self._on_change(items)
                    continue
                except Exception:
                    continue
                try:
                    info = json.loads(data.decode("utf-8"))
                    if info.get("app") != "SwiftDesk":
                        continue
                    did = str(info.get("desk_id", "")).strip()
                    if not did or did == self.desk_id:
                        continue
                    ip = str(addr[0] if addr[0] != "0.0.0.0" else info.get("ip", addr[0]))
                    if ip == "127.0.0.1" and info.get("ip"):
                        ip = "127.0.0.1"
                    self.nearby[did] = NearbyDesk(
                        desk_id=did,
                        device_name=str(info.get("device_name", did)),
                        ip=ip,
                        port=int(info.get("port", 19820)),
                        last_seen=time.time(),
                    )
                    if self._on_change:
                        self._on_change(self.get_nearby())
                except Exception:
                    continue
        finally:
            sock.close()


class NetworkNode:
    """Dual-stack Listener + Relay + Encrypted Global Signaling + 4-Tier P2P Racing."""

    def __init__(
        self,
        desk_id: str,
        device_name: str,
        preferred_port: int,
        relay_url: str,
        on_incoming_transport: Callable[[TransportChannel], Awaitable[None]],
        on_relay_status: Callable[[bool, str], None] | None = None,
        enable_global_signaling: bool = True,
    ) -> None:
        self.desk_id = desk_id
        self.device_name = device_name
        self.preferred_port = preferred_port
        self.bound_port = preferred_port
        self.relay_url = relay_url
        self.public_relay_wss: str = ""
        self.on_incoming_transport = on_incoming_transport
        self.on_relay_status = on_relay_status
        self.enable_global_signaling = enable_global_signaling

        self._ws_server: Any = None
        self._relay_ws: Any = None
        self._relay_task: asyncio.Task[None] | None = None
        self._global_sig: GlobalSignalingClient | None = None
        self._pending_offers: dict[str, asyncio.Future[dict[str, Any]]] = {}
        self._stop = False
        self.relay_connected = False
        self.global_connected = False
        self.stun_addr: tuple[str, int] | None = None

    async def start(self) -> int:
        """Start dual-stack (IPv6+IPv4) direct WS server, relay client, and global signaling."""
        port = self.preferred_port
        so_exclusive = getattr(socket, "SO_EXCLUSIVEADDRUSE", None)
        for attempt in range(25):
            candidate = port + attempt
            # Probe IPv4 port availability explicitly (Windows allows :: bind even if 0.0.0.0 is busy)
            probe4 = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            try:
                if so_exclusive is not None:
                    probe4.setsockopt(socket.SOL_SOCKET, so_exclusive, 1)
                probe4.bind(("0.0.0.0", candidate))
            except OSError:
                continue
            finally:
                probe4.close()

            sock = None
            try:
                sock = socket.socket(socket.AF_INET6, socket.SOCK_STREAM)
                sock.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 0)
                if so_exclusive is not None:
                    sock.setsockopt(socket.SOL_SOCKET, so_exclusive, 1)
                sock.bind(("::", candidate))
                sock.listen(128)
                self._ws_server = await ws_serve(
                    self._handle_direct_peer,
                    sock=sock,
                    max_size=32 * 1024 * 1024,
                    ping_interval=4,
                    ping_timeout=8,
                )
                self.bound_port = candidate
                break
            except OSError:
                if sock is not None:
                    with contextlib.suppress(Exception):
                        sock.close()
                try:
                    self._ws_server = await ws_serve(
                        self._handle_direct_peer,
                        "0.0.0.0",
                        candidate,
                        max_size=32 * 1024 * 1024,
                        ping_interval=4,
                        ping_timeout=8,
                    )
                    self.bound_port = candidate
                    break
                except OSError:
                    continue

        if self._ws_server is None:
            self._ws_server = await ws_serve(
                self._handle_direct_peer,
                "0.0.0.0",
                0,
                max_size=32 * 1024 * 1024,
                ping_interval=4,
                ping_timeout=8,
            )
            self.bound_port = self._ws_server.sockets[0].getsockname()[1]

        self._relay_task = asyncio.create_task(self._relay_loop())
        if self.enable_global_signaling:
            self._global_sig = GlobalSignalingClient(
                my_desk_id=self.desk_id,
                on_signal=self._handle_global_signal,
                on_status=self._on_global_sig_status,
            )
            self._global_sig.start()
        return self.bound_port

    def _on_global_sig_status(self, ok: bool) -> None:
        self.global_connected = ok
        if self.on_relay_status:
            self.on_relay_status(self.relay_connected or ok, self.relay_url)

    async def stop(self) -> None:
        self._stop = True
        if self._global_sig:
            await self._global_sig.stop()
        if self._relay_task:
            self._relay_task.cancel()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await self._relay_task
        if self._relay_ws:
            with contextlib.suppress(Exception):
                await self._relay_ws.close()
        if self._ws_server:
            self._ws_server.close()
            with contextlib.suppress(asyncio.CancelledError, Exception):
                await self._ws_server.wait_closed()

    def set_relay_url(self, url: str) -> None:
        clean = (url or "").strip().rstrip("/")
        if clean != self.relay_url.strip().rstrip("/"):
            self.relay_url = clean
            self.relay_connected = False
            if self._relay_ws:
                old = self._relay_ws
                self._relay_ws = None
                asyncio.create_task(old.close())

    def set_public_relay_wss(self, wss_url: str) -> None:
        self.public_relay_wss = wss_url.strip().rstrip("/")

    async def _handle_direct_peer(self, ws: Any) -> None:
        transport = WebSocketTransport(ws, "direct_lan")
        await self.on_incoming_transport(transport)

    async def _relay_loop(self) -> None:
        while not self._stop:
            url = (self.relay_url or "").strip().rstrip("/")
            if not url:
                self.relay_connected = False
                if self.on_relay_status:
                    self.on_relay_status(self.global_connected, "Relay disabled")
                await asyncio.sleep(3.0)
                continue
            signal_url = f"{url}/signal/{self.desk_id}"
            try:
                async with ws_connect(signal_url, open_timeout=10.0, ping_interval=6, ping_timeout=10) as ws:
                    self._relay_ws = ws
                    await ws.send(
                        json.dumps(
                            {
                                "type": "register",
                                "desk_id": self.desk_id,
                                "device_name": self.device_name,
                                "lan_ips": get_local_lan_ips(),
                                "public_ipv6s": get_public_ipv6s(),
                                "listen_port": self.bound_port,
                                "stun_addr": list(self.stun_addr) if self.stun_addr else None,
                            }
                        )
                    )
                    async for raw in ws:
                        msg = json.loads(raw)
                        if msg.get("type") == "registered":
                            self.relay_connected = True
                            if self.on_relay_status:
                                self.on_relay_status(True, url)
                        else:
                            await self._handle_signal_message(msg)
            except asyncio.CancelledError:
                break
            except Exception as exc:
                self.relay_connected = False
                self._relay_ws = None
                if self.on_relay_status:
                    self.on_relay_status(self.global_connected, str(exc))
                if self.relay_url.strip().rstrip("/") != url:
                    continue
                try:
                    await asyncio.sleep(2.0)
                except asyncio.CancelledError:
                    break

    async def _handle_global_signal(self, msg: dict[str, Any]) -> None:
        await self._handle_signal_message(msg)

    async def _handle_signal_message(self, msg: dict[str, Any]) -> None:
        mtype = msg.get("type")
        if mtype in ("incoming_signal", "global_connect"):
            asyncio.create_task(self._prepare_host_paths(msg))
        elif mtype == "signal_offer":
            fut = self._pending_offers.pop(msg.get("host_id", ""), None)
            if fut and not fut.done():
                fut.set_result(msg)
        elif mtype == "connect_error":
            # Only reject immediately if global signaling isn't connected; otherwise wait for global offer
            if not self.global_connected:
                for key, fut in list(self._pending_offers.items()):
                    if not fut.done():
                        fut.set_exception(ConnectionError(msg.get("error", "Desk offline")))
                        self._pending_offers.pop(key, None)

    async def _prepare_host_paths(self, msg: dict[str, Any]) -> None:
        session_id = str(msg["session_id"])
        token = str(msg["token"])
        is_global = msg.get("type") == "global_connect"

        udp_sock: socket.socket | None = None
        host_stun: list[Any] | None = None
        client_stun = msg.get("client_stun") or msg.get("stun_addr")
        if client_stun:
            udp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            udp_sock.bind(("0.0.0.0", 0))
            loop = asyncio.get_running_loop()
            stun_res = await loop.run_in_executor(None, stun_probe, udp_sock, 0.7)
            if stun_res:
                host_stun = [stun_res[0], stun_res[1]]
            else:
                udp_sock.close()
                udp_sock = None

        # Choose relay hub if either host or client has a publicly reachable wss:// relay
        host_relay = self.public_relay_wss or (
            self.relay_url if self.relay_url.startswith("wss://") or ("127.0.0.1" not in self.relay_url and "localhost" not in self.relay_url) else ""
        )
        client_relay = str(msg.get("client_relay_wss", "")).strip().rstrip("/")
        chosen_relay = host_relay or client_relay

        offer = {
            "type": "signal_offer",
            "session_id": session_id,
            "token": token,
            "host_id": self.desk_id,
            "device_name": self.device_name,
            "lan_ips": get_local_lan_ips(),
            "public_ipv6s": get_public_ipv6s(),
            "listen_port": self.bound_port,
            "stun_addr": host_stun,
            "host_relay_wss": chosen_relay,
        }

        if not is_global and self._relay_ws and self.relay_connected:
            with contextlib.suppress(Exception):
                await self._relay_ws.send(json.dumps(offer))
        elif is_global:
            client_id = str(msg.get("client_id", ""))
            if client_id:
                with contextlib.suppress(Exception):
                    await post_global_signal(client_id, offer)

        async def wait_udp() -> None:
            if not (udp_sock and client_stun):
                return
            tunnel = await perform_udp_hole_punch(udp_sock, client_stun[0], int(client_stun[1]), timeout=1.2)
            if tunnel:
                await self.on_incoming_transport(tunnel)
            else:
                with contextlib.suppress(Exception):
                    udp_sock.close()

        async def attach_relay() -> None:
            if chosen_relay and chosen_relay == self.public_relay_wss and self.relay_url:
                # Attach locally to our own relay hub at 0.2ms instead of hair-pinning through Pinggy!
                local_base = self.relay_url.strip().rstrip("/")
                turl = f"{local_base}/tunnel/{session_id}/host?token={token}"
            else:
                relay_base = chosen_relay or self.relay_url.strip().rstrip("/")
                if not relay_base:
                    return
                turl = f"{relay_base}/tunnel/{session_id}/host?token={token}"
            try:
                rws = await ws_connect(turl, open_timeout=8.0, max_size=32 * 1024 * 1024, ping_interval=4, ping_timeout=8)
                await self.on_incoming_transport(WebSocketTransport(rws, "relay"))
            except Exception:
                pass

        if udp_sock and client_stun:
            asyncio.create_task(wait_udp())
        asyncio.create_task(attach_relay())

    async def connect_to_target(self, target: str) -> TransportChannel:
        """Connect to a direct IP[:port], a 9-digit Desk ID, or a 'swiftdesk://wss://...|id' invite."""
        from .internet_tunnel import parse_internet_invite

        invite_relay, parsed_target = parse_internet_invite(target)
        if invite_relay:
            self.set_relay_url(invite_relay)
            deadline = time.monotonic() + 7.0
            while time.monotonic() < deadline and not self.relay_connected:
                await asyncio.sleep(0.1)
            target = parsed_target

        clean = target.strip().replace(" ", "").replace("-", "")

        # Direct IP[:port] or [IPv6]:port
        if not (clean.isdigit() and len(clean) == 9):
            host = target.strip()
            port = 19820
            if host.startswith("[") and "]:" in host:
                h_part, p_part = host.rsplit(":", 1)
                if p_part.isdigit():
                    host, port = h_part, int(p_part)
            elif ":" in host and host.count(":") == 1:
                h_part, p_part = host.rsplit(":", 1)
                if p_part.isdigit():
                    host, port = h_part, int(p_part)
            ws = await ws_connect(
                f"ws://{host}:{port}/peer",
                open_timeout=5.0,
                max_size=32 * 1024 * 1024,
                ping_interval=4,
                ping_timeout=8,
            )
            return WebSocketTransport(ws, "direct_lan")

        if not self.relay_connected and not self.global_connected:
            raise ConnectionError("Not connected to network. Check internet or enter a direct LAN IP.")

        udp_sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        udp_sock.bind(("0.0.0.0", 0))
        loop = asyncio.get_running_loop()
        client_stun = await loop.run_in_executor(None, stun_probe, udp_sock, 0.5)

        fut: asyncio.Future[dict[str, Any]] = loop.create_future()
        self._pending_offers[clean] = fut
        session_id = secrets.token_urlsafe(12)
        token = secrets.token_urlsafe(24)

        my_relay_wss = self.public_relay_wss or (
            self.relay_url if self.relay_url.startswith("wss://") or ("127.0.0.1" not in self.relay_url and "localhost" not in self.relay_url) else ""
        )

        # Send signaling over BOTH configured Relay (if connected) AND encrypted Global Signaling!
        if self._relay_ws and self.relay_connected:
            with contextlib.suppress(Exception):
                await self._relay_ws.send(
                    json.dumps(
                        {
                            "type": "connect_request",
                            "request_id": session_id,
                            "session_id": session_id,
                            "token": token,
                            "target_id": clean,
                            "device_name": self.device_name,
                            "lan_ips": get_local_lan_ips(),
                            "public_ipv6s": get_public_ipv6s(),
                            "stun_addr": list(client_stun) if client_stun else None,
                        }
                    )
                )

        if self.enable_global_signaling and not invite_relay:
            async def _safe_post() -> None:
                with contextlib.suppress(Exception):
                    await post_global_signal(
                        clean,
                        {
                            "type": "global_connect",
                            "session_id": session_id,
                            "token": token,
                            "client_id": self.desk_id,
                            "device_name": self.device_name,
                            "lan_ips": get_local_lan_ips(),
                            "public_ipv6s": get_public_ipv6s(),
                            "stun_addr": list(client_stun) if client_stun else None,
                            "client_relay_wss": my_relay_wss,
                        },
                    )

            asyncio.create_task(_safe_post())

        try:
            offer = await asyncio.wait_for(fut, timeout=7.5)
        except asyncio.TimeoutError:
            self._pending_offers.pop(clean, None)
            udp_sock.close()
            raise ConnectionError(f"Desk {clean} did not respond (offline or unreachable).")
        except Exception:
            self._pending_offers.pop(clean, None)
            udp_sock.close()
            raise

        offer_sid = str(offer.get("session_id", session_id))
        offer_tok = str(offer.get("token", token))
        host_port = int(offer.get("host_port") or offer.get("listen_port") or 19820)
        host_lan_ips = list(offer.get("host_lan_ips") or offer.get("lan_ips") or [])
        host_ipv6s = list(offer.get("host_ipv6s") or offer.get("public_ipv6s") or [])
        host_stun = offer.get("host_stun") or offer.get("stun_addr")
        host_relay = str(offer.get("host_relay_wss", "")).strip().rstrip("/")

        # Only probe 127.0.0.1 if explicitly connecting to our own Desk ID!
        lan_candidates = list(host_lan_ips)
        if clean == self.desk_id and "127.0.0.1" not in lan_candidates:
            lan_candidates.append("127.0.0.1")

        # Tier 1: Direct LAN IPv4 WebSocket
        for ip in lan_candidates:
            if ip == "127.0.0.1" and clean != self.desk_id:
                continue
            try:
                ws = await ws_connect(
                    f"ws://{ip}:{host_port}/peer",
                    open_timeout=0.5,
                    max_size=32 * 1024 * 1024,
                    ping_interval=4,
                    ping_timeout=8,
                )
                udp_sock.close()
                return WebSocketTransport(ws, "direct_lan")
            except Exception:
                continue

        # Tier 2: Direct Public IPv6 WebSocket (cross-internet zero-relay!)
        for v6 in host_ipv6s:
            try:
                ws = await ws_connect(
                    f"ws://[{v6}]:{host_port}/peer",
                    open_timeout=0.9,
                    max_size=32 * 1024 * 1024,
                    ping_interval=4,
                    ping_timeout=8,
                )
                udp_sock.close()
                return WebSocketTransport(ws, "direct_ipv6")
            except Exception:
                continue

        # Tier 3: Direct Internet P2P UDP Hole Punch
        if client_stun and host_stun:
            tunnel = await perform_udp_hole_punch(udp_sock, host_stun[0], int(host_stun[1]), timeout=1.0)
            if tunnel:
                return tunnel
        udp_sock.close()

        # Tier 4: Encrypted Relay Tunnel Fallback
        relay_base = host_relay or my_relay_wss or self.relay_url.strip().rstrip("/")
        if not relay_base:
            raise ConnectionError("P2P blocked by strict carrier NAT and no Relay Hub is active.")
        turl = f"{relay_base}/tunnel/{offer_sid}/client?token={offer_tok}"
        rws = await ws_connect(turl, open_timeout=8.0, max_size=32 * 1024 * 1024, ping_interval=4, ping_timeout=8)
        return WebSocketTransport(rws, "relay")
