package com.swiftdesk.app.crypto

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure RFC 7748 X25519 + HKDF-SHA256 + AES-256-GCM matching Python cryptography byte-for-byte.
 */
object X25519 {
    private val P = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val A24 = BigInteger.valueOf(121665)
    private val BASE_U = ByteArray(32).apply { this[0] = 9 }

    fun generatePrivateKey(): ByteArray {
        val k = ByteArray(32)
        SecureRandom().nextBytes(k)
        clampScalar(k)
        return k
    }

    fun publicFromPrivate(privateKey: ByteArray): ByteArray = scalarMult(privateKey, BASE_U)

    fun scalarMult(scalar: ByteArray, uBytes: ByteArray): ByteArray {
        val k = scalar.copyOf(32)
        clampScalar(k)
        val uArr = uBytes.copyOf(32)
        uArr[31] = (uArr[31].toInt() and 0x7F).toByte()

        val x1 = decodeLittleEndian(uArr).mod(P)
        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0

        for (t in 254 downTo 0) {
            val byteIdx = t ushr 3
            val bitIdx = t and 7
            val kt = (k[byteIdx].toInt() ushr bitIdx) and 1
            swap = swap xor kt
            if (swap != 0) {
                val tx = x2; x2 = x3; x3 = tx
                val tz = z2; z2 = z3; z3 = tz
            }
            swap = kt

            val a = x2.add(z2).mod(P)
            val aa = a.multiply(a).mod(P)
            val b = x2.subtract(z2).mod(P)
            val bb = b.multiply(b).mod(P)
            val e = aa.subtract(bb).mod(P)
            val c = x3.add(z3).mod(P)
            val d = x3.subtract(z3).mod(P)
            val da = d.multiply(a).mod(P)
            val cb = c.multiply(b).mod(P)

            val daPlusCb = da.add(cb).mod(P)
            val daMinusCb = da.subtract(cb).mod(P)
            x3 = daPlusCb.multiply(daPlusCb).mod(P)
            z3 = x1.multiply(daMinusCb.multiply(daMinusCb).mod(P)).mod(P)
            x2 = aa.multiply(bb).mod(P)
            z2 = e.multiply(aa.add(A24.multiply(e).mod(P)).mod(P)).mod(P)
        }
        if (swap != 0) {
            val tx = x2; x2 = x3; x3 = tx
            val tz = z2; z2 = z3; z3 = tz
        }
        val res = x2.multiply(z2.modPow(P.subtract(BigInteger.TWO), P)).mod(P)
        return encodeLittleEndian(res)
    }

    private fun clampScalar(k: ByteArray) {
        k[0] = (k[0].toInt() and 248).toByte()
        k[31] = (k[31].toInt() and 127).toByte()
        k[31] = (k[31].toInt() or 64).toByte()
    }

    private fun decodeLittleEndian(bytes: ByteArray): BigInteger {
        val be = ByteArray(bytes.size + 1)
        for (i in bytes.indices) {
            be[bytes.size - i] = bytes[i]
        }
        return BigInteger(1, be)
    }

    private fun encodeLittleEndian(v: BigInteger): ByteArray {
        val out = ByteArray(32)
        val be = v.toByteArray()
        for (i in 0 until 32) {
            val beIdx = be.size - 1 - i
            out[i] = if (beIdx >= 0) be[beIdx] else 0
        }
        return out
    }
}

object PasswordAuth {
    fun hashPassword(password: String): String {
        val salt = ByteArray(16)
        SecureRandom().nextBytes(salt)
        val dk = pbkdf2(password, salt)
        val combined = salt + dk
        return android.util.Base64.encodeToString(combined, android.util.Base64.NO_WRAP)
    }

    fun verifyPassword(password: String, storedB64: String): Boolean {
        if (password.isEmpty() || storedB64.isEmpty()) return false
        return try {
            val raw = android.util.Base64.decode(storedB64, android.util.Base64.DEFAULT)
            if (raw.size != 48) return false
            val salt = raw.copyOfRange(0, 16)
            val expected = raw.copyOfRange(16, 48)
            val actual = pbkdf2(password, salt)
            MessageDigest.isEqual(actual, expected)
        } catch (_: Exception) {
            false
        }
    }

