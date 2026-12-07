#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SYSTEM_DASH_DIR="/etc/xdg/quickshell/caelestia/modules/dashboard"
USER_DASH_DIR="${HOME}/.config/quickshell/caelestia/modules/dashboard"
SHARE_DIR="${HOME}/.local/share/smartdesk"
BIN_DIR="${HOME}/.local/bin"
SYSTEMD_USER_DIR="${HOME}/.config/systemd/user"

SKIP_SYSTEMD=0
for arg in "$@"; do
    case "$arg" in
        --skip-systemd) SKIP_SYSTEMD=1 ;;
    esac
done

# ---------------------------------------------------------------- Prerequisites check (report only; never auto-install)
echo "Checking prerequisites..."
MISSING_REQUIRED=0

if ! command -v python3 >/dev/null 2>&1; then
    echo "  [MISSING - required] python3"
    echo "    Install on Arch: sudo pacman -S python"
    MISSING_REQUIRED=1
else
    echo "  [OK] python3 ($(python3 --version 2>&1))"
fi

if ! command -v wl-paste >/dev/null 2>&1 || ! command -v wl-copy >/dev/null 2>&1; then
    echo "  [MISSING - recommended] wl-clipboard (wl-paste / wl-copy needed for laptop clipboard sync)"
    echo "    Install on Arch: sudo pacman -S wl-clipboard"
else
    echo "  [OK] wl-clipboard"
fi

if ! command -v tailscale >/dev/null 2>&1; then
    echo "  [MISSING - required for phone sync] tailscale"
    echo "    Install on Arch: sudo pacman -S tailscale && sudo systemctl enable --now tailscaled && sudo tailscale up"
else
    TS_IP="$(tailscale ip -4 2>/dev/null | head -n1 || true)"
    if [ -n "$TS_IP" ]; then
        echo "  [OK] tailscale logged in ($TS_IP)"
    else
        echo "  [WARNING] tailscale is installed but not logged in / not running."
        echo "    Start & sign in: sudo systemctl enable --now tailscaled && sudo tailscale up"
    fi
fi

if ! command -v qrencode >/dev/null 2>&1; then
    echo "  [OPTIONAL] qrencode not found (Pair phone panel will show address + token without QR)"
    echo "    Install on Arch: sudo pacman -S qrencode"
else
    echo "  [OK] qrencode"
fi

if [ "$MISSING_REQUIRED" -ne 0 ]; then
    echo "Aborting: install required prerequisites above and re-run."
    exit 1
fi

# ---------------------------------------------------------------- Locate Caelestia dashboard dir
if [ -d "$USER_DASH_DIR" ]; then
    TARGET_DIR="$USER_DASH_DIR"
    USE_SUDO=""
elif [ -d "$SYSTEM_DASH_DIR" ]; then
    TARGET_DIR="$SYSTEM_DASH_DIR"
    if [ "$(id -u)" -ne 0 ]; then
        USE_SUDO="sudo"
    else
        USE_SUDO=""
    fi
else
    echo "Error: Could not find Caelestia dashboard directory at:"
    echo "  - $USER_DASH_DIR"
    echo "  - $SYSTEM_DASH_DIR"
    exit 1
fi

echo
echo "Installing Smart Desk Companion Caelestia dashboard into: $TARGET_DIR"

if [ -f "$TARGET_DIR/Content.qml" ] && [ ! -f "$TARGET_DIR/Content.qml.bak" ]; then
    echo "Backing up original Content.qml -> Content.qml.bak"
    $USE_SUDO cp "$TARGET_DIR/Content.qml" "$TARGET_DIR/Content.qml.bak"
fi

# Copy top-level dashboard QML files
for qml_file in \
    Content.qml \
    Dash.qml \
    Media.qml \
    Performance.qml \
    PhoneTasksTab.qml \
    Tabs.qml \
    WeatherTab.qml \
    Wrapper.qml; do
    if [ -f "$SCRIPT_DIR/$qml_file" ]; then
        $USE_SUDO cp "$SCRIPT_DIR/$qml_file" "$TARGET_DIR/$qml_file"
    fi
done

# Remove stale top-level PhoneNotificationsTab.qml (moved to phone/NotificationsPane.qml)
$USE_SUDO rm -f "$TARGET_DIR/PhoneNotificationsTab.qml"

# Copy dashboard sub-modules (dash, media, performance, phone, sharehub)
for subdir in dash media performance phone sharehub; do
    if [ -d "$SCRIPT_DIR/$subdir" ]; then
        $USE_SUDO mkdir -p "$TARGET_DIR/$subdir"
        $USE_SUDO cp -r "$SCRIPT_DIR/$subdir/"* "$TARGET_DIR/$subdir/"
    fi
done

# ---------------------------------------------------------------- Install hub, notifd, CLI helper, and systemd user units
echo "Installing hub server & desktop notification daemon to: $SHARE_DIR"
mkdir -p "$SHARE_DIR/hub" "$BIN_DIR" "$SYSTEMD_USER_DIR"

install -m 0755 "$SCRIPT_DIR/hub/smartdesk_hub.py" "$SHARE_DIR/hub/smartdesk_hub.py"
install -m 0755 "$SCRIPT_DIR/daemon/smartdesk_notifd.py" "$SHARE_DIR/smartdesk_notifd.py"
install -m 0755 "$SCRIPT_DIR/hub/smartdesk-send" "$BIN_DIR/smartdesk-send"

install -m 0644 "$SCRIPT_DIR/hub/smartdesk-hub.service" "$SYSTEMD_USER_DIR/smartdesk-hub.service"
install -m 0644 "$SCRIPT_DIR/daemon/smartdesk-notifd.service" "$SYSTEMD_USER_DIR/smartdesk-notifd.service"

# Stop any legacy embedded notification daemon from older dashboard versions
pkill -f "smartdesk_notif_daemon.lock" 2>/dev/null || true

if [ "$SKIP_SYSTEMD" -eq 0 ] && command -v systemctl >/dev/null 2>&1; then
    echo "Enabling and restarting systemd user services..."
    systemctl --user import-environment WAYLAND_DISPLAY XDG_RUNTIME_DIR 2>/dev/null || true
    if systemctl --user daemon-reload 2>/dev/null; then
        systemctl --user enable smartdesk-hub.service smartdesk-notifd.service
        systemctl --user restart smartdesk-hub.service smartdesk-notifd.service
    else
        echo "  [NOTE] Could not talk to systemd --user bus. Run manually in your graphical session:"
        echo "    systemctl --user daemon-reload"
        echo "    systemctl --user enable --now smartdesk-hub.service smartdesk-notifd.service"
    fi
fi

echo
echo "Done! Installed:"
echo "  - Dashboard tabs: Dashboard, Phone (Notifications + Clipboard), Tasks, Share Hub, Media, Performance"
echo "  - Hub service:    smartdesk-hub.service (~/.local/share/smartdesk/hub/smartdesk_hub.py)"
echo "  - Notif daemon:   smartdesk-notifd.service (~/.local/share/smartdesk/smartdesk_notifd.py)"
echo "  - CLI helper:     ~/.local/bin/smartdesk-send"
echo
echo "Reload Quickshell / Caelestia to apply:"
echo "  killall quickshell; caelestia shell -d"
echo "Optional: re-apply the liquid battery tank animation:"
echo "  ./install-liquid-battery.sh"
