/**
 * Active Remote Session Controller: WebCodecs GPU VideoDecoder, Canvas Input, Cursor & Drawers.
 */
const CURSOR_MAP = [
  "default",
  "text",
  "pointer",
  "wait",
  "crosshair",
  "nwse-resize",
  "nesw-resize",
  "ew-resize",
  "ns-resize",
  "move",
  "not-allowed",
  "progress",
];

// Map DOM KeyboardEvent.code / keyCode to Windows VK codes accurately
const CODE_TO_VK = {
  Backspace: 0x08, Tab: 0x09, Enter: 0x0d, NumpadEnter: 0x0d,
  ShiftLeft: 0xa0, ShiftRight: 0xa1, ControlLeft: 0xa2, ControlRight: 0xa3,
  AltLeft: 0xa4, AltRight: 0xa5, Pause: 0x13, CapsLock: 0x14, Escape: 0x1b,
  Space: 0x20, PageUp: 0x21, PageDown: 0x22, End: 0x23, Home: 0x24,
  ArrowLeft: 0x25, ArrowUp: 0x26, ArrowRight: 0x27, ArrowDown: 0x28,
  PrintScreen: 0x2c, Insert: 0x2d, Delete: 0x2e,
  MetaLeft: 0x5b, MetaRight: 0x5c, ContextMenu: 0x5d,
  Semicolon: 0xba, Equal: 0xbb, Comma: 0xbc, Minus: 0xbd, Period: 0xbe,
  Slash: 0xbf, Backquote: 0xc0, BracketLeft: 0xdb, Backslash: 0xdc,
  BracketRight: 0xdd, Quote: 0xde,
  Numpad0: 0x60, Numpad1: 0x61, Numpad2: 0x62, Numpad3: 0x63, Numpad4: 0x64,
  Numpad5: 0x65, Numpad6: 0x66, Numpad7: 0x67, Numpad8: 0x68, Numpad9: 0x69,
  NumpadMultiply: 0x6a, NumpadAdd: 0x6b, NumpadSubtract: 0x6d, NumpadDecimal: 0x6e, NumpadDivide: 0x6f,
  NumLock: 0x90, ScrollLock: 0x91,
};

function resolveWindowsVK(ev) {
  if (CODE_TO_VK[ev.code]) return CODE_TO_VK[ev.code];
  if (ev.code && ev.code.startsWith("Key")) return ev.code.charCodeAt(3);
  if (ev.code && ev.code.startsWith("Digit")) return ev.code.charCodeAt(5);
  if (ev.code && ev.code.startsWith("F") && ev.code.length <= 3) {
    const fn = parseInt(ev.code.slice(1), 10);
    if (fn >= 1 && fn <= 24) return 0x6f + fn;
  }
  return ev.keyCode || 0;
}

class RemoteSessionController {
  constructor(sendCmd, sendBin, fileManager, audioPlayer) {
    this.sendCmd = sendCmd;
    this.sendBin = sendBin;
    this.fileManager = fileManager;
    this.audioPlayer = audioPlayer;

    this.sessionView = document.getElementById("session-view");
    this.canvas = document.getElementById("remote-canvas");
    this.ctx = this.canvas.getContext("2d", { alpha: false, desynchronized: true });
    this.toolbar = document.getElementById("session-toolbar");
    this.actionsMenu = document.getElementById("actions-menu");
    this.dropZone = document.getElementById("drop-zone-overlay");

    this.decoder = null;
    this._configKey = "";
    this._configureSeq = 0;
    this._pendingKeyChunk = null;
    this._decodeErrors = 0;
    this._forceSoftware = false;
    this._lastCfg = null;
    this._hostFps = null;
    this._hostEncoder = "";
    this._totalDecoded = 0;
    this._rxVideoFrames = 0;
    this._sessionStartMs = 0;
    this._h264StartMs = 0;
    this._lastFpsUiMs = 0;
    this._requestedImgFallback = false;
    this._imgBusy = false;
    this._pendingImgBytes = null;
    this._pcCapFps = 60;
    this._ackFrames = 0;
    this._lastAckMs = 0;
    this._mouseDown = false;
    this._wheelTimer = null;
    this._wheelAccDx = 0;
    this._wheelAccDy = 0;
    this._wheelNx = 0.5;
    this._wheelNy = 0.5;
    this.waitingForKey = true;
    this.viewOnly = false;
    this.isAndroid = false;
    this.remoteAccessibility = true;
    this._warnedTouchTs = 0;
    this.audioEnabled = false;
    this.unreadChat = 0;
    this.decodedFrames = 0;
    this.lastMoveSent = 0;
    this._lastMoveNx = -1;
    this._lastMoveNy = -1;
    this.active = false;
    this.toolbarPinned = true;

    this._bindToolbar();
    this._bindCanvasInput();
    this._bindDragDrop();
    this._detectPcRefreshCap();
    setInterval(() => this._tickFps(), 500);
    setInterval(() => this._sendFrameAck(), 250);
  }

