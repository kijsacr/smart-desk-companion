# Changelog

## Unreleased — Share Hub, Clipboard Dock, Phone Tab & Pomodoro Rebuild

### Laptop (Caelestia Dashboard & Hub)
- Added `caelestia_dashboard/hub/smartdesk_hub.py` (Python 3 stdlib only) with streamed uploads, HTTP `Range` downloads, 7-day retention & orphan sweeper, long-poll `/api/poll`, loopback-only `/api/local/add` (reflink copy), and Wayland `wl-paste`/`wl-copy` clipboard bridge with SHA-256 echo suppression.
- Bound the hub strictly to `127.0.0.1` and the Tailscale IPv4 address (dynamic 10 s recheck; never `0.0.0.0` or LAN).
- Added stdlib `unittest` suite (`caelestia_dashboard/hub/test_smartdesk_hub.py`) and CLI helper `smartdesk-send`.
- Restructured Caelestia dashboard tabs to **Dashboard, Phone, Tasks, Share Hub, Media, Performance** (preserving `install-liquid-battery.sh` anchors).
- Created side-by-side **Phone** tab (`phone/PhoneTab.qml`: 55% `NotificationsPane.qml` with Snapchat ghost icon + 45% `ClipboardPane.qml`) and **Share Hub** tab (`sharehub/ShareHubTab.qml` with `DropArea`, `FileDialog`, Pair QR panel, and `caelestia shell sharehub open` IPC).
- Extracted desktop notification daemon to standalone `daemon/smartdesk_notifd.py` + `smartdesk-notifd.service`.
- Updated `caelestia_dashboard/install.sh` and `uninstall.sh` (with `--purge` and prerequisite checks).

### Phone (`:phone`)
- Added bottom navigation (`Tasks`, `Share Hub`, `Focus`) with deep-link support from widgets and notifications.
- Added Tailscale **Share Hub** screen, Android Keystore AES-256-GCM token encryption, strict `TailnetAddressValidator` (`100.64.0.0/10` / `*.ts.net`) OkHttp guard, `ShareToHubActivity` share-sheet target with streamed WorkManager uploads & outbox retry, background long-poll integrated into `PhonePresenceAndBatteryService` (paused in Performance Mode), and `ShareHubWidgetProvider`.
- Added two-way **Clipboard Auto-Sync**: laptop-to-phone apply + fallback notification, foreground capture, opt-in `READ_LOGS` background watcher, Quick Settings tile (`ClipboardSendTileService`), notification action, sensitive/8 KB filtering, and unit tests.
- Rebuilt **Pomodoro / Focus Timer** screen with glass liquid-fill circle, bottom-right concentric quarter-ring arc dials (outer minutes 0–59, inner hours 0–9) with `CLOCK_TICK` haptics & accessibility actions, corner play/pause/reset button, `AlarmManager.setAlarmClock` background alerts, settings sheet, and 2×1 `Chronometer` widget.

### Tablet (`:tablet`)
- Added display-only **Focus Layout** (`TabletFocusModeScreen.kt`) showing the smooth two-wave liquid timer circle (purple for Focus, cool teal for Breaks), compact Float clock, and Spotify music controls — respecting Pixel Shift, Night Schedule frame-rate throttling, GhostTouchMitigation, lifecycle pause, overlay precedence, and optional focus notification quieting.

### Shared (`:shared`)
- Added `TimerModelsAndLogic.kt`, `LiquidTimerCircle.kt`, `HubProtocolModels.kt`, and JUnit tests (`TimerLogicTest.kt`, `ClipboardSyncGuardTest.kt`, `TailnetAddressValidatorTest.kt`).
