# SwiftDesk — Free, Ultra-Fast Remote Desktop

![SwiftDesk Windows and Android Preview](./assets/preview.png)

SwiftDesk is a 100% free, open, hardware-accelerated remote desktop application for Windows designed for speed, low latency, and simple operation.

## Why SwiftDesk is Fast
- **DXGI Desktop Duplication (`dxcam`) + GDI Fallback**: Captures only changed frames at up to 60 FPS with minimal CPU usage.
- **Hardware H.264 Encoding & GPU Decoding**: Automatically selects `h264_nvenc` (NVIDIA), `h264_amf` (AMD), or `h264_qsv` (Intel QuickSync), falling back to zero-latency `libx264` (`preset=ultrafast, tune=zerolatency`), decoded directly on GPU via Edge WebView2 **WebCodecs `VideoDecoder`**.
- **4-Tier Smart Networking + Global 9-Digit ID Signaling**:
  1. **Direct LAN IPv4** (`TCP_NODELAY` WebSocket, sub-millisecond on local Wi-Fi/Ethernet + UDP auto-discovery).
  2. **Direct Public IPv6** (zero-relay peer-to-peer across cellular 4G/5G and IPv6 broadband).
  3. **STUN-Assisted P2P UDP Hole Punching** across NATs.
  4. **Encrypted Relay Hub & Automatic Internet Wireless Gateway** (`wss://` tunnel + `run_relay.py`) fallback when behind strict carrier NATs.
- **Zero-Config Internet Wireless + 35s Session Auto-Resume**: Connect **Laptop <-> Laptop**, **Mobile <-> Mobile**, and **Laptop <-> Mobile** directly via your 9-digit Desk ID (using encrypted signaling) or QR/invite link, with automatic 35-second session resume across brief network drops or app minimizing.
- **End-to-End Encrypted**: Ephemeral X25519 key exchange + HKDF-SHA256 + AES-256-GCM encryption on every session.

## Features Included
- 9-digit Desk ID + Local LAN Auto-Discovery ("Nearby on Wi-Fi / LAN")
- Interactive Accept/Reject popup with per-permission toggles (Control, Clipboard, Audio, Files)
- Unattended Access password (PBKDF2-HMAC-SHA256)
- Speed presets: **Ultra Speed (60 FPS)**, **Balanced (1080p)**, **Crisp Text**
- View-Only mode
- Multi-Monitor Switcher (Display 1, 2, or All Displays)
- Remote WASAPI System Audio streaming
- Bidirectional Clipboard Sync
- Dual-pane File Manager + Drag-and-Drop file upload onto the remote canvas
- End-to-end encrypted Live Chat + Quick Actions (`Task Manager`, `Show Desktop`, `Alt+Tab`, `Lock`, `Screenshot`, `Fullscreen`)
- Dark & Light theme with smooth `anime.js` transitions

## Quick Start

1. Install dependencies (if not already installed):
   ```powershell
   pip install -r requirements.txt
   ```
2. Run SwiftDesk Desktop App (or just double-click / tap [SwiftDesk.bat](SwiftDesk.bat)):
   ```powershell
   python run_swiftdesk.py
   ```
3. *(Optional)* Host your own Relay Hub on a server / VPS / LAN PC for Internet 9-digit ID connections:
   ```powershell
   python run_relay.py --host 0.0.0.0 --port 8765
   ```
   Then enter `ws://<your-server-ip>:8765` (or `wss://...`) in **Settings -> Relay Hub Server URL** on both PCs.

## Build Standalone Windows `.exe`
```powershell
python build_exe.py
```
Outputs `dist/SwiftDesk.exe` and `dist/SwiftDeskRelay.exe`.

## Android App (`android/` -> `SwiftDesk.apk`)
SwiftDesk includes a native Kotlin + Jetpack Compose + hardware `MediaCodec` H.264 Android app supporting **Android <-> Laptop**, **Laptop <-> Android**, and **Android <-> Android** connections over the exact same encrypted protocol:
- **Android controlling Laptop**: Hardware `MediaCodec` H.264 `SurfaceView` decoder, Trackpad mode (1-finger drag cursor, 1-finger tap left click, 2-finger tap right click, 2-finger scroll, pinch-to-zoom) or Direct Touch mode, soft keyboard typing, quick keys (`Ctrl`, `Alt`, `Win`, `Esc`, `Task Mgr`), `AudioTrack` streaming, remote file upload/download, and live chat.
- **Laptop controlling Android**: Streams the phone screen via `MediaProjection` + hardware `MediaCodec` H.264; enable **SwiftDesk Accessibility** on the phone to allow remote clicks, swipes, scrolling, Back, Home, and Recents from your Windows laptop.

### Install & Connect on Android
1. Copy `dist/SwiftDesk.apk` to your Android phone and install, or install over USB:
   ```powershell
   adb install -r dist/SwiftDesk.apk
   ```
2. **Same Wi-Fi / LAN**: Open SwiftDesk on both your laptop and phone — each device appears automatically under **Nearby Wi-Fi / LAN**, or connect using the displayed 9-digit ID / LAN IP.
3. **Over Internet Wireless (Works on 4G/5G Mobile Data & Anywhere!)**:
   - **9-Digit Desk ID**: Connect directly between **Laptop <-> Laptop**, **Mobile <-> Mobile**, and **Laptop <-> Mobile** by entering the remote 9-digit Desk ID (encrypted Global Signaling coordinates direct IPv6/STUN P2P or relays through the automatic Internet Wireless `wss://` tunnel).
   - **QR / Invite Link**: On Windows SwiftDesk, **Internet Wireless Link** starts automatically inside **This Desk** and displays a **QR Code** + **Copy Internet Invite** button. On Android, tap **Scan QR** or **Paste Link**.
   - **Minimize & Drop Protection**: Android keeps the network and screen-share/control session alive in the background with a foreground KeepAlive service, and both Windows and Android automatically resume dropped streams within a 35-second grace window without closing the session.
4. **Optional Permanent Cloud Relay (24/7 Fixed URL)**: Deploy [Dockerfile](Dockerfile) / [render.yaml](render.yaml) to Render/Railway/VPS, then set that `wss://` URL in **Settings -> Relay Hub URL** on all devices.