  _detectPcRefreshCap() {
    if (typeof requestAnimationFrame !== "function" || document.hidden) return;
    let count = 0;
    let t0 = 0;
    const step = (ts) => {
      if (document.hidden) return;
      if (count === 1) t0 = ts;
      count++;
      if (count < 22) {
        requestAnimationFrame(step);
      } else {
        const avgMs = (ts - t0) / 20;
        if (avgMs > 2) {
          const hz = Math.round(1000 / avgMs);
          this._pcCapFps = hz >= 56 ? 60 : Math.max(24, hz);
        }
      }
    };
    requestAnimationFrame(step);
  }

  _bindToolbar() {
    document.getElementById("btn-disconnect").addEventListener("click", () => {
      this.sendCmd({ action: "disconnect" });
    });

    document.getElementById("monitor-select").addEventListener("change", (e) => {
      this.sendCmd({ action: "set_monitor", monitor_index: parseInt(e.target.value, 10) });
    });

    document.getElementById("session-quality-select").addEventListener("change", (e) => {
      this.sendCmd({ action: "set_quality", preset: e.target.value });
    });

    document.getElementById("btn-audio").addEventListener("click", () => {
      this.audioEnabled = !this.audioEnabled;
      const btn = document.getElementById("btn-audio");
      const icon = document.getElementById("audio-icon");
      btn.classList.toggle("active", this.audioEnabled);
      icon.setAttribute("data-lucide", this.audioEnabled ? "volume-2" : "volume-x");
      if (window.lucide) window.lucide.createIcons({ root: btn });
      if (!this.audioEnabled) this.audioPlayer.stop();
      this.sendCmd({ action: "toggle_audio", enabled: this.audioEnabled });
    });

    document.getElementById("btn-files").addEventListener("click", () => this.toggleDrawer("files-drawer"));
    document.getElementById("btn-chat").addEventListener("click", () => {
      this.toggleDrawer("chat-drawer");
      this.unreadChat = 0;
      document.getElementById("chat-badge").classList.add("hidden");
    });

    document.querySelectorAll(".close-drawer-btn").forEach((btn) => {
      btn.addEventListener("click", () => {
        document.getElementById(btn.dataset.drawer).classList.add("hidden");
      });
    });

    document.getElementById("btn-actions").addEventListener("click", (e) => {
      e.stopPropagation();
      this.actionsMenu.classList.toggle("hidden");
    });
    document.addEventListener("click", () => this.actionsMenu.classList.add("hidden"));

    this.actionsMenu.querySelectorAll("[data-special]").forEach((btn) => {
      btn.addEventListener("click", () => {
        if (this.isAndroid && !this.remoteAccessibility) {
          this.showToast("Enable SwiftDesk Accessibility on the phone to use Back/Home/Recents");
        }
        this.sendCmd({ action: "special_action", name: btn.dataset.special });
      });
    });

    document.getElementById("btn-screenshot").addEventListener("click", () => {
      const link = document.createElement("a");
      link.download = `SwiftDesk_${Date.now()}.png`;
      link.href = this.canvas.toDataURL("image/png");
      link.click();
      this.showToast("Screenshot saved");
    });

    document.getElementById("btn-fit-mode").addEventListener("click", () => {
      this.canvas.classList.toggle("native-scale");
    });

    document.getElementById("btn-fullscreen").addEventListener("click", () => {
      if (!document.fullscreenElement) {
        this.sessionView.requestFullscreen().catch(() => {});
      } else {
        document.exitFullscreen().catch(() => {});
      }
    });

    document.getElementById("btn-pin-toolbar").addEventListener("click", (e) => {
      this.toolbarPinned = !this.toolbarPinned;
      e.currentTarget.classList.toggle("active", this.toolbarPinned);
      this.toolbar.classList.toggle("auto-hidden", !this.toolbarPinned);
    });

    document.getElementById("chat-form").addEventListener("submit", (e) => {
      e.preventDefault();
      const inp = document.getElementById("chat-input");
      const text = inp.value.trim();
      if (!text) return;
      this.sendCmd({ action: "chat_send", text });
      inp.value = "";
    });
  }

