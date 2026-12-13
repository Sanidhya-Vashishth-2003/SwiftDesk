package com.swiftdesk.app.protocol

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

object MsgType {
    const val HELLO = 1
    const val HELLO_ACK = 2
    const val AUTH_CHALLENGE = 3
    const val AUTH_RESPONSE = 4
    const val AUTH_RESULT = 5
    const val PING = 6
    const val PONG = 7
    const val SESSION_CLOSE = 8
    const val HELLO_RESUME = 9
    const val HELLO_RESUME_ACK = 10

    const val VIDEO_CONFIG = 20
    const val VIDEO_FRAME = 21
    const val REQUEST_KEYFRAME = 22
    const val SET_QUALITY = 23
    const val SET_MONITOR = 24
    const val AUDIO_CONFIG = 25
    const val AUDIO_FRAME = 26
    const val TOGGLE_AUDIO = 27
    const val IMAGE_FRAME = 28
    const val FRAME_ACK = 29

    const val MOUSE_MOVE = 40
    const val MOUSE_BUTTON = 41
    const val MOUSE_WHEEL = 42
    const val KEY_EVENT = 43
    const val TEXT_INPUT = 44
    const val SPECIAL_ACTION = 45
    const val CURSOR_UPDATE = 46

    const val CLIPBOARD_TEXT = 60
    const val CHAT_MESSAGE = 61
    const val FILE_LIST_REQ = 62
    const val FILE_LIST_RESP = 63
    const val FILE_UPLOAD_START = 64
    const val FILE_DOWNLOAD_REQ = 65
    const val FILE_CHUNK = 66
    const val FILE_DONE = 67
    const val FILE_ERROR = 68

    const val HOST_STATS = 90
}

object MouseBtn {
    const val LEFT = 0
    const val RIGHT = 1
    const val MIDDLE = 2
}

data class DecodedVideoFrame(
    val isKeyframe: Boolean,
    val timestampUs: Long,
    val width: Int,
    val height: Int,
    val encodeUs: Int,
    val nalBytes: ByteArray
)

data class DecodedAudioFrame(
    val timestampUs: Long,
    val sampleRate: Int,
    val channels: Int,
    val pcmBytes: ByteArray
)