    private fun pbkdf2(password: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password.toCharArray(), salt, 200_000, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }
}

class E2EECipher {
    private val privateBytes = X25519.generatePrivateKey()
    val publicBytes: ByteArray = X25519.publicFromPrivate(privateBytes)

    private var sendKey: SecretKeySpec? = null
    private var recvKey: SecretKeySpec? = null
    private var sendPrefix = ByteArray(4)
    private var recvPrefix = ByteArray(4)
    private var sendCounter = 0L
    private val sendLock = Any()
    private val encryptCipherTl = ThreadLocal.withInitial { Cipher.getInstance("AES/GCM/NoPadding") }
    private val decryptCipherTl = ThreadLocal.withInitial { Cipher.getInstance("AES/GCM/NoPadding") }

    var fingerprint: String = ""
        private set

    val active: Boolean
        get() = sendKey != null && recvKey != null

    fun deriveSessionKeys(peerPublicBytes: ByteArray, isInitiator: Boolean): String {
        val shared = X25519.scalarMult(privateBytes, peerPublicBytes)
        val material = hkdfSha256(
            ikm = shared,
            salt = "SwiftDesk-E2EE-v1".toByteArray(Charsets.UTF_8),
            info = "session-keys".toByteArray(Charsets.UTF_8),
            length = 72
        )
        val kInit = material.copyOfRange(0, 32)
        val kResp = material.copyOfRange(32, 64)
        val pInit = material.copyOfRange(64, 68)
        val pResp = material.copyOfRange(68, 72)

        if (isInitiator) {
            sendKey = SecretKeySpec(kInit, "AES")
            recvKey = SecretKeySpec(kResp, "AES")
            sendPrefix = pInit
            recvPrefix = pResp
        } else {
            sendKey = SecretKeySpec(kResp, "AES")
            recvKey = SecretKeySpec(kInit, "AES")
            sendPrefix = pResp
            recvPrefix = pInit
        }

        val md = MessageDigest.getInstance("SHA-256")
        md.update(shared)
        md.update("fingerprint".toByteArray(Charsets.UTF_8))
        val digest = md.digest()
        val hex = digest.take(4).joinToString("") { "%02X".format(it) }
        fingerprint = "${hex.substring(0, 4)}-${hex.substring(4, 8)}"
        return fingerprint
    }

    fun encrypt(plaintext: ByteArray): ByteArray {
        val key = sendKey ?: return plaintext
        val seq: Long
        synchronized(sendLock) {
            seq = sendCounter++
        }
        val nonce = ByteArray(12)
        System.arraycopy(sendPrefix, 0, nonce, 0, 4)
        ByteBuffer.wrap(nonce, 4, 8).putLong(seq)

        val cipher = encryptCipherTl.get()!!
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        val ct = cipher.doFinal(plaintext)

        return ByteBuffer.allocate(8 + ct.size).putLong(seq).put(ct).array()
    }

    fun decrypt(packet: ByteArray): ByteArray {
        val key = recvKey ?: return packet
        val seq = ByteBuffer.wrap(packet, 0, 8).long
        val nonce = ByteArray(12)
        System.arraycopy(recvPrefix, 0, nonce, 0, 4)
        ByteBuffer.wrap(nonce, 4, 8).putLong(seq)

        val cipher = decryptCipherTl.get()!!
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
        return cipher.doFinal(packet, 8, packet.size - 8)
    }

    companion object {
        fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(salt, "HmacSHA256"))
            val prk = mac.doFinal(ikm)

            val out = ByteArray(length)
            var t = ByteArray(0)
            var offset = 0
            var counter = 1
            while (offset < length) {
                mac.init(SecretKeySpec(prk, "HmacSHA256"))
                mac.update(t)
                mac.update(info)
                mac.update(counter.toByte())
                t = mac.doFinal()
                val copyLen = minOf(t.size, length - offset)
                System.arraycopy(t, 0, out, offset, copyLen)
                offset += copyLen
                counter++
            }
            return out
        }
    }
}
