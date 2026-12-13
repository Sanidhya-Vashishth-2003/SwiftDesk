/**
 * Modals & Anime.js micro-animations for Incoming Requests, Password Prompts, and Settings.
 */
class ModalManager {
  constructor(sendCmd) {
    this.sendCmd = sendCmd;
    this.activeIncomingId = null;
    this.countdownAnim = null;

    this.incomingModal = document.getElementById("incoming-modal");
    this.pwdModal = document.getElementById("password-modal");
    this.settingsModal = document.getElementById("settings-modal");

    this._bindEvents();
  }

  _animateOpen(overlayEl) {
    overlayEl.classList.remove("hidden");
    const card = overlayEl.querySelector(".modal-card");
    if (window.anime && card && !window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
      window.anime.remove(card);
      window.anime({
        targets: card,
        opacity: [0, 1],
        scale: [0.94, 1],
        translateY: [12, 0],
        duration: 220,
        easing: "easeOutExpo",
      });
    }
  }

  _bindEvents() {
    document.getElementById("incoming-accept-btn").addEventListener("click", () => this._replyIncoming(true));
    document.getElementById("incoming-decline-btn").addEventListener("click", () => this._replyIncoming(false));

    document.getElementById("password-form").addEventListener("submit", (e) => {
      e.preventDefault();
      const pwd = document.getElementById("remote-pwd-input").value;
      this.pwdModal.classList.add("hidden");
      this.sendCmd({ action: "submit_password", password: pwd });
    });

    document.getElementById("pwd-skip-btn").addEventListener("click", () => {
      this.pwdModal.classList.add("hidden");
      this.sendCmd({ action: "submit_password", password: "" });
    });

    document.getElementById("pwd-cancel-btn").addEventListener("click", () => {
      this.pwdModal.classList.add("hidden");
      this.sendCmd({ action: "disconnect" });
    });

    document.getElementById("open-settings-btn").addEventListener("click", () => this._animateOpen(this.settingsModal));
    document.getElementById("close-settings-btn").addEventListener("click", () => this.settingsModal.classList.add("hidden"));
    document.getElementById("cancel-settings-btn").addEventListener("click", () => this.settingsModal.classList.add("hidden"));

    document.getElementById("quick-password-btn").addEventListener("click", () => {
      this._animateOpen(this.settingsModal);
      setTimeout(() => document.getElementById("set-unattended-pwd").focus(), 100);
    });

    document.getElementById("clear-unattended-btn").addEventListener("click", () => {
      this.sendCmd({ action: "save_settings", unattended_password: "__CLEAR__" });
      document.getElementById("set-unattended-pwd").value = "";
      this.settingsModal.classList.add("hidden");
    });

    document.getElementById("settings-form").addEventListener("submit", (e) => {
      e.preventDefault();
      const payload = {
        action: "save_settings",
        device_name: document.getElementById("set-device-name").value.trim(),
        default_preset: document.getElementById("set-default-preset").value,
        relay_url: document.getElementById("set-relay-url").value.trim(),
        require_approval: document.getElementById("set-require-approval").checked,
        auto_start_local_relay: document.getElementById("set-auto-relay").checked,
        hardware_encoder: document.getElementById("set-hw-encoder").checked,
      };
      const newPwd = document.getElementById("set-unattended-pwd").value;
      if (newPwd) payload.unattended_password = newPwd;
      this.sendCmd(payload);
      document.getElementById("set-unattended-pwd").value = "";
      this.settingsModal.classList.add("hidden");
    });
  }

  showIncoming(req) {
    this.activeIncomingId = req.request_id;
    document.getElementById("incoming-title").textContent = `${req.client_name} wants to connect`;
    document.getElementById("incoming-meta").textContent =
      `Desk ID: ${req.formatted_id || req.client_id} · Route: ${req.transport} · Key: ${req.fingerprint}`;
    document.getElementById("inc-perm-input").checked = req.permissions?.allow_input ?? true;
    document.getElementById("inc-perm-clipboard").checked = req.permissions?.allow_clipboard ?? true;
    document.getElementById("inc-perm-audio").checked = req.permissions?.allow_audio ?? true;
    document.getElementById("inc-perm-files").checked = req.permissions?.allow_files ?? true;

    this._animateOpen(this.incomingModal);

    const bar = document.getElementById("incoming-countdown-bar");
    bar.style.width = "100%";
    if (window.anime) {
      if (this.countdownAnim) this.countdownAnim.pause();
      this.countdownAnim = window.anime({
        targets: bar,
        width: ["100%", "0%"],
        duration: 35000,
        easing: "linear",
      });
    }
  }

  hideIncoming() {
    this.activeIncomingId = null;
    if (this.countdownAnim) this.countdownAnim.pause();
    this.incomingModal.classList.add("hidden");
  }

  _replyIncoming(accepted) {
    if (!this.activeIncomingId) return;
    this.sendCmd({
      action: "respond_incoming",
      request_id: this.activeIncomingId,
      accepted,
      allow_input: document.getElementById("inc-perm-input").checked,
      allow_clipboard: document.getElementById("inc-perm-clipboard").checked,
      allow_audio: document.getElementById("inc-perm-audio").checked,
      allow_files: document.getElementById("inc-perm-files").checked,
    });
    this.hideIncoming();
  }

  showPasswordPrompt(msg) {
    document.getElementById("pwd-modal-subtitle").textContent =
      `Enter unattended password for ${msg.remote_name || msg.remote_id}`;
    document.getElementById("remote-pwd-input").value = "";
    const skipBtn = document.getElementById("pwd-skip-btn");
    skipBtn.classList.toggle("hidden", !msg.allow_skip);
    this._animateOpen(this.pwdModal);
    setTimeout(() => document.getElementById("remote-pwd-input").focus(), 80);
  }

  syncSettings(state) {
    document.getElementById("set-device-name").value = state.device_name || "";
    document.getElementById("set-default-preset").value = state.default_preset || "ultra";
    document.getElementById("set-relay-url").value = state.relay_url || "";
    document.getElementById("set-require-approval").checked = Boolean(state.require_approval);
    document.getElementById("set-auto-relay").checked = Boolean(state.auto_start_local_relay);
    document.getElementById("set-hw-encoder").checked = Boolean(state.hardware_encoder);
  }
}

window.ModalManager = ModalManager;