  toggleDrawer(id) {
    const el = document.getElementById(id);
    const otherId = id === "files-drawer" ? "chat-drawer" : "files-drawer";
    document.getElementById(otherId).classList.add("hidden");
    const opening = el.classList.contains("hidden");
    el.classList.toggle("hidden");
    if (opening) {
      if (id === "files-drawer") this.fileManager.refreshBoth();
      if (window.anime && !window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
        window.anime({
          targets: el,
          translateX: [28, 0],
          opacity: [0, 1],
          duration: 210,
          easing: "easeOutExpo",
        });
      }
    }
  }

  _bindCanvasInput() {
    const normCoords = (ev) => {
      const rect = this.canvas.getBoundingClientRect();
      if (!rect.width || !rect.height) return [0.5, 0.5];
      let drawX = rect.left;
      let drawY = rect.top;
      let drawW = rect.width;
      let drawH = rect.height;
      if (this.canvas.width > 0 && this.canvas.height > 0) {
        const vidAspect = this.canvas.width / this.canvas.height;
        const boxAspect = rect.width / rect.height;
        if (Math.abs(vidAspect - boxAspect) > 0.01) {
          if (vidAspect > boxAspect) {
            drawH = rect.width / vidAspect;
            drawY = rect.top + (rect.height - drawH) / 2;
          } else {
            drawW = rect.height * vidAspect;
            drawX = rect.left + (rect.width - drawW) / 2;
          }
        }
      }
      const nx = Math.max(0, Math.min(1, (ev.clientX - drawX) / drawW));
      const ny = Math.max(0, Math.min(1, (ev.clientY - drawY) / drawH));
      return [nx, ny];
    };

    const mapMouseBtn = (b) => (b === 0 ? 0 : b === 2 ? 1 : b === 1 ? 2 : b === 3 ? 3 : 4);

    this.canvas.addEventListener("mousemove", (ev) => {
      if (!this.active || this.viewOnly) return;
      const now = performance.now();
      const minGap = this.isAndroid ? 16 : 8;
      if (now - this.lastMoveSent < minGap) return;
      const [nx, ny] = normCoords(ev);
      if (
        this.isAndroid &&
        !this._mouseDown &&
        Math.abs(nx - this._lastMoveNx) < 0.001 &&
        Math.abs(ny - this._lastMoveNy) < 0.001
      ) {
        return;
      }
      this.lastMoveSent = now;
      this._lastMoveNx = nx;
      this._lastMoveNy = ny;
      const buf = new ArrayBuffer(9);
      const dv = new DataView(buf);
      dv.setUint8(0, 40); // MOUSE_MOVE
      dv.setFloat32(1, nx, false);
      dv.setFloat32(5, ny, false);
      this.sendBin(buf);
    });

    const sendMouseBtn = (ev, down) => {
      if (!this.active || this.viewOnly) return;
      if (ev.button === 0) this._mouseDown = down;
      if (down && this.isAndroid && !this.remoteAccessibility) {
        const now = Date.now();
        if (now - this._warnedTouchTs > 4000) {
          this._warnedTouchTs = now;
          this.showToast("Phone touch disabled: tap Enable Remote Touch Control on the phone");
        }
      }
      ev.preventDefault();
      this.canvas.focus();
      const [nx, ny] = normCoords(ev);
      const buf = new ArrayBuffer(11);
      const dv = new DataView(buf);
      dv.setUint8(0, 41); // MOUSE_BUTTON
      dv.setUint8(1, mapMouseBtn(ev.button));
      dv.setUint8(2, down ? 1 : 0);
      dv.setFloat32(3, nx, false);
      dv.setFloat32(7, ny, false);
      this.sendBin(buf);
    };

    this.canvas.addEventListener("mousedown", (ev) => sendMouseBtn(ev, true));
    window.addEventListener("mouseup", (ev) => {
      if (this._mouseDown) sendMouseBtn(ev, false);
    });
    this.canvas.addEventListener("contextmenu", (ev) => ev.preventDefault());

    this.canvas.addEventListener(
      "wheel",
      (ev) => {
        if (!this.active || this.viewOnly) return;
        ev.preventDefault();
        const [nx, ny] = normCoords(ev);
        const dx = Math.max(-1200, Math.min(1200, Math.round(-ev.deltaX)));
        const dy = Math.max(-1200, Math.min(1200, Math.round(-ev.deltaY)));
        if (this.isAndroid) {
          this._wheelAccDx += dx;
          this._wheelAccDy += dy;
          this._wheelNx = nx;
          this._wheelNy = ny;
          if (!this._wheelTimer) {
            this._wheelTimer = setTimeout(() => {
              this._wheelTimer = null;
              if (!this.active) return;
              const sdx = Math.max(-1200, Math.min(1200, this._wheelAccDx));
              const sdy = Math.max(-1200, Math.min(1200, this._wheelAccDy));
              this._wheelAccDx = 0;
              this._wheelAccDy = 0;
              const buf = new ArrayBuffer(13);
              const dv = new DataView(buf);
              dv.setUint8(0, 42);
              dv.setInt16(1, sdx, false);
              dv.setInt16(3, sdy, false);
              dv.setFloat32(5, this._wheelNx, false);
              dv.setFloat32(9, this._wheelNy, false);
              this.sendBin(buf);
            }, 55);
          }
          return;
        }
        const buf = new ArrayBuffer(13);
        const dv = new DataView(buf);
        dv.setUint8(0, 42); // MOUSE_WHEEL
        dv.setInt16(1, dx, false);
        dv.setInt16(3, dy, false);
        dv.setFloat32(5, nx, false);
        dv.setFloat32(9, ny, false);
        this.sendBin(buf);
      },
      { passive: false }
    );

    const handleKey = (ev, down) => {
      if (!this.active || this.viewOnly) return;
      if (document.activeElement !== this.canvas) return;
      ev.preventDefault();
      if (down && this.isAndroid && ev.key && ev.key.length === 1 && !ev.ctrlKey && !ev.metaKey && !ev.altKey) {
        const textPayload = new TextEncoder().encode(JSON.stringify({ text: ev.key }));
        const frame = new Uint8Array(1 + textPayload.length);
        frame[0] = 44; // MsgType.TEXT_INPUT
        frame.set(textPayload, 1);
        this.sendBin(frame.buffer);
        return;
      }
      const vk = resolveWindowsVK(ev);
      if (!vk) return;
      const buf = new ArrayBuffer(5);
      const dv = new DataView(buf);
      dv.setUint8(0, 43); // KEY_EVENT
      dv.setUint16(1, vk, false);
      dv.setUint8(3, down ? 1 : 0);
      dv.setUint8(4, 0);
      this.sendBin(buf);
    };

    this.canvas.addEventListener("keydown", (ev) => handleKey(ev, true));
    this.canvas.addEventListener("keyup", (ev) => handleKey(ev, false));
  }

