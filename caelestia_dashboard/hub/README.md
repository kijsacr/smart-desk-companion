# Smart Desk Hub (`smartdesk_hub.py`)

Lightweight Python 3 (standard library only) daemon that powers the **Share Hub** and **Clipboard Auto-Sync** directly between your laptop and phone over **Tailscale**. Nothing here uses Firebase or cloud storage.

## Files & Paths

- Installed binary: `~/.local/share/smartdesk/hub/smartdesk_hub.py`
- CLI helper: `~/.local/bin/smartdesk-send`
- Systemd user unit: `~/.config/systemd/user/smartdesk-hub.service`
- Config: `~/.config/smartdesk/hub.json` (auto-created on first run)
- Auth token: `~/.config/smartdesk/hub_token` (`0600`, auto-generated on first run)
- File store: `~/SmartDeskHub` (`files/<random-id>` mode `0600`, `.hub/state.json` atomic persistence)

## Networking & Security

- Binds **only** to `127.0.0.1:<port>` and the laptop's Tailscale IPv4 address (`tailscale ip -4`, validated against `100.64.0.0/10`). Never binds `0.0.0.0` or any LAN address.
- Polls `tailscale ip -4` every 10 seconds and dynamically binds/rebinds/unbinds the Tailscale listener if Tailscale starts, stops, or changes IP.
- Every endpoint requires `Authorization: Bearer <token>` (constant-time comparison), except `GET /api/health` which returns only `{"ok": true}`.
- Loopback-only endpoints (`/api/local/add`, `/api/local/settings`, `/api/local/status`) additionally reject any non-loopback peer with `403 Forbidden`.
- Never logs tokens or clipboard contents (only lengths and 8-character SHA-256 prefixes).

## Wayland Clipboard Bridge in `systemd --user`

A `systemd --user` service does not always inherit `WAYLAND_DISPLAY` at boot before the compositor starts. Two mechanisms ensure reliability:

1. `smartdesk-hub.service` is ordered `After=graphical-session.target` / `WantedBy=graphical-session.target`. On Hyprland, ensure your config imports the Wayland environment (most setups already have `exec-once = dbus-update-activation-environment --systemd WAYLAND_DISPLAY XDG_CURRENT_DESKTOP` or `systemctl --user import-environment WAYLAND_DISPLAY XDG_RUNTIME_DIR`).
2. As an automatic fallback, `WaylandClipboardBridge` checks `$XDG_RUNTIME_DIR/wayland-*` (or `/run/user/$UID/wayland-*`) if `WAYLAND_DISPLAY` is missing from its environment, and re-checks every 5 seconds until the Wayland socket appears.
3. If `wl-clipboard` or Wayland is unavailable, the clipboard bridge stays idle without crashing and file sync continues normally.

Echo suppression keeps a SHA-256 hash cache for 3.5 seconds after applying a remote (`origin:"phone"`) clip via `wl-copy` so local `wl-paste` polling never bounces the same clip back.

## API Summary

| Method & Path | Scope | Description |
|---|---|---|
| `GET /api/health` | Public (tailnet/loopback) | Returns `{"ok": true}` |
| `GET /api/items` | Auth | Returns `{rev, items}` newest first (capped at `maxItemsShown`) |
| `PUT /api/files?name=...&source=phone\|pc` | Auth | Streamed upload; requires `Content-Length`, checks `maxFileBytes` & free disk |
| `GET /api/files/<id>` | Auth | Streamed download with HTTP `Range` support and safe `Content-Disposition` |
| `DELETE /api/items/<id>` | Auth | Deletes file and metadata |
| `GET /api/poll?since=<rev>&timeout=25` | Auth | Long-poll; wakes immediately when global `rev > since` |
| `GET /api/clipboard` | Auth | Returns `{rev, autoSync, items}` |
| `POST /api/clipboard` | Auth | Adds `{text, origin}` (8 KB max, dedupes consecutive identical clips, 20 max unpinned, 24 h expiry) |
| `DELETE /api/clipboard/<id>` | Auth | Deletes one clip |
| `DELETE /api/clipboard` | Auth | Clears all clips |
| `POST /api/clipboard/<id>/pin` | Auth | Toggles pin (exempts clip from pruning and 24 h expiry) |
| `POST /api/local/add` | Auth + Loopback | Reflink-copies `{paths:[...]}` into the store |
| `POST /api/local/settings` | Auth + Loopback | Updates `clipboardAutoSync` in `hub.json` |
| `GET /api/local/status` | Auth + Loopback | Returns Tailscale status, bridge status, and store counts |

## Running Unit Tests

```bash
python3 -m unittest discover -s caelestia_dashboard/hub -p "test_*.py" -v
```