object WireCodec {
    fun encodeFrame(type: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(1 + payload.size)
        out[0] = type.toByte()
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, out, 1, payload.size)
        }
        return out
    }

    fun encodeJsonFrame(type: Int, json: JSONObject): ByteArray {
        return encodeFrame(type, json.toString().toByteArray(Charsets.UTF_8))
    }

    fun decodeType(raw: ByteArray): Int = raw[0].toInt() and 0xFF

    fun decodeJsonPayload(raw: ByteArray): JSONObject {
        val text = String(raw, 1, raw.size - 1, Charsets.UTF_8)
        return JSONObject(text)
    }

    fun packVideoFrame(
        isKeyframe: Boolean,
        timestampUs: Long,
        width: Int,
        height: Int,
        encodeUs: Int,
        nalBytes: ByteArray
    ): ByteArray {
        val bb = ByteBuffer.allocate(1 + 17 + nalBytes.size).order(ByteOrder.BIG_ENDIAN)
        bb.put(MsgType.VIDEO_FRAME.toByte())
        bb.put((if (isKeyframe) 1 else 0).toByte())
        bb.putLong(timestampUs)
        bb.putShort(width.toShort())
        bb.putShort(height.toShort())
        bb.putInt(encodeUs)
        bb.put(nalBytes)
        return bb.array()
    }

    fun unpackVideoFrame(raw: ByteArray): DecodedVideoFrame {
        val bb = ByteBuffer.wrap(raw, 1, raw.size - 1).order(ByteOrder.BIG_ENDIAN)
        val flags = bb.get().toInt() and 0xFF
        val tsUs = bb.long
        val w = bb.short.toInt() and 0xFFFF
        val h = bb.short.toInt() and 0xFFFF
        val encUs = bb.int
        val nal = ByteArray(raw.size - 18)
        bb.get(nal)
        return DecodedVideoFrame((flags and 1) != 0, tsUs, w, h, encUs, nal)
    }

    fun unpackAudioFrame(raw: ByteArray): DecodedAudioFrame {
        val bb = ByteBuffer.wrap(raw, 1, raw.size - 1).order(ByteOrder.BIG_ENDIAN)
        val tsUs = bb.long
        val sr = bb.int
        val ch = bb.get().toInt() and 0xFF
        val pcm = ByteArray(raw.size - 14)
        bb.get(pcm)
        return DecodedAudioFrame(tsUs, sr, ch, pcm)
    }

    fun packMouseMove(x: Float, y: Float): ByteArray {
        return ByteBuffer.allocate(9).order(ByteOrder.BIG_ENDIAN)
            .put(MsgType.MOUSE_MOVE.toByte())
            .putFloat(x).putFloat(y).array()
    }

    fun unpackMouseMove(raw: ByteArray): Pair<Float, Float> {
        val bb = ByteBuffer.wrap(raw, 1, 8).order(ByteOrder.BIG_ENDIAN)
        return bb.float to bb.float
    }

    fun packMouseButton(button: Int, down: Boolean, x: Float, y: Float): ByteArray {
        return ByteBuffer.allocate(11).order(ByteOrder.BIG_ENDIAN)
            .put(MsgType.MOUSE_BUTTON.toByte())
            .put(button.toByte())
            .put((if (down) 1 else 0).toByte())
            .putFloat(x).putFloat(y).array()
    }

    fun unpackMouseButton(raw: ByteArray): Tuple4<Int, Boolean, Float, Float> {
        val bb = ByteBuffer.wrap(raw, 1, 10).order(ByteOrder.BIG_ENDIAN)
        val btn = bb.get().toInt() and 0xFF
        val down = bb.get().toInt() != 0
        return Tuple4(btn, down, bb.float, bb.float)
    }

    fun packMouseWheel(dx: Int, dy: Int, x: Float, y: Float): ByteArray {
        return ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
            .put(MsgType.MOUSE_WHEEL.toByte())
            .putShort(dx.coerceIn(-32000, 32000).toShort())
            .putShort(dy.coerceIn(-32000, 32000).toShort())
            .putFloat(x).putFloat(y).array()
    }

    fun unpackMouseWheel(raw: ByteArray): Tuple4<Int, Int, Float, Float> {
        val bb = ByteBuffer.wrap(raw, 1, 12).order(ByteOrder.BIG_ENDIAN)
        return Tuple4(bb.short.toInt(), bb.short.toInt(), bb.float, bb.float)
    }

    fun packKeyEvent(vk: Int, down: Boolean, mods: Int = 0): ByteArray {
        return ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
            .put(MsgType.KEY_EVENT.toByte())
            .putShort((vk and 0xFFFF).toShort())
            .put((if (down) 1 else 0).toByte())
            .put((mods and 0xFF).toByte())
            .array()
    }

    fun packFileChunk(transferId: String, chunk: ByteArray, length: Int = chunk.size): ByteArray {
        val tidBytes = transferId.toByteArray(Charsets.UTF_8)
        val bb = ByteBuffer.allocate(2 + tidBytes.size + length)
        bb.put(MsgType.FILE_CHUNK.toByte())
        bb.put(tidBytes.size.toByte())
        bb.put(tidBytes)
        bb.put(chunk, 0, length)
        return bb.array()
    }

    fun unpackFileChunk(raw: ByteArray): Pair<String, ByteArray> {
        val len = raw[1].toInt() and 0xFF
        val tid = String(raw, 2, len, Charsets.UTF_8)
        val data = raw.copyOfRange(2 + len, raw.size)
        return tid to data
    }

    fun packFrameAck(renderedFps: Int, capFps: Int, queueDepth: Int, flags: Int = 0): ByteArray {
        return ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
            .put(MsgType.FRAME_ACK.toByte())
            .put(renderedFps.coerceIn(0, 255).toByte())
            .put(capFps.coerceIn(1, 120).toByte())
            .put(queueDepth.coerceIn(0, 255).toByte())
            .putShort((flags and 0xFFFF).toShort())
            .array()
    }

    fun unpackFrameAck(raw: ByteArray): Tuple4<Int, Int, Int, Int> {
        val bb = ByteBuffer.wrap(raw, 1, 5).order(ByteOrder.BIG_ENDIAN)
        return Tuple4(
            bb.get().toInt() and 0xFF,
            bb.get().toInt() and 0xFF,
            bb.get().toInt() and 0xFF,
            bb.short.toInt() and 0xFFFF
        )
    }
}

data class Tuple4<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
