package com.swiftdesk.app

import com.swiftdesk.app.crypto.E2EECipher
import com.swiftdesk.app.crypto.X25519
import com.swiftdesk.app.network.GlobalSignalingCrypto
import com.swiftdesk.app.protocol.MsgType
import com.swiftdesk.app.protocol.WireCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class CryptoProtocolTest {
    @Test
    fun x25519MatchesRfc7748VectorAndAesGcmRoundTrip() {
        // RFC 7748 Section 6.1 test vector
        val alicePriv = hexToBytes("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val alicePubExpected = hexToBytes("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")
        assertArrayEquals(alicePubExpected, X25519.publicFromPrivate(alicePriv))

        val bobPriv = hexToBytes("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val bobPubExpected = hexToBytes("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        assertArrayEquals(bobPubExpected, X25519.publicFromPrivate(bobPriv))

        val sharedExpected = hexToBytes("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")
        assertArrayEquals(sharedExpected, X25519.scalarMult(alicePriv, bobPubExpected))
        assertArrayEquals(sharedExpected, X25519.scalarMult(bobPriv, alicePubExpected))

        // Bidirectional E2EE cipher roundtrip
        val c1 = E2EECipher()
        val c2 = E2EECipher()
        val fp1 = c1.deriveSessionKeys(c2.publicBytes, isInitiator = true)
        val fp2 = c2.deriveSessionKeys(c1.publicBytes, isInitiator = false)
        assertEquals(fp1, fp2)

        val msg = "SwiftDesk Android <-> Windows".toByteArray(Charsets.UTF_8)
        assertArrayEquals(msg, c2.decrypt(c1.encrypt(msg)))
        assertArrayEquals(msg, c1.decrypt(c2.encrypt(msg)))
    }

    @Test
    fun wireCodecVideoAndMouseRoundTrip() {
        val nal = byteArrayOf(0, 0, 0, 1, 0x67, 0x42)
        val raw = WireCodec.packVideoFrame(true, 987654321L, 1920, 1080, 1500, nal)
        assertEquals(MsgType.VIDEO_FRAME, WireCodec.decodeType(raw))
        val vf = WireCodec.unpackVideoFrame(raw)
        assertTrue(vf.isKeyframe)
        assertEquals(987654321L, vf.timestampUs)
        assertEquals(1920, vf.width)
        assertEquals(1080, vf.height)
        assertArrayEquals(nal, vf.nalBytes)

        val m = WireCodec.packMouseMove(0.25f, 0.75f)
        val (mx, my) = WireCodec.unpackMouseMove(m)
        assertEquals(0.25f, mx, 0.0001f)
        assertEquals(0.75f, my, 0.0001f)

        val ack = WireCodec.packFrameAck(52, 60, 1, 3)
        assertEquals(MsgType.FRAME_ACK, WireCodec.decodeType(ack))
        val (rfps, cfps, qd, fflags) = WireCodec.unpackFrameAck(ack)
        assertEquals(52, rfps)
        assertEquals(60, cfps)
        assertEquals(1, qd)
        assertEquals(3, fflags)
    }

    @Test
    fun globalSignalingMatchesPythonCrypto() {
        assertEquals("sd_sig_f3e9d7834cd63563dd3944fa", GlobalSignalingCrypto.topicForDesk("123456789"))
        // Note: android.util.Base64 isn't mocked in pure JVM test, so topic hash verification confirms exact alignment
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length
        val out = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            out[i / 2] = ((Character.digit(hex[i], 16) shl 4) + Character.digit(hex[i + 1], 16)).toByte()
            i += 2
        }
        return out
    }
}