  _bindDragDrop() {
    const stage = document.getElementById("canvas-stage");
    stage.addEventListener("dragover", (e) => {
      if (!this.active) return;
      e.preventDefault();
      this.dropZone.classList.remove("hidden");
    });
    stage.addEventListener("dragleave", (e) => {
      if (e.target === stage || e.target === this.canvas) {
        this.dropZone.classList.add("hidden");
      }
    });
    stage.addEventListener("drop", (e) => {
      e.preventDefault();
      this.dropZone.classList.add("hidden");
      if (!this.active) return;
      const files = Array.from(e.dataTransfer?.files || []);
      for (const f of files) {
        this.fileManager.uploadBrowserFile(f);
        this.showToast(`Uploading ${f.name}...`);
      }
    });
  }

  startSession(msg) {
    this.active = true;
    this.viewOnly = Boolean(msg.view_only);
    this.audioEnabled = false;
    this.decodedFrames = 0;
    this._totalDecoded = 0;
    this._rxVideoFrames = 0;
    this._sessionStartMs = Date.now();
    this._h264StartMs = Date.now();
    this._lastFpsUiMs = Date.now();
    this._requestedImgFallback = false;
    this._imgBusy = false;
    this._pendingImgBytes = null;
    this._ackFrames = 0;
    this._lastAckMs = performance.now();
    this._lastMoveNx = -1;
    this._lastMoveNy = -1;
    this._mouseDown = false;
    this.waitingForKey = true;
    this._detectPcRefreshCap();

    document.getElementById("session-peer-name").textContent = msg.remote_name || msg.remote_id;
    document.getElementById("chat-peer-label").textContent = `Chatting with ${msg.remote_name || msg.remote_id}`;
    document.getElementById("stat-route").textContent =
      msg.transport === "direct_lan" ? "LAN Direct" : msg.transport === "direct_ipv6" ? "IPv6 Direct" : msg.transport === "p2p_udp" ? "P2P UDP" : "Relay E2EE";
    document.getElementById("session-quality-select").value = msg.preset || "ultra";
    const isAndroid = msg.platform === "android";
    this.isAndroid = isAndroid;
    this.remoteAccessibility = msg.accessibility_enabled !== false;
    this._syncLocalCursorVisibility();
    document.getElementById("win-actions-group").classList.toggle("hidden", isAndroid);
    document.getElementById("android-actions-group").classList.toggle("hidden", !isAndroid);
    const audioBtn = document.getElementById("btn-audio");
    const allowAudio = Boolean(msg.permissions?.allow_audio);
    audioBtn.classList.toggle("hidden", isAndroid && !allowAudio);
    if (isAndroid && !this.remoteAccessibility) {
      setTimeout(() => {
        if (this.active && !this.remoteAccessibility) {
          this.showToast("Phone touch disabled: enable SwiftDesk in Phone Accessibility Settings");
        }
      }, 900);
    }

    const monSel = document.getElementById("monitor-select");
    monSel.innerHTML = "";
    const mons = msg.monitors || [];
    for (const m of mons) {
      const opt = document.createElement("option");
      opt.value = String(m.index);
      opt.textContent = `Display ${m.index + 1} (${m.width}×${m.height})`;
      monSel.appendChild(opt);
    }
    if (mons.length > 1) {
      const optAll = document.createElement("option");
      optAll.value = "-1";
      optAll.textContent = "All Displays";
      monSel.appendChild(optAll);
    }

    document.getElementById("home-view").classList.add("hidden");
    this.sessionView.classList.remove("hidden");
    this.canvas.focus();
    if (window.lucide) window.lucide.createIcons({ root: this.sessionView });
  }

