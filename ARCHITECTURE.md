# Smart Desk Companion — Architecture

## System Overview

Smart Desk Companion spans three devices:
- **Phone (`:phone` — Moto G67):** Notification & SMS OTP relay, task manager, Performance Mode controller, **Share Hub** client & share-sheet target, **two-way clipboard sync**, and **Pomodoro / Focus timer** controller.
- **Tablet (`:tablet` — Lenovo Yoga Tab 11):** Always-on desk display (clock themes, tasks, notifications, OTP/Timetable/Battery/PC overlays, DND Music & Clock mode, Performance Mode sheet viewer, and **display-only Focus layout**).
- **Laptop (`caelestia_dashboard/` — Arch Linux / Hyprland / Quickshell Caelestia):** Top-of-screen dashboard (**Dashboard, Phone, Tasks, Share Hub, Media, Performance**), standalone desktop notification daemon (`smartdesk-notifd.service`), and the **Tailscale Share Hub & Clipboard daemon** (`smartdesk-hub.service`).

## Transport Split: Firebase vs Tailscale Hub

| Feature | Transport | Notes |
|---|---|---|
| Phone Notifications, OTPs, Tasks, Timetable, Clock Themes, Battery Automation, Proximity, Alexa, Performance Mode | **Firebase Realtime Database** (+ BLE GATT for Performance Mode) | Existing Firebase nodes untouched. Only new nodes: `timer/state` and `config/timer`. |
| **Pomodoro / Focus Timer** | **Firebase Realtime Database** (`timer/state`, `config/timer`) | Phone & tablet only. No dashboard tab or REST code. Uses `.info/serverTimeOffset` + `rev`-checked transactions. |
| **Share Hub (Files)** | **Direct HTTP over Tailscale** (`smartdesk_hub.py`) | Zero Firebase, zero cloud storage. Bound strictly to `127.0.0.1` + Tailscale IPv4. |
| **Clipboard Auto-Sync** | **Direct HTTP over Tailscale** (`smartdesk_hub.py`) | Zero Firebase. Wayland `wl-paste`/`wl-copy` bridge on laptop; 3-tier capture on phone. |

> **Known issue (postponed):** The Caelestia dashboard's existing Firebase REST reads (`NotificationsPane.qml`, `PhoneTasksTab.qml`, `smartdesk_notifd.py`) currently receive `Offline (HTTP 401)` under locked RTDB rules. Security rule changes are intentionally postponed; Share Hub and Clipboard do not depend on Firebase at all.

## Tailscale Hub Architecture

```
 Phone app (OkHttp + WorkManager)
   Share Hub screen, ShareToHubActivity,
   ShareHubWidgetProvider, Clipboard sync
          │
          │  HTTP over Tailscale WireGuard (100.64.0.0/10 or *.ts.net only)
          ▼
 smartdesk_hub.py  (Python 3 stdlib, systemd --user: smartdesk-hub.service)
   ├─ Bound ONLY to 127.0.0.1:<port> and <tailscale-ip>:<port>
   ├─ File store: ~/SmartDeskHub/files/<random-id> (0600) + .hub/state.json (atomic)
   ├─ Clipboard store: 20 items, 8 KB max, 24 h expiry, pin exemption
   ├─ Wayland bridge: wl-paste poll (700 ms) + wl-copy + 3.5 s SHA-256 echo suppression
   └─ Hourly sweeper: 7-day file retention, orphan cleanup, >24 h temp cleanup
          ▲
          │  Loopback HTTP (127.0.0.1:<port>) + Bearer token from ~/.config/smartdesk/hub_token
          │
 Caelestia Dashboard (Quickshell QML)
   ├─ Phone tab (55% NotificationsPane | 45% ClipboardPane)
   └─ Share Hub tab (DropArea, FileDialog, Pair QR panel, item actions)
```

### Hub HTTP API Summary

- `GET /api/health` — unauthenticated, returns `{"ok": true}` only.
- All other endpoints require `Authorization: Bearer <token>` (constant-time `hmac.compare_digest`).
- `GET /api/items` — `{rev, items}` newest first (capped at `maxItemsShown = 50`).
- `PUT /api/files?name=<name>&source=phone|pc` — streamed upload (64 KiB chunks) to `.hub/tmp/` then atomic rename; requires `Content-Length`, checks `maxFileBytes` (4 GiB) and free disk space.
- `GET /api/files/<id>` — streamed download with HTTP `Range` support (`206` / `416`) and safe RFC 5987 `Content-Disposition`.
- `DELETE /api/items/<id>` — deletes metadata and backing file.
- `GET /api/poll?since=<rev>&timeout=25` — long-poll waking immediately on any file or clipboard mutation.
- `GET /api/clipboard`, `POST /api/clipboard`, `DELETE /api/clipboard/<id>`, `DELETE /api/clipboard`, `POST /api/clipboard/<id>/pin`.
- **Loopback-only (`127.0.0.1` / `::1`, `403` otherwise):** `POST /api/local/add` (reflink copy), `POST /api/local/settings`, `GET /api/local/status`.

## Security Design

1. **No LAN exposure:** `smartdesk_hub.py` binds exclusively to `127.0.0.1` and the Tailscale IPv4 address validated against `100.64.0.0/10`. It re-checks `tailscale ip -4` every 10 s and unbinds/rebinds dynamically without ever binding `0.0.0.0`.
2. **Client-side Tailscale lock:** The phone app enables cleartext HTTP via `network_security_config.xml` (because Android XML cannot express `100.64.0.0/10` CIDR ranges), and enforces in an OkHttp interceptor (`TailnetAddressValidator`) that every Share Hub request targets ONLY `100.64.0.0/10` or `*.ts.net`.
3. **Encrypted token storage:** On Linux `~/.config/smartdesk/hub_token` is created `0600`. On Android the token is encrypted at rest using an `AndroidKeyStore` AES-256-GCM key (`HubPreferences`). Tokens and clipboard text are never logged.
4. **Filename & storage safety:** Client filenames containing `..`, path separators, control characters, or leading dots are rejected (`400`). Files are stored under random hex IDs (`0600`), and the hub never executes or interprets stored files.
5. **Clipboard privacy:** Android sensitive clips (`ClipDescription.EXTRA_IS_SENSITIVE`), non-text clips, and clips > 8 KB are never transmitted. All clipboard syncing and notifications pause automatically while Performance Mode is active.
6. **Foreground service discipline:** Phone background Share Hub & clipboard polling reuses the existing `PhonePresenceAndBatteryService` (`foregroundServiceType="dataSync"`) with exponential backoff up to 5 minutes when unreachable and pauses while Performance Mode is active.
