#!/usr/bin/env bash
# Liquid battery tank for the Caelestia Performance tab (Smart Desk Companion).
#
#   ./install.sh               install (safe to re-run)
#   ./install.sh --uninstall   restore the originals from the backups made on install
#
# Self-contained: the two new QML files are embedded below. Existing files are backed up
# next to themselves as *.liquid.bak (your Content.qml.bak from the main installer is not touched).
set -euo pipefail

SYSTEM_DASH_DIR="/etc/xdg/quickshell/caelestia/modules/dashboard"
USER_DASH_DIR="${HOME}/.config/quickshell/caelestia/modules/dashboard"

if [ -d "$USER_DASH_DIR" ]; then
    TARGET_DIR="$USER_DASH_DIR"
    USE_SUDO=""
elif [ -d "$SYSTEM_DASH_DIR" ]; then
    TARGET_DIR="$SYSTEM_DASH_DIR"
    if [ "$(id -u)" -ne 0 ]; then USE_SUDO="sudo"; else USE_SUDO=""; fi
else
    echo "Error: Could not find the Caelestia dashboard directory at:"
    echo "  - $USER_DASH_DIR"
    echo "  - $SYSTEM_DASH_DIR"
    exit 1
fi

FILES=("Content.qml" "Performance.qml" "performance/BatteryTank.qml")

# ---------------------------------------------------------------- uninstall
if [ "${1:-}" = "--uninstall" ]; then
    echo "Restoring original dashboard files in: $TARGET_DIR"
    restored=0
    for f in "${FILES[@]}"; do
        if [ -f "$TARGET_DIR/$f.liquid.bak" ]; then
            $USE_SUDO mv "$TARGET_DIR/$f.liquid.bak" "$TARGET_DIR/$f"
            echo "  restored $f"
            restored=1
        fi
    done
    $USE_SUDO rm -f "$TARGET_DIR/performance/LiquidFill.qml"
    [ "$restored" -eq 1 ] || echo "  (no backups found, nothing to restore)"
    echo "Done. Reload Quickshell to apply:  killall quickshell; caelestia shell -d"
    exit 0
fi

# ---------------------------------------------------------------- checks
command -v python3 >/dev/null || { echo "Error: python3 is required."; exit 1; }
for f in "Content.qml" "Performance.qml" "performance/BatteryTank.qml"; do
    [ -f "$TARGET_DIR/$f" ] || { echo "Error: $TARGET_DIR/$f not found. Is the Caelestia dashboard installed?"; exit 1; }
done

echo "Installing liquid battery tank into: $TARGET_DIR"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# ---------------------------------------------------------------- new files
cat > "$WORK/LiquidFill.qml" <<'LIQUIDFILL_EOF'
pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Shapes

