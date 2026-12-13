/**
 * Dual-pane File Manager & Drag-and-Drop Upload controller.
 */
class FileManagerUI {
  constructor(sendCmd) {
    this.sendCmd = sendCmd;
    this.localPath = "";
    this.localParent = "";
    this.remotePath = "";
    this.remoteParent = "";
    this.transfers = new Map();

    this.localListEl = document.getElementById("local-file-list");
    this.remoteListEl = document.getElementById("remote-file-list");
    this.localPathEl = document.getElementById("local-path-text");
    this.remotePathEl = document.getElementById("remote-path-text");
    this.localQuickEl = document.getElementById("local-quick-select");
    this.remoteQuickEl = document.getElementById("remote-quick-select");
    this.progressListEl = document.getElementById("transfer-progress-list");

    this._bindEvents();
  }

  _bindEvents() {
    document.getElementById("local-up-btn").addEventListener("click", () => {
      if (this.localParent) this.loadLocal(this.localParent);
    });
    document.getElementById("remote-up-btn").addEventListener("click", () => {
      if (this.remoteParent) this.loadRemote(this.remoteParent);
    });
    this.localQuickEl.addEventListener("change", (e) => {
      if (e.target.value) this.loadLocal(e.target.value);
    });
    this.remoteQuickEl.addEventListener("change", (e) => {
      if (e.target.value) this.loadRemote(e.target.value);
    });

    document.getElementById("manual-file-input").addEventListener("change", (e) => {
      const files = Array.from(e.target.files || []);
      for (const f of files) {
        this.uploadBrowserFile(f);
      }
      e.target.value = "";
    });
  }

  refreshBoth() {
    this.loadLocal(this.localPath);
    this.loadRemote(this.remotePath);
  }

  async loadLocal(path = "") {
    try {
      const resp = await fetch(`/api/local-files?path=${encodeURIComponent(path)}`);
      const data = await resp.json();
      if (data.error) return;
      this.localPath = data.path;
      this.localParent = data.parent || "";
      this.localPathEl.textContent = data.path;
      this._renderQuick(this.localQuickEl, data.quick || []);
      this._renderEntries(this.localListEl, data.entries || [], "local");
    } catch (err) {
      console.error("Failed loading local dir", err);
    }
  }

  loadRemote(path = "") {
    this.sendCmd({ action: "file_list_remote", path, req_id: String(Date.now()) });
  }

  handleRemoteListing(data) {
    this.remotePath = data.path || "";
    this.remoteParent = data.parent || "";
    this.remotePathEl.textContent = this.remotePath;
    this._renderQuick(this.remoteQuickEl, data.quick || []);
    this._renderEntries(this.remoteListEl, data.entries || [], "remote");
  }

  _renderQuick(selectEl, quick) {
    if (selectEl.options.length === quick.length + 1) return;
    selectEl.innerHTML = `<option value="">Jump to...</option>`;
    for (const q of quick) {
      const opt = document.createElement("option");
      opt.value = q.path;
      opt.textContent = q.name;
      selectEl.appendChild(opt);
    }
  }

  _formatSize(bytes) {
    if (!bytes) return "";
    if (bytes < 1024) return `${bytes} B`;
    if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
    if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
    return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
  }

  _renderEntries(container, entries, side) {
    container.innerHTML = "";
    if (!entries.length) {
      container.innerHTML = `<div class="empty-inline">Folder is empty</div>`;
      return;
    }
    for (const item of entries) {
      const row = document.createElement("div");
      row.className = "file-row";

      const nameWrap = document.createElement("div");
      nameWrap.className = "file-row-name";
      nameWrap.innerHTML = `<i data-lucide="${item.is_dir ? "folder" : "file"}"></i><span></span>`;
      nameWrap.querySelector("span").textContent = item.name;

      const metaWrap = document.createElement("div");
      metaWrap.className = "file-row-meta";
      if (!item.is_dir) {
        const sizeSpan = document.createElement("span");
        sizeSpan.textContent = this._formatSize(item.size);
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "btn btn-secondary btn-sm";
        btn.textContent = side === "local" ? "Send" : "Get";
        btn.addEventListener("click", (ev) => {
          ev.stopPropagation();
          if (side === "local") {
            this.sendCmd({ action: "file_upload_local", local_path: item.path, dest_dir: this.remotePath });
          } else {
            this.sendCmd({ action: "file_download_remote", path: item.path });
          }
        });
        metaWrap.append(sizeSpan, btn);
      }

      row.addEventListener("click", () => {
        if (item.is_dir) {
          if (side === "local") this.loadLocal(item.path);
          else this.loadRemote(item.path);
        }
      });

      row.append(nameWrap, metaWrap);
      container.appendChild(row);
    }
    if (window.lucide) window.lucide.createIcons({ root: container });
  }

  async uploadBrowserFile(file) {
    const form = new FormData();
    form.append("file", file);
    form.append("dest_dir", this.remotePath || "");
    try {
      await fetch("/api/upload-file", { method: "POST", body: form });
    } catch (err) {
      console.error("Upload failed", err);
    }
  }

  updateProgress(msg) {
    this.transfers.set(msg.transfer_id, msg);
    this.progressListEl.innerHTML = "";
    const recent = Array.from(this.transfers.values()).slice(-4).reverse();
    for (const tr of recent) {
      const pct = tr.total > 0 ? Math.min(100, Math.round((tr.received / tr.total) * 100)) : 100;
      const item = document.createElement("div");
      item.className = "transfer-item";
      item.innerHTML = `
        <div style="display:flex;justify-content:space-between;gap:8px;">
          <span>${tr.direction === "upload" ? "↑" : "↓"} ${tr.filename}</span>
          <span>${tr.done ? (tr.direction === "download" ? "Saved to Downloads/SwiftDesk" : "Sent") : pct + "%"}</span>
        </div>
        <div class="transfer-bar-track"><div class="transfer-bar-fill" style="width:${pct}%"></div></div>
      `;
      this.progressListEl.appendChild(item);
    }
    if (msg.done && msg.direction === "upload") {
      this.loadRemote(this.remotePath);
    }
  }
}

window.FileManagerUI = FileManagerUI;
