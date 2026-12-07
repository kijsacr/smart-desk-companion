# Smart Desk Companion — Caelestia Dashboard & Tailscale Hub

Integrates **Phone** (Notifications + Clipboard Dock), **Tasks**, and **Share Hub** into your laptop's **Caelestia / Quickshell** top-of-screen dashboard, alongside two `systemd --user` background services.

---

## Dashboard Tabs

Final tab order in `Content.qml`:
1. **Dashboard** (`dashboard`)
2. **Phone** (`smartphone`) — side-by-side layout (fixed `840×420` to prevent resize jank):
   - **Left (55%) — `phone/NotificationsPane.qml`:** Live Firebase notification feed (cards, vector app badges including yellow Snapchat ghost, OTP highlighting, dismiss single/all, refresh).
   - **Right (45%) — `phone/ClipboardPane.qml`:** Live Tailscale hub clipboard history via `127.0.0.1` long-poll with origin badges, Copy (`wl-copy`), Pin, Delete, Clear all, and Auto-sync toggle.
3. **Tasks** (`task_alt`) — `PhoneTasksTab.qml` (unchanged Firebase task & deadline manager).
4. **Share Hub** (`share`) — `sharehub/ShareHubTab.qml` (drop zone, **Add files** chooser, **Pair phone** panel with address/token/`qrencode` QR, item list with Open / Save to `~/Downloads/SmartDesk/` / Show folder / Delete; long-polls only while visible).
5. **Media** (`queue_music`)
6. **Performance** (`speed`) — keeps the `readonly property real nonAnimWidth:` and `Performance {}` anchors intact for `../install-liquid-battery.sh`.

*(No standalone Notifications tab, no Focus/Pomodoro tab; Weather stays commented out as in stock Caelestia.)*

---

## Background Services

- **`hub/smartdesk_hub.py` (`smartdesk-hub.service`):** Python 3 stdlib Share Hub & Wayland clipboard bridge. Bound strictly to `127.0.0.1` and Tailscale IPv4 (`tailscale ip -4`). See [hub/README.md](hub/README.md).
- **`daemon/smartdesk_notifd.py` (`smartdesk-notifd.service`):** Standalone desktop notification watcher extracted from the old notifications tab so desktop alerts arrive after login even without opening the dashboard.

---

## Sending Files & Drag-and-Drop on Hyprland

Because Hyprland's layer-shell top-hover trigger may not open the dashboard while a file drag is already in progress, multiple send paths are provided:

1. **Direct drag-and-drop:** Open/pin the dashboard on the Share Hub tab first, then drop files onto the dashed drop zone (`DropArea` converts `file://` URLs and calls `POST /api/local/add`).
2. **Keyboard shortcut / IPC command:** Open the dashboard directly onto Share Hub (bind this in `hyprland.conf` if desired):
   ```bash
   caelestia shell sharehub open
   # Or jump straight to the Phone tab:
   caelestia shell sharehub openPhone
   ```
3. **Add files button:** Native Caelestia `FileDialog` right inside the Share Hub tab.
4. **CLI helper (`smartdesk-send`):** Installed to `~/.local/bin/smartdesk-send` (can also be wired into Dolphin/Thunar/Nautilus custom actions as "Send to Share Hub"):
   ```bash
   smartdesk-send ~/Downloads/report.pdf ~/Pictures/photo.png
   ```

---

## Installation & Uninstall

Run from the repository root:

```bash
./caelestia_dashboard/install.sh
killall quickshell; caelestia shell -d
```

To uninstall (stops/removes user units, restores `Content.qml.bak`; preserves `~/SmartDeskHub` and `~/.config/smartdesk` unless `--purge` is passed):

```bash
./caelestia_dashboard/uninstall.sh
# Or also delete ~/SmartDeskHub and hub config:
./caelestia_dashboard/uninstall.sh --purge
```