// Low-power liquid fill, built from core QtQuick + QtQuick.Shapes only.
//
// Design notes:
//  - The two wave strips are static polylines, built once (and only rebuilt if the width changes).
//  - The flow is one looping 0..1 number per wave. A strip is shifted by exactly one wavelength
//    over that loop, and the wave is exactly periodic, so the wrap-around is seamless: the surface
//    never jumps, stalls or restarts.
//  - No offscreen layers and no render-thread animators, so nothing here fights with the
//    ClippingRectangle that rounds the tank's corners.
//  - `running` is false whenever the tab is not on screen, which stops both loops and lets the
//    scene graph go completely idle.
Item {
    id: root

    // --- Inputs -------------------------------------------------------------
    property real target: 0            // real battery level, 0..1
    property bool running: false       // true only while the tab is on screen
    property color frontColour: "#6750A4"
    property color backColour: "#9A82DB"
    property real amplitude: 5         // front wave crest height in px
    property int fillDuration: 2200    // ms for the fill-from-zero when the tab opens
    property int fillDelay: 200        // ms to let the dashboard finish sliding in first
    property int frontPeriodMs: 4200   // time for the front wave to flow one wavelength
    property int backPeriodMs: 6600

    // --- Outputs ------------------------------------------------------------
    readonly property real surfaceY: height * (1 - level)   // mean liquid surface, in local coords

    // --- Internals ----------------------------------------------------------
    property real progress: 0
    property real smoothTarget: target

    readonly property real level: Math.max(0, Math.min(1, smoothTarget * progress))
    // Ease the ripples out near empty and full so the surface goes flat at the extremes.
    readonly property real edgeFactor: Math.max(0, Math.min(1, Math.min(level, 1 - level) / 0.1))
    // A little extra slosh while the tank is filling, settling as it completes.
    readonly property real waveScale: edgeFactor * (1 + 0.5 * (1 - progress))

    Behavior on smoothTarget {
        NumberAnimation {
            duration: 900
            easing.type: Easing.OutCubic
        }
    }

    SequentialAnimation {
        id: fillAnim

        PauseAnimation {
            duration: root.fillDelay
        }

        NumberAnimation {
            target: root
            property: "progress"
            from: 0
            to: 1
            duration: root.fillDuration
            easing.type: Easing.OutCubic
        }
    }

    function restartFill(): void {
        fillAnim.stop();
        progress = 0;
        fillAnim.start();
    }

    onRunningChanged: {
        if (running)
            restartFill();
    }

    Component.onCompleted: {
        if (running)
            restartFill();
        else
            progress = 1;
    }

    // Back layer first (lighter, slower, flowing the other way), then the front layer.
    WaveLayer {
        colour: root.backColour
        amp: root.amplitude * 1.25
        lambda: Math.max(60, root.width * 1.4)
        periodMs: root.backPeriodMs
        reverse: true
        phase: 1.7
    }

    WaveLayer {
        colour: root.frontColour
        amp: root.amplitude
        lambda: Math.max(60, root.width)
        periodMs: root.frontPeriodMs
        reverse: false
        phase: 0
    }

    component WaveLayer: Item {
        id: wl

        required property color colour
        required property real amp
        required property real lambda
        required property int periodMs
        required property bool reverse
        required property real phase

        // The wave's lowest point. Everything below is a plain rectangle.
        readonly property real bottomY: root.height * (1 - root.level) + amp * root.waveScale

        // One closed polygon: a sine edge across the top, flat along the bottom. Built once.
        readonly property var points: {
            const w = root.width + lambda;
            const step = lambda / 40;
            const pts = [];
            for (let x = 0; x < w; x += step)
                pts.push(Qt.point(x, amp - amp * Math.sin(2 * Math.PI * x / lambda + phase)));
            pts.push(Qt.point(w, amp - amp * Math.sin(2 * Math.PI * w / lambda + phase)));
            pts.push(Qt.point(w, 2 * amp));
            pts.push(Qt.point(0, 2 * amp));
            return pts;
        }

        anchors.fill: parent

        Rectangle {
            y: wl.bottomY - 1
            width: parent.width
            height: Math.max(0, root.height - y + 1)
            color: wl.colour
        }

        // Flow position, 0..1 = one wavelength. Loops forever while `running`.
        property real flow: 0

        NumberAnimation on flow {
            from: 0
            to: 1
            duration: wl.periodMs
            loops: Animation.Infinite
            running: root.running
        }

        Shape {
            id: strip

            x: wl.reverse ? -wl.lambda * (1 - wl.flow) : -wl.lambda * wl.flow
            y: wl.bottomY - 2 * wl.amp
            width: root.width + wl.lambda
            height: 2 * wl.amp

            transform: Scale {
                origin.y: strip.height
                yScale: root.waveScale
            }

            // Smooth, anti-aliased edges where the Qt version supports it (6.6+); harmless otherwise.
            Component.onCompleted: {
                if (Shape.CurveRenderer !== undefined)
                    preferredRendererType = Shape.CurveRenderer;
            }

            ShapePath {
                fillColor: wl.colour
                strokeWidth: -1

                PathPolyline {
                    path: wl.points
                }
            }
        }
    }
}
LIQUIDFILL_EOF

cat > "$WORK/BatteryTank.qml" <<'BATTERYTANK_EOF'
import QtQuick
import QtQuick.Layouts
import Quickshell.Services.UPower
import Caelestia.Config
import Caelestia.I18n
import Caelestia.Services
import qs.components
import qs.services
import qs.utils