  _syncLocalCursorVisibility() {
    if (!this.canvas) return;
    // Hide duplicate Windows cursor when Android renders the live captured overlay cursor
    if (this.active && this.isAndroid && this.remoteAccessibility && !this.viewOnly) {
      this.canvas.style.cursor = "none";
    } else {
      this.canvas.style.cursor = "default";
    }
  }

  async configureVideo(cfg) {
    this._lastCfg = cfg;
    if (this.isAndroid && cfg && cfg.src_width > 0 && cfg.src_height > 0) {
      const opt0 = document.querySelector("#monitor-select option[value='0']");
      if (opt0) opt0.textContent = `Display 1 (${cfg.src_width}×${cfg.src_height})`;
    }
    if (cfg && cfg.codec === "jpeg") {
      this._configureSeq++;
      this._configKey = "jpeg";
      this._pendingKeyChunk = null;
      if (this.decoder) {
        try { this.decoder.close(); } catch {}
        this.decoder = null;
      }
      this.showToast("Stream: Adaptive Live");
      return;
    }
    if (typeof VideoDecoder === "undefined") {
      this.showToast("WebCodecs VideoDecoder unavailable in browser");
      return;
    }
    this._h264StartMs = Date.now();
    const primaryCodec = cfg.codec || "avc1.42E01F";
    const nextKey = `${primaryCodec}:${cfg.width || 0}:${cfg.height || 0}:${this._forceSoftware ? "sw" : "auto"}`;
    if (this.decoder && this.decoder.state === "configured" && this._configKey === nextKey) {
      return;
    }

    const seq = ++this._configureSeq;
    const candidates = [primaryCodec, "avc1.640028", "avc1.4D401F", "avc1.42E01F", "avc1.42C020"].filter(
      (v, i, arr) => v && arr.indexOf(v) === i
    );
    const accelOrder = this._forceSoftware ? ["prefer-software", null] : ["prefer-hardware", null];

    let chosenConfig = { codec: primaryCodec, optimizeForLatency: true };
    let found = false;
    for (const c of candidates) {
      for (const accel of accelOrder) {
        const tryCfg = accel
          ? { codec: c, hardwareAcceleration: accel, optimizeForLatency: true }
          : { codec: c, optimizeForLatency: true };
        try {
          const sup = await VideoDecoder.isConfigSupported(tryCfg);
          if (seq !== this._configureSeq) return;
          if (sup.supported) {
            chosenConfig = tryCfg;
            found = true;
            break;
          }
        } catch {}
      }
      if (found) break;
    }
    if (seq !== this._configureSeq) return;

    const prevDecoder = this.decoder;
    this.decoder = null;
    if (prevDecoder) {
      try { prevDecoder.close(); } catch {}
    }

    const nextDecoder = new VideoDecoder({
      output: (frame) => {
        this._decodeErrors = 0;
        if (this.canvas.width !== frame.displayWidth || this.canvas.height !== frame.displayHeight) {
          this.canvas.width = frame.displayWidth;
          this.canvas.height = frame.displayHeight;
        }
        this.ctx.drawImage(frame, 0, 0);
        frame.close();
        this.decodedFrames++;
        this._totalDecoded++;
        this._ackFrames++;
      },
      error: (err) => {
        console.warn("SwiftDesk VideoDecoder error:", err);
        this.waitingForKey = true;
        this._decodeErrors++;
        if (this._decodeErrors >= 2 && !this._forceSoftware && this._lastCfg) {
          this._forceSoftware = true;
          this._configKey = "";
          this.configureVideo(this._lastCfg);
          return;
        }
        this.sendCmd({ action: "request_keyframe" });
      },
    });
    try {
      nextDecoder.configure(chosenConfig);
    } catch {
      try {
        nextDecoder.configure({ codec: "avc1.42C020", optimizeForLatency: true });
      } catch {
        this.showToast("Failed to configure H.264 decoder");
        return;
      }
    }

    this.decoder = nextDecoder;
    this._configKey = nextKey;
    this.waitingForKey = true;

    if (this._pendingKeyChunk) {
      const buffered = this._pendingKeyChunk;
      this._pendingKeyChunk = null;
      this.waitingForKey = false;
      try {
        this.decoder.decode(
          new EncodedVideoChunk({
            type: "key",
            timestamp: buffered.tsUs,
            data: buffered.nal,
          })
        );
      } catch {
        this.waitingForKey = true;
      }
    }

    this.sendCmd({ action: "request_keyframe" });
    this.showToast(`Stream: ${cfg.encoder_name || "h264"} (${(cfg.capture_backend || "video").toUpperCase()})`);
  }

