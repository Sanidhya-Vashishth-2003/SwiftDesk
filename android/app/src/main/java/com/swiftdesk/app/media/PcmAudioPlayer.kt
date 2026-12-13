package com.swiftdesk.app.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build

class PcmAudioPlayer {
    private var track: AudioTrack? = null
    private var curRate = 0
    private var curChannels = 0
    @Volatile
    var enabled = false

    fun configure(sampleRate: Int, channels: Int) {
        val sr = if (sampleRate > 0) sampleRate else 48000
        val ch = channels.coerceIn(1, 2)
        if (track != null && sr == curRate && ch == curChannels) {
            enabled = true
            return
        }
        stop()
        curRate = sr
        curChannels = ch
        val chMask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(sr, chMask, AudioFormat.ENCODING_PCM_16BIT)
        val builder = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sr)
                    .setChannelMask(chMask)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, sr * ch * 2 / 20))
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        }
        track = builder.build().apply { play() }
        enabled = true
    }

    fun pushPcm(sampleRate: Int, channels: Int, pcmBytes: ByteArray) {
        if (!enabled || pcmBytes.isEmpty()) return
        if (track == null || sampleRate != curRate || channels != curChannels) {
            configure(sampleRate, channels)
        }
        track?.write(pcmBytes, 0, pcmBytes.size, AudioTrack.WRITE_NON_BLOCKING)
    }

    fun stop() {
        enabled = false
        val t = track
        track = null
        if (t != null) {
            try { t.stop() } catch (_: Exception) {}
            try { t.release() } catch (_: Exception) {}
        }
    }
}