StyledClippingRect {
    id: root

    // True only while the Performance tab is on screen; drives the fill-in and the flowing waves.
    property bool tabActive: false

    color: Colours.palette.m3secondaryContainer
    radius: Tokens.rounding.large

    implicitWidth: Config.dashboard.performance.showCpu || (Config.dashboard.performance.showGpu && Gpu.type !== GpuType.None) || Config.dashboard.performance.showStorage || Config.dashboard.performance.showMemory ? Tokens.sizes.dashboard.perfBattWidth : Tokens.sizes.dashboard.perfBattWidthSingle
    implicitHeight: Tokens.sizes.dashboard.perfBattHeight

    Contents {
        id: layout

        anchors.fill: parent
        anchors.margins: Tokens.padding.medium

        accentColour: Colours.palette.m3primary
        textColour: Colours.palette.m3onSurface
        subTextColour: Colours.palette.m3onSurfaceVariant
    }

    LiquidFill {
        id: liquid

        anchors.fill: parent

        target: UPower.displayDevice.percentage
        running: root.tabActive

        frontColour: Colours.palette.m3secondary
        backColour: Qt.tint(Colours.palette.m3secondaryContainer, Qt.alpha(Colours.palette.m3secondary, 0.45))
    }

    // The same contents again in the "on liquid" colours, revealed only below the liquid surface.
    Item {
        y: liquid.surfaceY
        width: parent.width
        height: parent.height - y
        clip: true

        Contents {
            anchors.left: parent.left
            anchors.right: parent.right
            anchors.bottom: parent.bottom
            anchors.margins: layout.anchors.margins
            height: layout.height

            accentColour: Colours.palette.m3primaryContainer
            textColour: Colours.palette.m3onSecondary
            subTextColour: Colours.palette.m3secondaryContainer
        }
    }

    component Contents: ColumnLayout {
        id: contents

        required property color accentColour
        required property color textColour
        required property color subTextColour
        readonly property bool charging: [UPowerDeviceState.Charging, UPowerDeviceState.FullyCharged, UPowerDeviceState.PendingCharge].includes(UPower.displayDevice.state)

        spacing: 0

        MaterialIcon {
            Layout.leftMargin: -Tokens.padding.extraSmall
            text: "battery_full"
            color: contents.accentColour
            fontStyle: Tokens.font.icon.large
        }

        StyledText {
            Layout.fillWidth: true
            text: Tr.tr("Battery")
            color: contents.textColour
            font: Tokens.font.body.medium
        }

        Item {
            Layout.fillHeight: true
        }

        StyledText {
            Layout.alignment: Qt.AlignRight
            text: {
                if (UPower.displayDevice.state === UPowerDeviceState.FullyCharged)
                    return Tr.trCtx("Full", "battery state");

                if (contents.charging)
                    return Tr.trCtx("Charging", "battery state");

                const s = UPower.displayDevice.timeToEmpty;
                if (s === 0)
                    return "...";

                const hr = Math.floor(s / 3600);
                const min = Math.floor((s % 3600) / 60);
                if (hr > 0)
                    // TRANSLATORS: %1 = hours, %2 = minutes
                    return Tr.trCtx("%1h %2m", "battery time remaining").arg(hr).arg(min);

                // TRANSLATORS: %1 = minutes
                return Tr.trCtx("%1m", "battery time remaining").arg(min);
            }
            color: contents.subTextColour
            font: Tokens.font.body.small
            animate: true
        }

        RowLayout {
            Layout.topMargin: -Tokens.padding.extraSmall
            Layout.bottomMargin: -Tokens.padding.small
            Layout.rightMargin: -Tokens.padding.extraSmall
            Layout.alignment: Qt.AlignRight
            spacing: Tokens.spacing.extraSmall

            MaterialIcon {
                text: "bolt"
                color: contents.accentColour
                fontStyle: Tokens.font.icon.large
                fill: 1

                scale: contents.charging ? 1 : 0
                opacity: contents.charging ? 1 : 0

                Behavior on scale {
                    Anim {
                        type: Anim.FastSpatial
                    }
                }

                Behavior on opacity {
                    Anim {
                        type: Anim.FastEffects
                    }
                }
            }

            StyledText {
                text: Strings.percentOne(UPower.displayDevice.percentage)
                color: contents.accentColour
                font: Tokens.font.headline.medium
            }
        }
    }
}
BATTERYTANK_EOF