  handleBinaryFrame(buf) {
    const bytes = new Uint8Array(buf);
    if (!bytes.length) return;
    const msgType = bytes[0];

    if (msgType === 21) {
      // VIDEO_FRAME: 1B type + 1B flags + 8B ts_us + 2B w + 2B h + 4B enc_us + nal
      if (bytes.byteLength <= 18) return;
      const dv = new DataView(bytes.buffer, bytes.byteOffset + 1, 17);
      const isKey = (dv.getUint8(0) & 1) === 1;
      const tsUs = Number(dv.getBigUint64(1, false));
      const nal = bytes.subarray(18);

      if (!this.decoder || this.decoder.state !== "configured") {
        if (isKey) {
          this._pendingKeyChunk = { tsUs, nal: nal.slice() };
        }
        return;
      }

      if (this.waitingForKey) {
        if (!isKey) return;
        this.waitingForKey = false;
      }
      if (!isKey && this.decoder.decodeQueueSize > 6) {
        this.waitingForKey = true;
        const now = performance.now();
        if (!this._lastKeyReqMs || now - this._lastKeyReqMs > 250) {
          this._lastKeyReqMs = now;
          this.sendCmd({ action: "request_keyframe" });
        }
        return;
      }

      try {
        this._rxVideoFrames++;
        const chunk = new EncodedVideoChunk({
          type: isKey ? "key" : "delta",
          timestamp: tsUs,
          data: nal,
        });
        this.decoder.decode(chunk);
      } catch {
        this.waitingForKey = true;
        this.sendCmd({ action: "request_keyframe" });
      }
    } else if (msgType === 28) {
      // IMAGE_FRAME: latest-wins zero-backlog JPEG frame renderer
      if (bytes.byteLength <= 1) return;
      if (this._imgBusy) {
        this._pendingImgBytes = bytes.slice(1);
        return;
      }
      this._renderJpegBytes(bytes.subarray(1));
    } else if (msgType === 26) {
      // AUDIO_FRAME
      if (this.audioEnabled) {
        this.audioPlayer.pushFrame(bytes.subarray(1));
      }
    } else if (msgType === 46) {
      // CURSOR_UPDATE: 1B type + 4B x + 4B y + 1B shape
      if (!this.isAndroid && bytes.byteLength >= 10) {
        const shapeId = bytes[9];
        this.canvas.style.cursor = CURSOR_MAP[shapeId] || "default";
      }
    }
  }

