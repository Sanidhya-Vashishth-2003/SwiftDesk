/**
 * SwiftDesk App Entrypoint: WebSocket Bridge, Home UI, Directory, Theme & Anime.js Animations.
 */
(() => {
  let ws = null;
  let state = null;
  let activeTab = "saved";
  let selectedPreset = "ultra";
  let activeHostSessionId = null;
  let currentWssUrl = "";

  const sendCmd = (obj) => {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(obj));
    }
  };

  const sendBin = (buf) => {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(buf);
    }
  };

  const audioPlayer = new window.RemoteAudioPlayer();
  const fileManager = new window.FileManagerUI(sendCmd);
  const modalMgr = new window.ModalManager(sendCmd);
  const sessionCtrl = new window.RemoteSessionController(sendCmd, sendBin, fileManager, audioPlayer);

  function initIcons(root = document) {
    if (window.lucide) {
      window.lucide.createIcons({ root });
    }
  }

  function animateHomeEntrance() {
    if (!window.anime || window.matchMedia("(prefers-reduced-motion: reduce)").matches) return;
    window.anime({
      targets: ".anim-enter",
      opacity: [0, 1],
      translateY: [14, 0],
      delay: window.anime.stagger(55),
      duration: 360,
      easing: "easeOutExpo",
    });
    window.anime({
      targets: "#relay-dot",
      scale: [1, 1.35],
      opacity: [1, 0.55],
      duration: 1300,
      direction: "alternate",
      loop: true,
      easing: "easeInOutSine",
    });
  }

  function applyTheme(theme) {
    const t = theme === "light" ? "light" : "dark";
    document.documentElement.setAttribute("data-theme", t);
    const icon = document.getElementById("theme-icon");
    if (icon) {
      icon.setAttribute("data-lucide", t === "dark" ? "sun" : "moon");
      initIcons(document.getElementById("theme-toggle"));
    }
  }

  function showError(msg) {
    document.getElementById("connecting-overlay").classList.add("hidden");
    const box = document.getElementById("home-error");
    document.getElementById("home-error-text").textContent = msg;
    box.classList.remove("hidden");
    if (window.anime && !window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
      window.anime({ targets: box, translateX: [-6, 6, -4, 4, 0], duration: 300, easing: "easeInOutSine" });
    }
  }

  function renderSavedDesks(items) {
    const el = document.getElementById("saved-list");
    document.getElementById("saved-count").textContent = String(items.length);
    el.innerHTML = "";
    if (!items.length) {
      el.innerHTML = `
        <div class="empty-card">
          <i data-lucide="monitor-smartphone"></i>
          <strong>No recent desks yet</strong>
          <span>Enter a 9-digit Desk ID or IP above, or pick a nearby computer on your Wi-Fi.</span>
        </div>
      `;
      initIcons(el);
      return;
    }

    for (const d of items) {
      const card = document.createElement("div");
      card.className = "desk-item";
      card.innerHTML = `
        <div class="desk-item-top">
          <div style="min-width:0">
            <div class="desk-item-title"></div>
            <div class="desk-item-id"></div>
          </div>
          <div class="desk-item-actions">
            <button class="icon-btn-sm star-btn ${d.favorite ? "starred" : ""}" type="button" title="Toggle favorite">
              <i data-lucide="star"></i>
            </button>
            <button class="icon-btn-sm del-btn" type="button" title="Remove">
              <i data-lucide="trash-2"></i>
            </button>
          </div>
        </div>
        <div class="muted-small">Click to connect · ${d.preset || "ultra"} speed</div>
      `;
      card.querySelector(".desk-item-title").textContent = d.alias || d.formatted_target;
      card.querySelector(".desk-item-id").textContent = d.formatted_target;

      card.querySelector(".star-btn").addEventListener("click", (e) => {
        e.stopPropagation();
        sendCmd({ action: "toggle_favorite", target: d.target });
      });
      card.querySelector(".del-btn").addEventListener("click", (e) => {
        e.stopPropagation();
        sendCmd({ action: "remove_saved", target: d.target });
      });
      card.addEventListener("click", () => startConnect(d.target, d.preset || selectedPreset));
      el.appendChild(card);
    }
    initIcons(el);
  }

  function renderNearbyDesks(items) {
    const el = document.getElementById("nearby-list");
    document.getElementById("nearby-count").textContent = String(items.length);
    el.innerHTML = "";
    if (!items.length) {
      el.innerHTML = `
        <div class="empty-card">
          <i data-lucide="radar"></i>
          <strong>Scanning local Wi-Fi / LAN...</strong>
          <span>Other computers running SwiftDesk on the same network appear here automatically.</span>
        </div>
      `;
      initIcons(el);
      return;
    }
    for (const d of items) {
      const card = document.createElement("div");
      card.className = "desk-item";
      card.innerHTML = `
        <div class="desk-item-top">
          <div style="min-width:0">
            <div class="desk-item-title"></div>
            <div class="desk-item-id"></div>
          </div>
          <span class="chip"><i data-lucide="wifi"></i> LAN</span>
        </div>
        <div class="muted-small">${d.ip}:${d.port} · Direct 0-relay speed</div>
      `;
      card.querySelector(".desk-item-title").textContent = d.device_name || d.formatted_id;
      card.querySelector(".desk-item-id").textContent = d.formatted_id;
      card.addEventListener("click", () => startConnect(`${d.ip}:${d.port}`));
      el.appendChild(card);
    }
    initIcons(el);
  }

  function updateHostBanner(hosts) {
    const banner = document.getElementById("active-host-banner");
    if (!hosts || !hosts.length) {
      activeHostSessionId = null;
      banner.classList.add("hidden");
      return;
    }
    const h = hosts[0];
    activeHostSessionId = h.session_id;
    document.getElementById("host-banner-title").textContent = `${h.client_name} is connected to your desk`;
    document.getElementById("host-banner-meta").textContent = `Route: ${h.transport} · Fingerprint: ${h.fingerprint}`;
    banner.classList.remove("hidden");
  }

  function applyState(s) {
    state = s;
    document.getElementById("this-device-name").textContent = s.device_name || "My Computer";
    document.getElementById("my-desk-id").textContent = s.formatted_id || s.desk_id;
    document.getElementById("my-lan-ip").textContent = (s.lan_ips && s.lan_ips[0]) || "127.0.0.1";

    applyTheme(s.theme);
    selectedPreset = s.default_preset || "ultra";
    document.querySelectorAll(".preset-pill").forEach((b) => {
      b.classList.toggle("active", b.dataset.preset === selectedPreset);
    });

    const pwdStatus = document.getElementById("unattended-status-text");
    const pwdLabel = document.getElementById("quick-password-label");
    if (s.unattended_enabled) {
      pwdStatus.textContent = "Password active · Unattended login enabled";
      pwdLabel.textContent = "Change Password";
    } else {
      pwdStatus.textContent = "Prompt required for incoming requests";
      pwdLabel.textContent = "Set Password";
    }

    document.getElementById("perm-input").checked = Boolean(s.permissions?.allow_input);
    document.getElementById("perm-clipboard").checked = Boolean(s.permissions?.allow_clipboard);
    document.getElementById("perm-audio").checked = Boolean(s.permissions?.allow_audio);
    document.getElementById("perm-files").checked = Boolean(s.permissions?.allow_files);
    document.getElementById("internet-wireless-toggle").checked = Boolean(s.internet_wireless_enabled);
    if (s.internet_tunnel_status) {
      updateInternetTunnelUI(s.internet_tunnel_status);
    }

    updateRelayBadge(s.relay_connected, s.local_relay_running);
    renderSavedDesks(s.saved_desks || []);
    renderNearbyDesks(s.nearby_desks || []);
    updateHostBanner(s.active_hosts || []);
    modalMgr.syncSettings(s);
  }

  function updateRelayBadge(connected, localRelay) {
    const dot = document.getElementById("relay-dot");
    const txt = document.getElementById("relay-text");
    dot.classList.toggle("dot-online", Boolean(connected));
    dot.classList.toggle("dot-offline", !connected);
    if (currentWssUrl) {
      txt.textContent = "Online · Internet Wireless + LAN";
    } else if (connected) {
      txt.textContent = localRelay ? "Ready · Local Hub + LAN" : "Ready · Relay + LAN";
    } else {
      txt.textContent = "LAN Direct Ready (Relay offline)";
    }
  }

  function updateInternetTunnelUI(info) {
    const statusText = document.getElementById("internet-status-text");
    const shareRow = document.getElementById("internet-share-row");
    const qrBox = document.getElementById("internet-qr");
    const st = info.state || "off";
    currentWssUrl = st === "ready" ? (info.wss_url || "") : "";

    if (st === "ready" && currentWssUrl) {
      const invite = `swiftdesk://${currentWssUrl}|${state?.desk_id || ""}`;
      statusText.textContent = "Online anywhere · Ready for Android & remote laptops";
      shareRow.classList.remove("hidden");
      if (window.qrcode) {
        const qr = window.qrcode(0, "M");
        qr.addData(invite);
        qr.make();
        qrBox.innerHTML = qr.createSvgTag(3, 0);
      }
    } else if (st === "starting") {
      statusText.textContent = info.detail || "Connecting Internet Wireless gateway...";
      shareRow.classList.add("hidden");
    } else if (st === "error") {
      statusText.textContent = info.detail || "Internet gateway unavailable (LAN still works)";
      shareRow.classList.add("hidden");
    } else {
      statusText.textContent = "Enable to connect from anywhere (4G/5G/other Wi-Fi)";
      shareRow.classList.add("hidden");
    }
    updateRelayBadge(state?.relay_connected, state?.local_relay_running);
  }

  function startConnect(rawTarget, presetOverride = null) {
    const target = (rawTarget || "").trim();
    if (!target) {
      showError("Please enter a 9-digit Desk ID or IP address.");
      return;
    }
    document.getElementById("home-error").classList.add("hidden");
    const overlay = document.getElementById("connecting-overlay");
    overlay.classList.remove("hidden");
    document.getElementById("connecting-title").textContent = `Connecting to ${target}`;
    document.getElementById("connecting-subtitle").textContent = "Probing LAN Direct, P2P, and Relay routes...";
    if (window.anime && !window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
      window.anime({
        targets: "#connecting-ring",
        scale: [0.95, 1.12],
        duration: 750,
        direction: "alternate",
        loop: true,
        easing: "easeInOutSine",
      });
    }
    sendCmd({
      action: "connect",
      target,
      preset: presetOverride || selectedPreset,
      view_only: document.getElementById("view-only-toggle").checked,
    });
  }

  function connectLocalWS() {
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    ws = new WebSocket(`${proto}//${location.host}/local-ws`);
    ws.binaryType = "arraybuffer";

    ws.onopen = () => {
      const params = new URLSearchParams(location.search);
      const autoConnect = params.get("connect");
      if (autoConnect) {
        document.getElementById("remote-target-input").value = autoConnect;
        setTimeout(() => startConnect(autoConnect), 250);
      }
    };

    ws.onmessage = (ev) => {
      if (ev.data instanceof ArrayBuffer) {
        sessionCtrl.handleBinaryFrame(ev.data);
        return;
      }
      const msg = JSON.parse(ev.data);
      switch (msg.type) {
        case "state_snapshot":
          applyState(msg);
          break;
        case "relay_status":
          if (state) state.relay_connected = msg.connected;
          updateRelayBadge(msg.connected, state?.local_relay_running);
          break;
        case "internet_tunnel_status":
          updateInternetTunnelUI(msg);
          break;
        case "nearby_desks":
          renderNearbyDesks(msg.items || []);
          break;
        case "saved_desks":
          renderSavedDesks(msg.items || []);
          break;
        case "incoming_request":
          modalMgr.showIncoming(msg);
          break;
        case "incoming_request_expired":
          modalMgr.hideIncoming();
          break;
        case "password_required":
          document.getElementById("connecting-overlay").classList.add("hidden");
          modalMgr.showPasswordPrompt(msg);
          break;
        case "session_connecting":
          document.getElementById("connecting-subtitle").textContent = msg.status || "Connecting...";
          break;
        case "session_started":
          document.getElementById("connecting-overlay").classList.add("hidden");
          document.getElementById("reconnecting-banner").classList.add("hidden");
          sessionCtrl.startSession(msg);
          break;
        case "session_reconnecting":
          document.getElementById("reconnecting-text").textContent = msg.status || "Connection interrupted — reconnecting...";
          document.getElementById("reconnecting-banner").classList.remove("hidden");
          break;
        case "session_resumed":
          document.getElementById("reconnecting-banner").classList.add("hidden");
          document.getElementById("stat-route").textContent =
            msg.transport === "direct_lan" ? "LAN Direct" : msg.transport === "direct_ipv6" ? "IPv6 Direct" : msg.transport === "p2p_udp" ? "P2P UDP" : "Relay E2EE";
          sessionCtrl.showToast("Connection restored");
          break;
        case "video_config":
          sessionCtrl.configureVideo(msg);
          break;
        case "audio_config":
          if (msg.error) sessionCtrl.showToast(msg.error);
          else audioPlayer.configure(msg.sample_rate, msg.channels);
          break;
        case "host_stats":
          sessionCtrl.updateHostStats(msg);
          break;
        case "rtt_update":
          document.getElementById("stat-rtt").textContent = `${msg.rtt_ms} ms`;
          break;
        case "chat_message":
          sessionCtrl.appendChat(msg);
          break;
        case "file_list_remote":
          fileManager.handleRemoteListing(msg);
          break;
        case "file_progress":
          fileManager.updateProgress(msg);
          break;
        case "file_error":
          sessionCtrl.showToast(`File error: ${msg.error}`);
          break;
        case "session_error":
          sessionCtrl.stopSession();
          showError(msg.error || "Failed to connect.");
          break;
        case "session_closed":
          document.getElementById("reconnecting-banner").classList.add("hidden");
          sessionCtrl.stopSession();
          break;
        case "host_session_started":
          updateHostBanner([msg]);
          document.getElementById("chat-peer-label").textContent = `Chatting with ${msg.client_name}`;
          break;
        case "host_session_paused":
          document.getElementById("host-banner-meta").textContent = "Reconnecting with remote viewer...";
          break;
        case "host_session_resumed":
          document.getElementById("host-banner-meta").textContent = `Route: ${msg.transport} · Resumed`;
          break;
        case "host_session_ended":
          updateHostBanner([]);
          document.getElementById("chat-drawer").classList.add("hidden");
          break;
        case "host_chat_received":
          sessionCtrl.appendChat({ sender: msg.sender, text: msg.text, from_self: false });
          document.getElementById("chat-drawer").classList.remove("hidden");
          break;
        case "host_file_received":
          const toast = document.getElementById("host-toast");
          toast.textContent = `File received: ${msg.filename} (saved to Downloads/SwiftDesk)`;
          toast.classList.remove("hidden");
          setTimeout(() => toast.classList.add("hidden"), 3500);
          break;
      }
    };

    ws.onclose = () => {
      setTimeout(connectLocalWS, 1500);
    };
  }

  // UI Event Listeners
  document.getElementById("connect-form").addEventListener("submit", (e) => {
    e.preventDefault();
    startConnect(document.getElementById("remote-target-input").value);
  });

  document.getElementById("cancel-connect-btn").addEventListener("click", () => {
    document.getElementById("connecting-overlay").classList.add("hidden");
    sendCmd({ action: "disconnect" });
  });

  document.getElementById("dismiss-error-btn").addEventListener("click", () => {
    document.getElementById("home-error").classList.add("hidden");
  });

  document.getElementById("copy-id-btn").addEventListener("click", async () => {
    const rawId = state?.desk_id || document.getElementById("my-desk-id").textContent.replace(/\s+/g, "");
    try {
      await navigator.clipboard.writeText(rawId);
    } catch {}
    const btn = document.getElementById("copy-id-btn");
    const label = document.getElementById("copy-label");
    const icon = document.getElementById("copy-icon");
    label.textContent = "Copied!";
    icon.setAttribute("data-lucide", "check");
    initIcons(btn);
    if (window.anime && !window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
      window.anime({ targets: btn, scale: [1, 1.07, 1], duration: 260, easing: "easeOutBack" });
    }
    setTimeout(() => {
      label.textContent = "Copy ID";
      icon.setAttribute("data-lucide", "copy");
      initIcons(btn);
    }, 1500);
  });

  document.getElementById("internet-wireless-toggle").addEventListener("change", (e) => {
    sendCmd({ action: "toggle_internet_wireless", enabled: e.target.checked });
  });

  document.getElementById("copy-invite-btn").addEventListener("click", async () => {
    if (!currentWssUrl || !state?.desk_id) return;
    const invite = `swiftdesk://${currentWssUrl}|${state.desk_id}`;
    try {
      await navigator.clipboard.writeText(invite);
    } catch {}
    const label = document.getElementById("copy-invite-label");
    label.textContent = "Invite Copied!";
    setTimeout(() => { label.textContent = "Copy Internet Invite"; }, 1600);
  });

  document.getElementById("theme-toggle").addEventListener("click", () => {
    const next = document.documentElement.getAttribute("data-theme") === "dark" ? "light" : "dark";
    applyTheme(next);
    sendCmd({ action: "save_settings", theme: next });
  });

  document.querySelectorAll(".preset-pill").forEach((btn) => {
    btn.addEventListener("click", () => {
      selectedPreset = btn.dataset.preset;
      document.querySelectorAll(".preset-pill").forEach((b) => b.classList.remove("active"));
      btn.classList.add("active");
      if (window.anime && !window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
        window.anime({ targets: btn, scale: [0.95, 1], duration: 180, easing: "easeOutQuad" });
      }
    });
  });

  ["perm-input", "perm-clipboard", "perm-audio", "perm-files"].forEach((id) => {
    document.getElementById(id).addEventListener("change", () => {
      sendCmd({
        action: "save_settings",
        permissions: {
          allow_input: document.getElementById("perm-input").checked,
          allow_clipboard: document.getElementById("perm-clipboard").checked,
          allow_audio: document.getElementById("perm-audio").checked,
          allow_files: document.getElementById("perm-files").checked,
        },
      });
    });
  });

  document.getElementById("tab-saved").addEventListener("click", () => {
    activeTab = "saved";
    document.getElementById("tab-saved").classList.add("active");
    document.getElementById("tab-nearby").classList.remove("active");
    document.getElementById("saved-list").classList.remove("hidden");
    document.getElementById("nearby-list").classList.add("hidden");
  });

  document.getElementById("tab-nearby").addEventListener("click", () => {
    activeTab = "nearby";
    document.getElementById("tab-nearby").classList.add("active");
    document.getElementById("tab-saved").classList.remove("active");
    document.getElementById("nearby-list").classList.remove("hidden");
    document.getElementById("saved-list").classList.add("hidden");
  });

  document.getElementById("host-disconnect-btn").addEventListener("click", () => {
    if (activeHostSessionId) {
      sendCmd({ action: "end_host_session", session_id: activeHostSessionId });
    }
  });

  document.getElementById("host-chat-btn").addEventListener("click", () => {
    sessionCtrl.toggleDrawer("chat-drawer");
    document.getElementById("chat-input").focus();
  });

  initIcons();
  animateHomeEntrance();
  connectLocalWS();
})();
