# Smart Desk Companion

Multi-device companion system connecting your **Moto G67** (`:phone`), **Lenovo Yoga Tab 11** (`:tablet`), and **Arch Linux / Hyprland Caelestia desktop** (`caelestia_dashboard/`), plus the optional Windows `pc_agent` and `alexa-skill`.

See [ARCHITECTURE.md](ARCHITECTURE.md) for the full architecture, API summary, and security design.

---

## Features

- **Caelestia Top Dashboard:** Tabs in order **Dashboard, Phone (Notifications + Clipboard side by side), Tasks, Share Hub, Media, Performance**. Standalone desktop notification daemon (`smartdesk-notifd.service`) delivers alerts right after login without needing to open the dashboard.
- **Share Hub (Direct over Tailscale — No Cloud, No Firebase):** Send files between laptop and phone directly over Tailscale WireGuard (`smartdesk_hub.py`). Includes drag-and-drop / Add files / `smartdesk-send` on laptop, Android Share Sheet (**Send to Share Hub**) with streamed WorkManager uploads & outbox retries, and a home-screen widget.
- **Two-Way Clipboard Auto-Sync (Direct over Tailscale):** Wayland `wl-paste`/`wl-copy` bridge on the laptop with echo suppression; foreground capture, optional one-time ADB `READ_LOGS` auto-send, Quick Settings tile (**Send clipboard**), and notification action on the phone.
- **Pomodoro / Focus Timer (Phone & Tablet via Firebase):** Glass liquid-fill circle + corner concentric quarter-ring arc dials on the phone (plus 2×1 `Chronometer` widget), and a display-only Focus layout (liquid timer, music controls, clock) on the tablet.
- **Existing V7–V9 Features (unchanged):** Performance Mode (BLE + Firebase), OTP full-screen alerts, Timetable overlay, Smart Battery Protection, Night Schedule, Pixel Shift, Proximity Screen-Off, DND Music & Clock Mode, PC Resource Monitor, Alexa skill.

> **Note on Firebase HTTP 401:** The dashboard's existing Firebase REST calls for Notifications and Tasks may show `Offline (HTTP 401)` until RTDB security rules are updated (postponed). Share Hub and Clipboard Auto-Sync do not use Firebase at all.

---

## Tailscale Share Hub Setup

### 1. Laptop (Arch Linux / Hyprland)

Install Tailscale (and `wl-clipboard`, optionally `qrencode`), start `tailscaled`, and sign in:

```bash
sudo pacman -S tailscale wl-clipboard qrencode
sudo systemctl enable --now tailscaled
sudo tailscale up
tailscale ip -4   # should print a 100.x.y.z address
```

Install the Caelestia dashboard, hub service, notification daemon, and `smartdesk-send`:

```bash
./caelestia_dashboard/install.sh
killall quickshell; caelestia shell -d
```

Optional: re-apply the liquid battery tank animation afterwards:

```bash
./install-liquid-battery.sh
```

Verify the services are running:

```bash
systemctl --user status smartdesk-hub.service smartdesk-notifd.service
```

### 2. Phone (Moto G67)

1. Install the official **Tailscale** Android app from Google Play and sign in to the **same Tailscale account** as your laptop.
2. Build & install `:phone` from Android Studio (or Gradle).
3. Open **Smart Desk → Share Hub** (bottom navigation bar).
4. On your laptop dashboard, open the **Share Hub** tab and click **Pair phone** to view your Tailscale address (`100.x.y.z:8765`), auth token, and QR code.
5. Enter (or paste) the address and token on the phone and tap **Connect & Pair**.
6. Test by dropping a file onto the laptop's Share Hub tab (or running `smartdesk-send path/to/file.pdf`) — it will appear on the phone within seconds. Share a photo from your phone's share sheet to **Send to Share Hub** — it will appear on the laptop.

### 3. Optional: Background Phone-to-Laptop Clipboard Auto-Send (One-Time ADB Grant)

Because Android 10+ blocks background clipboard reads, phone-to-laptop sync works in three tiers:
1. **Foreground capture** (automatic whenever Smart Desk is open or gains focus).
2. **Quick Settings tile (`Send clipboard`) & notification action** (always works without ADB).
3. **Optional automatic background capture:** grant `READ_LOGS` once via ADB, then enable **"Send phone clipboard automatically"** inside **Share Hub → Sync & Pairing Settings**:

```bash
adb shell pm grant com.smartdesk.companion.phone android.permission.READ_LOGS
```

---

## Existing V7 Device Setup (Unchanged)

### Tablet: Enable Device Admin for Proximity Screen-Off
```bash
adb shell dpm set-active-admin com.smartdesk.companion.tablet/.receiver.TabletDeviceAdminReceiver
```

### Phone: Permissions & Battery Optimisation Exemption
Open **Smart Desk → Settings** on your Moto G67 and verify Notification Access, `RECEIVE_SMS`, and Battery Optimisation Exemption.

---

## Running Tests

```bash
# Laptop Share Hub & Clipboard Bridge unit tests (Python stdlib unittest)
python3 -m unittest discover -s caelestia_dashboard/hub -p "test_*.py" -v

# Android JVM unit tests (TimerLogicTest, ClipboardSyncGuardTest, TailnetAddressValidatorTest, OtpDetectorTest, BatteryProtectionStateMachineTest)
./gradlew :phone:testDebugUnitTest :tablet:testDebugUnitTest
```