  updateHostStats(msg) {
    if (typeof msg.fps === "number") {
      this._hostFps = msg.fps;
      this._hostEncoder = msg.encoder || "";
    }
    if (typeof msg.accessibility_enabled === "boolean") {
      const wasDisabled = !this.remoteAccessibility;
      this.remoteAccessibility = msg.accessibility_enabled;
      this._syncLocalCursorVisibility();
      if (wasDisabled && msg.accessibility_enabled) {
        this.showToast("Phone Remote Touch Control enabled!");
      }
    }
    if (typeof msg.display_paused === "boolean") {
      if (msg.display_paused && !this._displayPausedNotified) {
        this._displayPausedNotified = true;
        this.showToast("Phone paused screen sharing (close Netflix/DRM popup or unlock phone)");
      } else if (!msg.display_paused && this._displayPausedNotified) {
        this._displayPausedNotified = false;
        this.showToast("Phone screen sharing resumed");
      }
    }
  }

  _renderJpegBytes(jpegBytes) {
    this._imgBusy = true;
    const blob = new Blob([jpegBytes], { type: "image/jpeg" });
    createImageBitmap(blob)
      .then((bmp) => {
        if (this.active) {
          if (this.canvas.width !== bmp.width || this.canvas.height !== bmp.height) {
            this.canvas.width = bmp.width;
            this.canvas.height = bmp.height;
          }
          this.ctx.drawImage(bmp, 0, 0);
          this.decodedFrames++;
          this._totalDecoded++;
          this._ackFrames++;
        }
        bmp.close();
        this._imgBusy = false;
        if (this.active && this._pendingImgBytes) {
          const next = this._pendingImgBytes;
          this._pendingImgBytes = null;
          this._renderJpegBytes(next);
        }
      })
      .catch(() => {
        this._imgBusy = false;
        this._pendingImgBytes = null;
      });
  }

  _sendFrameAck() {
    if (!this.active) return;
    const now = performance.now();
    const dtMs = Math.max(50, now - (this._lastAckMs || now));
    this._lastAckMs = now;
    const renderedFps = Math.max(0, Math.min(120, Math.round((this._ackFrames * 1000) / dtMs)));
    this._ackFrames = 0;
    const qDepth = this.decoder && this.decoder.state === "configured"
      ? Math.min(255, this.decoder.decodeQueueSize || 0)
      : (this._imgBusy ? 1 : 0);
    const buf = new ArrayBuffer(6);
    const dv = new DataView(buf);
    dv.setUint8(0, 29); // MsgType.FRAME_ACK
    dv.setUint8(1, renderedFps);
    dv.setUint8(2, Math.min(60, this._pcCapFps || 60));
    dv.setUint8(3, qDepth);
    dv.setUint16(4, 0, false);
    this.sendBin(buf);
  }

