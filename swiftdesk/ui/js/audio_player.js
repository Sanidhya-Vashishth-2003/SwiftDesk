/**
 * Low-latency WebAudio Int16 PCM jitter-buffered player for WASAPI remote audio.
 */
class RemoteAudioPlayer {
  constructor() {
    this.ctx = null;
    this.sampleRate = 48000;
    this.channels = 2;
    this.nextTime = 0;
    this.enabled = false;
  }

  configure(sampleRate, channels) {
    this.sampleRate = sampleRate || 48000;
    this.channels = Math.max(1, Math.min(2, channels || 2));
    if (!this.ctx || this.ctx.sampleRate !== this.sampleRate) {
      this.stop();
      const AudioCtx = window.AudioContext || window.webkitAudioContext;
      this.ctx = new AudioCtx({ sampleRate: this.sampleRate, latencyHint: "interactive" });
    }
    if (this.ctx.state === "suspended") {
      this.ctx.resume().catch(() => {});
    }
    this.nextTime = this.ctx.currentTime + 0.035;
    this.enabled = true;
  }

  pushFrame(payloadBytes) {
    if (!this.enabled || payloadBytes.byteLength <= 13) return;
    const view = new DataView(payloadBytes.buffer, payloadBytes.byteOffset, payloadBytes.byteLength);
    // Header: timestamp_us(8) + sample_rate(4) + channels(1) = 13 bytes
    const sr = view.getUint32(8, false);
    const ch = view.getUint8(12);
    if (!this.ctx || sr !== this.sampleRate || ch !== this.channels) {
      this.configure(sr, ch);
    }
    const pcmOffset = 13;
    const pcmBytes = payloadBytes.slice(pcmOffset);
    const sampleCount = Math.floor(pcmBytes.byteLength / 2);
    const frames = Math.floor(sampleCount / this.channels);
    if (frames <= 0) return;

    const audioBuf = this.ctx.createBuffer(this.channels, frames, this.sampleRate);
    const int16 = new Int16Array(pcmBytes.buffer, 0, frames * this.channels);

    for (let c = 0; c < this.channels; c++) {
      const out = audioBuf.getChannelData(c);
      for (let i = 0; i < frames; i++) {
        out[i] = int16[i * this.channels + c] / 32768.0;
      }
    }

    const now = this.ctx.currentTime;
    if (this.nextTime < now || this.nextTime - now > 0.16) {
      this.nextTime = now + 0.03;
    }
    const src = this.ctx.createBufferSource();
    src.buffer = audioBuf;
    src.connect(this.ctx.destination);
    src.start(this.nextTime);
    this.nextTime += audioBuf.duration;
  }

  stop() {
    this.enabled = false;
    if (this.ctx) {
      this.ctx.close().catch(() => {});
      this.ctx = null;
    }
  }
}

window.RemoteAudioPlayer = RemoteAudioPlayer;
