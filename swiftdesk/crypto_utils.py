"""End-to-end encryption (X25519 + HKDF-SHA256 + AES-256-GCM) and password hashing."""

from __future__ import annotations

import base64
import hashlib
import hmac
import os
import struct
import threading

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import x25519
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF


def hash_password(password: str) -> str:
    """Hash an unattended access password with random salt + PBKDF2-HMAC-SHA256."""
    salt = os.urandom(16)
    dk = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, 200_000)
    return base64.b64encode(salt + dk).decode("ascii")


def verify_password(password: str, stored_b64: str) -> bool:
    """Verify an unattended access password in constant time."""
    if not stored_b64 or not password:
        return False
    try:
        raw = base64.b64decode(stored_b64.encode("ascii"))
        if len(raw) != 48:
            return False
        salt, expected = raw[:16], raw[16:]
        actual = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, 200_000)
        return hmac.compare_digest(actual, expected)
    except Exception:
        return False


class E2EECipher:
    """X25519 ephemeral key exchange + AES-256-GCM bidirectional session cipher."""

    def __init__(self) -> None:
        self._private = x25519.X25519PrivateKey.generate()
        self.public_bytes = self._private.public_key().public_bytes(
            encoding=serialization.Encoding.Raw,
            format=serialization.PublicFormat.Raw,
        )
        self._send_aes: AESGCM | None = None
        self._recv_aes: AESGCM | None = None
        self._send_prefix = b""
        self._recv_prefix = b""
        self._send_counter = 0
        self._lock = threading.Lock()
        self.fingerprint = ""

    def derive_session_keys(self, peer_public_bytes: bytes, is_initiator: bool) -> str:
        """Derive directional AES-256-GCM keys and a human-verifiable session fingerprint."""
        peer_pub = x25519.X25519PublicKey.from_public_bytes(peer_public_bytes)
        shared_secret = self._private.exchange(peer_pub)
        salt = b"SwiftDesk-E2EE-v1"
        material = HKDF(
            algorithm=hashes.SHA256(),
            length=72,  # 32B init key + 32B resp key + 4B init prefix + 4B resp prefix
            salt=salt,
            info=b"session-keys",
        ).derive(shared_secret)

        k_init, k_resp = material[:32], material[32:64]
        p_init, p_resp = material[64:68], material[68:72]

        if is_initiator:
            self._send_aes = AESGCM(k_init)
            self._recv_aes = AESGCM(k_resp)
            self._send_prefix = p_init
            self._recv_prefix = p_resp
        else:
            self._send_aes = AESGCM(k_resp)
            self._recv_aes = AESGCM(k_init)
            self._send_prefix = p_resp
            self._recv_prefix = p_init

        fp_hash = hashlib.sha256(shared_secret + b"fingerprint").hexdigest()[:8].upper()
        self.fingerprint = f"{fp_hash[:4]}-{fp_hash[4:]}"
        return self.fingerprint

    @property
    def active(self) -> bool:
        return self._send_aes is not None and self._recv_aes is not None

    def encrypt(self, plaintext: bytes) -> bytes:
        if self._send_aes is None:
            return plaintext
        with self._lock:
            seq = self._send_counter
            self._send_counter += 1
        nonce = self._send_prefix + struct.pack(">Q", seq)
        ct = self._send_aes.encrypt(nonce, plaintext, None)
        return struct.pack(">Q", seq) + ct

    def decrypt(self, packet: bytes) -> bytes:
        if self._recv_aes is None:
            return packet
        seq = struct.unpack(">Q", packet[:8])[0]
        nonce = self._recv_prefix + struct.pack(">Q", seq)
        return self._recv_aes.decrypt(nonce, packet[8:], None)