  _tickFps() {
    if (!this.active) return;
    const now = Date.now();
    if (
      this.isAndroid &&
      !this._forceSoftware &&
      this._totalDecoded === 0 &&
      this._rxVideoFrames >= 2 &&
      this._h264StartMs > 0 &&
      now - this._h264StartMs >= 900 &&
      this._lastCfg &&
      this._lastCfg.codec !== "jpeg"
    ) {
      this._forceSoftware = true;
      this._configKey = "";
      this.waitingForKey = true;
      this.configureVideo(this._lastCfg);
    }
    if (
      this.isAndroid &&
      !this._requestedImgFallback &&
      this._totalDecoded === 0 &&
      this._sessionStartMs > 0 &&
      now - this._sessionStartMs >= 2200
    ) {
      this._requestedImgFallback = true;
      this.sendCmd({ action: "special_action", name: "fallback_image_stream" });
    }
    if (now - (this._lastFpsUiMs || 0) < 950) return;
    this._lastFpsUiMs = now;
    const dec = this.decodedFrames;
    const pill = document.getElementById("telemetry-pill");
    if (pill && this._hostFps !== null) {
      pill.title = `Decoded: ${dec} FPS · Remote capture: ${this._hostFps} FPS (${this._hostEncoder || "h264"})`;
    }
    if (this.isAndroid && dec === 0 && this._hostFps !== null) {
      document.getElementById("stat-fps").textContent = `0/${Math.round(this._hostFps)} FPS`;
    } else {
      document.getElementById("stat-fps").textContent = `${dec} FPS`;
    }
    this.decodedFrames = 0;
  }

  appendChat(msg) {
    const box = document.getElementById("chat-messages");
    const empty = box.querySelector(".empty-inline");
    if (empty) empty.remove();

    const bubble = document.createElement("div");
    bubble.className = `chat-bubble ${msg.from_self ? "self" : ""}`;
    bubble.innerHTML = `<div class="chat-meta"></div><div class="chat-body"></div>`;
    bubble.querySelector(".chat-meta").textContent = msg.sender || "Peer";
    bubble.querySelector(".chat-body").textContent = msg.text;
    box.appendChild(bubble);
    box.scrollTop = box.scrollHeight;

    if (document.getElementById("chat-drawer").classList.contains("hidden") && !msg.from_self) {
      this.unreadChat++;
      document.getElementById("chat-badge").classList.remove("hidden");
      this.showToast(`${msg.sender}: ${msg.text}`);
    }
  }

  showToast(text) {
    const el = document.getElementById("session-toast");
    el.textContent = text;
    el.classList.remove("hidden");
    clearTimeout(this._toastTimer);
    this._toastTimer = setTimeout(() => el.classList.add("hidden"), 2500);
  }

  stopSession() {
    this.active = false;
    this._syncLocalCursorVisibility();
    this._configureSeq++;
    this._configKey = "";
    this._pendingKeyChunk = null;
    this._decodeErrors = 0;
    this._forceSoftware = false;
    this._lastCfg = null;
    this._hostFps = null;
    this._hostEncoder = "";
    this._totalDecoded = 0;
    this._rxVideoFrames = 0;
    this._requestedImgFallback = false;
    this._imgBusy = false;
    this._pendingImgBytes = null;
    this._ackFrames = 0;
    this._mouseDown = false;
    if (this._wheelTimer) {
      clearTimeout(this._wheelTimer);
      this._wheelTimer = null;
    }
    if (this.decoder) {
      try { this.decoder.close(); } catch {}
      this.decoder = null;
    }
    this.audioPlayer.stop();
    document.getElementById("files-drawer").classList.add("hidden");
    document.getElementById("chat-drawer").classList.add("hidden");
    document.getElementById("chat-messages").innerHTML =
      `<div class="empty-inline">Messages stay end-to-end encrypted inside this session.</div>`;
    this.sessionView.classList.add("hidden");
    document.getElementById("home-view").classList.remove("hidden");
    if (document.fullscreenElement) {
      document.exitFullscreen().catch(() => {});
    }
  }
}

window.RemoteSessionController = RemoteSessionController;
