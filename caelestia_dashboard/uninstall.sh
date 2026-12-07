#!/usr/bin/env bash
set -euo pipefail

SYSTEM_DASH_DIR="/etc/xdg/quickshell/caelestia/modules/dashboard"
USER_DASH_DIR="${HOME}/.config/quickshell/caelestia/modules/dashboard"
SHARE_DIR="${HOME}/.local/share/smartdesk"
BIN_DIR="${HOME}/.local/bin"
SYSTEMD_USER_DIR="${HOME}/.config/systemd/user"
HUB_STORE_DIR="${HOME}/SmartDeskHub"
CONFIG_DIR="${HOME}/.config/smartdesk"

PURGE=0
SKIP_SYSTEMD=0
for arg in "$@"; do
    case "$arg" in
        --purge) PURGE=1 ;;
        --skip-systemd) SKIP_SYSTEMD=1 ;;
    esac
done

# ---------------------------------------------------------------- Stop & remove systemd user services
if [ "$SKIP_SYSTEMD" -eq 0 ] && command -v systemctl >/dev/null 2>&1; then
    systemctl --user disable --now smartdesk-hub.service smartdesk-notifd.service 2>/dev/null || true
fi

rm -f "$SYSTEMD_USER_DIR/smartdesk-hub.service" "$SYSTEMD_USER_DIR/smartdesk-notifd.service"

if [ "$SKIP_SYSTEMD" -eq 0 ] && command -v systemctl >/dev/null 2>&1; then
    systemctl --user daemon-reload 2>/dev/null || true
fi

rm -rf "$SHARE_DIR"
rm -f "$BIN_DIR/smartdesk-send"
pkill -f "smartdesk_notif_daemon.lock" 2>/dev/null || true

# ---------------------------------------------------------------- Restore Caelestia dashboard files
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
    echo "Warning: Could not find Caelestia dashboard directory; removed user services only."
    TARGET_DIR=""
fi

if [ -n "$TARGET_DIR" ]; then
    echo "Restoring original Caelestia dashboard in: $TARGET_DIR"
    if [ -f "$TARGET_DIR/Content.qml.bak" ]; then
        $USE_SUDO mv "$TARGET_DIR/Content.qml.bak" "$TARGET_DIR/Content.qml"
    fi
    $USE_SUDO rm -f "$TARGET_DIR/PhoneNotificationsTab.qml" "$TARGET_DIR/PhoneTasksTab.qml"
    $USE_SUDO rm -rf "$TARGET_DIR/phone" "$TARGET_DIR/sharehub"
fi

if [ "$PURGE" -eq 1 ]; then
    echo "Purging Share Hub store ($HUB_STORE_DIR) and hub config ($CONFIG_DIR)..."
    rm -rf "$HUB_STORE_DIR" "$CONFIG_DIR"
else
    echo "Kept $HUB_STORE_DIR and $CONFIG_DIR (pass --purge to delete them)."
fi

echo "Restored! Reload Quickshell / Caelestia to apply:"
echo "  killall quickshell; caelestia shell -d"
