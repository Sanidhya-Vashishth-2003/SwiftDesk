# SwiftDesk Design System (`DESIGN.md`)

## 1. Aesthetic Contract
- **Product Tone**: Calm, ultra-fast remote desktop utility — AnyDesk clarity meets modern desktop precision. Zero visual clutter, immediate focal point on connecting or sharing your 9-digit Desk ID.
- **Typography**:
  - UI Sans: `'Inter', 'Segoe UI Variable', 'Segoe UI', system-ui, -apple-system, sans-serif`
  - Monospace (Desk IDs, IP addresses, live telemetry): `'JetBrains Mono', 'Cascadia Code', 'Consolas', monospace`
- **Layout Rhythm**: Strict `4px` / `8px` spacing scale (`4px`, `8px`, `12px`, `16px`, `24px`, `32px`).
- **Motion Contract (`anime.js`)**:
  - Snappy, purposeful animations (`160ms`–`280ms`, `easeOutExpo` / spring micro-interactions).
  - Respects `@media (prefers-reduced-motion: reduce)` and provides smooth transitions for view switching, card entrance, copy feedback, incoming call modal, and floating session toolbar.

## 2. Semantic Color Tokens

### Dark Theme (Default)
| Token | Value | Role / Contrast Notes |
| --- | --- | --- |
| `--bg-canvas` | `#0B1020` | App root background |
| `--bg-surface` | `#12192E` | Primary cards ("This Desk", "Remote Desk", drawers) |
| `--bg-surface-elevated` | `#1A2340` | Inputs, buttons, active tabs, dropdowns |
| `--bg-surface-hover` | `#222E52` | Hover state on interactive rows |
| `--border-subtle` | `rgba(148, 163, 184, 0.14)` | Card and panel dividers |
| `--border-strong` | `rgba(148, 163, 184, 0.28)` | Focused/elevated surfaces |
| `--text-primary` | `#F8FAFC` | Primary headings & IDs (`>14:1` on `--bg-surface`) |
| `--text-secondary` | `#CBD5E1` | Body labels (`>9:1` on `--bg-surface`) |
| `--text-muted` | `#94A3B8` | Captions & helper text (`>5.5:1` on `--bg-surface`) |
| `--accent-primary` | `#2563EB` | Primary CTA (`Connect`), white text `#FFFFFF` (`5.17:1` WCAG AA) |
| `--accent-hover` | `#1D4ED8` | Primary CTA hover |
| `--accent-soft` | `rgba(37, 99, 235, 0.16)` | Active badge/selection background |
| `--accent-text` | `#60A5FA` | Accent links/icons on dark surfaces |
| `--status-success` | `#10B981` | Online / Connected / Accept |
| `--status-warning` | `#F59E0B` | Relay fallback / Pending |
| `--status-danger` | `#EF4444` | Disconnect / Decline / Error |
| `--status-info` | `#06B6D4` | P2P / Hardware codec badge |
| `--ring-focus` | `0 0 0 3px rgba(59, 130, 246, 0.45)` | Keyboard `focus-visible` indicator |

### Light Theme
| Token | Value | Role / Contrast Notes |
| --- | --- | --- |
| `--bg-canvas` | `#F4F7FB` | App root background |
| `--bg-surface` | `#FFFFFF` | Primary cards |
| `--bg-surface-elevated` | `#EEF2F8` | Inputs and secondary buttons |
| `--bg-surface-hover` | `#E2E8F0` | Hover state on interactive rows |
| `--border-subtle` | `rgba(15, 23, 42, 0.10)` | Card dividers |
| `--border-strong` | `rgba(15, 23, 42, 0.22)` | Input borders |
| `--text-primary` | `#0F172A` | Primary headings & IDs (`>16:1`) |
| `--text-secondary` | `#334155` | Body labels (`>10:1`) |
| `--text-muted` | `#475569` | Captions (`>7:1`) |
| `--accent-primary` | `#2563EB` | Primary CTA (`5.17:1` with white text) |
| `--accent-hover` | `#1D4ED8` | Hover state |
| `--accent-soft` | `rgba(37, 99, 235, 0.10)` | Active badge/selection background |
| `--accent-text` | `#1D4ED8` | Accent links/icons on light surfaces (`6.7:1`) |

## 3. Screen Structure & States
1. **Home Workspace**:
   - **Top Bar**: Logo + live status badge + Theme Switch + Settings button.
   - **2-Card Hero**:
     - Left ("This Desk"): 9-digit Desk ID (`tabular-nums`), 1-click Copy, Local IP, Unattended Access password toggle & lock, quick permission chips.
     - Right ("Remote Desk"): Desk ID / IP input, `Connect` primary CTA, View-Only toggle, Speed Preset (`Ultra Speed`, `Balanced`, `Crisp Text`).
   - **Desk Directory**: Segmented switch between **Recent & Favorites** and **Nearby LAN Desks** (auto-discovered), with empty states & one-click connect.
2. **Active Remote Session**:
   - Full-bleed GPU-decoded remote display canvas (`tabindex="0"` for direct keyboard/mouse capture).
   - Auto-hiding floating top pill toolbar (pin toggle, monitor switcher, speed mode, audio toggle, clipboard sync, file manager, chat, quick actions, disconnect) + compact FPS/latency telemetry pill.
   - Slide-in **File Manager Drawer** (local & remote browse + upload/download + drag-and-drop) and **Chat Drawer**.
3. **Interactive Modals**:
   - **Incoming Connection Prompt**: Caller details, permission checkboxes, Accept / Decline.
   - **Password Prompt**: Unattended access verification with show/hide & inline error state.
   - **Settings Modal**: Display name, Relay Server URL, Default FPS/Codec preference, Unattended password setup.