# ---------------------------------------------------------------- patch Content.qml and Performance.qml in place
# (patched rather than replaced, so any other changes you have in these files are kept)
cp "$TARGET_DIR/Content.qml" "$WORK/Content.qml"
cp "$TARGET_DIR/Performance.qml" "$WORK/Performance.qml"

python3 - "$WORK" <<'PYEOF'
import re, sys, os

work = sys.argv[1]

def patch(name, steps):
    path = os.path.join(work, name)
    src = open(path).read()
    for label, done_marker, fn in steps:
        if done_marker in src:
            print(f"  {name}: {label} already applied")
            continue
        new = fn(src)
        if new is None or new == src:
            sys.exit(f"Error: could not apply '{label}' to {name} (the file differs from what this installer expects).")
        src = new
        print(f"  {name}: {label}")
    open(path, "w").write(src)

# ---- Content.qml
def content_index(s):
    line = ("    // Index of the Performance tab among the enabled tabs (-1 if hidden).\n"
            "    readonly property int performanceIndex: dashboardTabs.findIndex(tab => tab.component === performanceComponent)\n\n")
    m = re.search(r"^[ \t]*readonly property real nonAnimWidth:", s, re.M)
    return s[:m.start()] + line + s[m.start():] if m else None

def content_active(s):
    pat = re.compile(r"^([ \t]*)Performance\s*\{\s*\}", re.M)
    m = pat.search(s)
    if not m:
        return None
    ind = m.group(1)
    rep = (f"{ind}Performance {{\n"
           f"{ind}    tabActive: root.screenState.dashboard && root.screenState.dashboardTab === root.performanceIndex\n"
           f"{ind}}}")
    return s[:m.start()] + rep + s[m.end():]

patch("Content.qml", [
    ("add performanceIndex", "performanceIndex", content_index),
    ("pass tabActive to Performance", "tabActive:", content_active),
])

# ---- Performance.qml
def perf_prop(s):
    m = re.search(r"^Item \{\n    id: root\n", s, re.M)
    if not m:
        return None
    add = ("\n    // Set by Content.qml: true while this tab is the one on screen.\n"
           "    property bool tabActive: false\n")
    return s[:m.end()] + add + s[m.end():]

def perf_pass(s):
    pat = re.compile(r"^([ \t]*)sourceComponent: BatteryTank \{\}", re.M)
    m = pat.search(s)
    if not m:
        return None
    ind = m.group(1)
    rep = (f"{ind}sourceComponent: BatteryTank {{\n"
           f"{ind}    tabActive: root.tabActive\n"
           f"{ind}}}")
    return s[:m.start()] + rep + s[m.end():]

patch("Performance.qml", [
    ("add tabActive property", "property bool tabActive", perf_prop),
    ("pass tabActive to BatteryTank", "tabActive: root.tabActive", perf_pass),
])
PYEOF

# ---------------------------------------------------------------- install (backups first, then copy)
for f in "${FILES[@]}"; do
    if [ ! -f "$TARGET_DIR/$f.liquid.bak" ]; then
        $USE_SUDO cp "$TARGET_DIR/$f" "$TARGET_DIR/$f.liquid.bak"
    fi
done

$USE_SUDO cp "$WORK/Content.qml"      "$TARGET_DIR/Content.qml"
$USE_SUDO cp "$WORK/Performance.qml"  "$TARGET_DIR/Performance.qml"
$USE_SUDO cp "$WORK/BatteryTank.qml"  "$TARGET_DIR/performance/BatteryTank.qml"
$USE_SUDO cp "$WORK/LiquidFill.qml"   "$TARGET_DIR/performance/LiquidFill.qml"

echo
echo "Done! Reload Quickshell / Caelestia to apply:"
echo "  killall quickshell; caelestia shell -d"
echo "To undo:  $0 --uninstall"
