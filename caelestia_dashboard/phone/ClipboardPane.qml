pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Layouts
import Quickshell
import Quickshell.Io
import Quickshell.Widgets
import Caelestia.Config
import Caelestia.I18n
import qs.components
import qs.components.controls
import qs.components.containers
import qs.services
import qs.utils

Item {
    id: root

    property bool paneActive: true

    property int hubPort: 8765
    property string hubToken: ""
    property bool hubOnline: false
    property bool tailscaleOnline: false
    property bool autoSyncEnabled: true
    property int currentRev: 0
    property var clipItems: []
    property string statusText: Tr.tr("Connecting to hub...")
    property string copiedClipId: ""
    property var activePollXhr: null

    readonly property string configDir: `${Paths.home}/.config/smartdesk`

    function baseUrl(): string {
        return `http://127.0.0.1:${root.hubPort}`;
    }

    function relativeTime(epochMs: real): string {
        const diffSec = Math.max(0, Math.floor((Date.now() - Number(epochMs || 0)) / 1000));
        if (diffSec < 10)
            return Tr.tr("just now");
        if (diffSec < 60)
            return `${diffSec}s ago`;
        const m = Math.floor(diffSec / 60);
        if (m < 60)
            return `${m}m ago`;
        const h = Math.floor(m / 60);
        if (h < 24)
            return `${h}h ago`;
        return `${Math.floor(h / 24)}d ago`;
    }

    FileView {
        id: tokenFile

        printErrors: false
        path: `${root.configDir}/hub_token`
        watchChanges: true
        onFileChanged: reload()
        onLoaded: {
            root.hubToken = (text() || "").trim();
            if (root.hubToken && root.paneActive) {
                root.refreshAll();
            } else if (!root.hubToken) {
                root.hubOnline = false;
                root.statusText = Tr.tr("Hub not running");
            }
        }
    }

    FileView {
        id: configFile

        printErrors: false
        path: `${root.configDir}/hub.json`
        watchChanges: true
        onFileChanged: reload()
        onLoaded: {
            try {
                const parsed = JSON.parse(text() || "{}");
                if (parsed.port)
                    root.hubPort = Number(parsed.port);
                if (typeof parsed.clipboardAutoSync === "boolean")
                    root.autoSyncEnabled = parsed.clipboardAutoSync;
            } catch (e) {}
            if (root.hubToken && root.paneActive)
                root.refreshAll();
        }
    }

    function sendAuthed(method: string, path: string, bodyObj: var, callback: var): void {
        if (!root.hubToken) {
            root.hubOnline = false;
            root.statusText = Tr.tr("Hub not running");
            return;
        }
        const xhr = new XMLHttpRequest();
        xhr.open(method, `${root.baseUrl()}${path}`, true);
        xhr.setRequestHeader("Authorization", `Bearer ${root.hubToken}`);
        if (bodyObj !== null && bodyObj !== undefined) {
            xhr.setRequestHeader("Content-Type", "application/json");
        }
        xhr.onreadystatechange = function () {
            if (xhr.readyState !== XMLHttpRequest.DONE)
                return;
            if (callback)
                callback(xhr.status, xhr.responseText);
        };
        xhr.send(bodyObj !== null && bodyObj !== undefined ? JSON.stringify(bodyObj) : null);
    }

    function refreshAll(): void {
        if (!root.hubToken) {
            root.hubOnline = false;
            root.statusText = Tr.tr("Hub not running");
            return;
        }
        sendAuthed("GET", "/api/local/status", null, function (st, body) {
            if (st >= 200 && st < 300) {
                try {
                    const data = JSON.parse(body);
                    root.hubOnline = true;
                    root.tailscaleOnline = Boolean(data.tailscaleOnline);
                    root.autoSyncEnabled = Boolean(data.clipboardAutoSync);
                    if (!root.tailscaleOnline) {
                        root.statusText = Tr.tr("Tailscale off (local only)");
                    } else if (!root.autoSyncEnabled) {
                        root.statusText = Tr.tr("Auto-sync paused");
                    } else {
                        root.statusText = Tr.tr("Connected • %1 clips").arg(root.clipItems.length);
                    }
                } catch (e) {}
            } else {
                root.hubOnline = false;
                root.tailscaleOnline = false;
                root.statusText = st === 0 ? Tr.tr("Hub not running") : Tr.tr("Hub error (%1)").arg(st);
            }
        });

        sendAuthed("GET", "/api/clipboard", null, function (st, body) {
            if (st >= 200 && st < 300) {
                try {
                    const data = JSON.parse(body);
                    root.hubOnline = true;
                    root.currentRev = Number(data.rev || 0);
                    root.autoSyncEnabled = Boolean(data.autoSync);
                    root.clipItems = Array.isArray(data.items) ? data.items : [];
                    if (!root.tailscaleOnline) {
                        root.statusText = Tr.tr("Tailscale off (local only)");
                    } else if (!root.autoSyncEnabled) {
                        root.statusText = Tr.tr("Auto-sync paused");
                    } else {
                        root.statusText = Tr.tr("Connected • %1 clips").arg(root.clipItems.length);
                    }
                    root.startLongPoll();
                } catch (e) {}
            } else {
                root.hubOnline = false;
                root.statusText = st === 0 ? Tr.tr("Hub not running") : Tr.tr("Hub error (%1)").arg(st);
                retryTimer.restart();
            }
        });
    }

    function stopLongPoll(): void {
        if (root.activePollXhr) {
            try {
                root.activePollXhr.abort();
            } catch (e) {}
            root.activePollXhr = null;
        }
        retryTimer.stop();
    }

    function startLongPoll(): void {
        if (!root.paneActive || !root.visible || !root.hubToken)
            return;
        if (root.activePollXhr)
            return;

        const xhr = new XMLHttpRequest();
        root.activePollXhr = xhr;
        xhr.open("GET", `${root.baseUrl()}/api/poll?since=${root.currentRev}&timeout=20`, true);
        xhr.setRequestHeader("Authorization", `Bearer ${root.hubToken}`);
        xhr.onreadystatechange = function () {
            if (xhr.readyState !== XMLHttpRequest.DONE)
                return;
            if (root.activePollXhr === xhr)
                root.activePollXhr = null;
            if (!root.paneActive || !root.visible)
                return;
            if (xhr.status >= 200 && xhr.status < 300) {
                try {
                    const data = JSON.parse(xhr.responseText || "{}");
                    if (data.changed || Number(data.rev || 0) > root.currentRev) {
                        root.refreshAll();
                    } else {
                        root.startLongPoll();
                    }
                } catch (e) {
                    retryTimer.restart();
                }
            } else {
                root.hubOnline = false;
                root.statusText = Tr.tr("Hub not running");
                retryTimer.restart();
            }
        };
        xhr.send();
    }

    function copyClipToWayland(clipId: string, text: string): void {
        if (!text)
            return;
        Quickshell.execDetached(["wl-copy", "--type", "text/plain;charset=utf-8", "--", text]);
        root.copiedClipId = clipId;
        copiedFeedbackTimer.restart();
    }

    function togglePin(clipId: string): void {
        sendAuthed("POST", `/api/clipboard/${encodeURIComponent(clipId)}/pin`, {}, function () {
            root.refreshAll();
        });
    }

    function deleteClip(clipId: string): void {
        sendAuthed("DELETE", `/api/clipboard/${encodeURIComponent(clipId)}`, null, function () {
            root.refreshAll();
        });
    }

    function clearAllClips(): void {
        sendAuthed("DELETE", "/api/clipboard", null, function () {
            root.refreshAll();
        });
    }

    function setAutoSync(enabled: bool): void {
        root.autoSyncEnabled = enabled;
        sendAuthed("POST", "/api/local/settings", { clipboardAutoSync: enabled }, function () {
            root.refreshAll();
        });
    }

    Timer {
        id: retryTimer

        interval: 4000
        repeat: false
        onTriggered: {
            if (root.paneActive && root.visible)
                root.refreshAll();
        }
    }

    Timer {
        id: copiedFeedbackTimer

        interval: 1400
        repeat: false
        onTriggered: root.copiedClipId = ""
    }

    // Refresh relative timestamps once per minute while visible
    Timer {
        interval: 60000
        repeat: true
        running: root.paneActive && root.visible && root.clipItems.length > 0
        onTriggered: {
            const copy = root.clipItems.slice();
            root.clipItems = copy;
        }
    }

    onPaneActiveChanged: {
        if (paneActive && visible) {
            refreshAll();
        } else {
            stopLongPoll();
        }
    }

    onVisibleChanged: {
        if (visible && paneActive) {
            refreshAll();
        } else {
            stopLongPoll();
        }
    }

    Component.onDestruction: stopLongPoll()

    ColumnLayout {
        anchors.fill: parent
        spacing: Tokens.spacing.small

        // Header Bar
        RowLayout {
            Layout.fillWidth: true
            spacing: Tokens.spacing.small

            StyledRect {
                implicitWidth: 36
                implicitHeight: 36
                radius: Tokens.rounding.medium
                color: Colours.palette.m3secondaryContainer

                MaterialIcon {
                    anchors.centerIn: parent
                    text: "content_paste"
                    fontStyle: Tokens.font.icon.medium
                    color: Colours.palette.m3onSecondaryContainer
                    fill: 1
                }
            }

            ColumnLayout {
                Layout.fillWidth: true
                spacing: 1

                StyledText {
                    text: Tr.tr("Clipboard")
                    font: Tokens.font.title.builders.small.weight(Font.DemiBold).build()
                    color: Colours.palette.m3onSurface
                }

                RowLayout {
                    spacing: Tokens.spacing.extraSmall

                    StyledRect {
                        implicitWidth: 7
                        implicitHeight: 7
                        radius: Tokens.rounding.full
                        color: {
                            if (!root.hubOnline)
                                return Colours.palette.m3error;
                            if (!root.tailscaleOnline)
                                return Colours.palette.m3tertiary;
                            return Colours.palette.m3primary;
                        }
                    }

                    StyledText {
                        Layout.fillWidth: true
                        text: root.statusText
                        font: Tokens.font.body.small
                        color: Colours.palette.m3onSurfaceVariant
                        elide: Text.ElideRight
                        maximumLineCount: 1
                    }
                }
            }

            // Auto-sync switch
            RowLayout {
                spacing: 4

                StyledText {
                    text: Tr.tr("Sync")
                    font: Tokens.font.body.small
                    color: Colours.palette.m3onSurfaceVariant
                }

                StyledSwitch {
                    checked: root.autoSyncEnabled
                    disabled: !root.hubOnline
                    onToggled: root.setAutoSync(checked)
                }
            }

            IconButton {
                visible: root.clipItems.length > 0
                icon: "delete_sweep"
                type: IconButton.Tonal
                isRound: true
                onClicked: root.clearAllClips()
            }
        }

        // Body: Hub Offline / Empty State / Clip List
        Item {
            Layout.fillWidth: true
            Layout.fillHeight: true

            // Hub Offline Banner when unreachable and list empty
            ColumnLayout {
                anchors.centerIn: parent
                width: parent.width - Tokens.padding.medium * 2
                visible: root.clipItems.length === 0
                spacing: Tokens.spacing.small

                MaterialIcon {
                    Layout.alignment: Qt.AlignHCenter
                    text: root.hubOnline ? "content_paste_off" : "cloud_off"
                    fontStyle: Tokens.font.icon.builders.extraLarge.scale(1.3).build()
                    color: root.hubOnline ? Colours.palette.m3onSurfaceVariant : Colours.palette.m3error
                }

                StyledText {
                    Layout.alignment: Qt.AlignHCenter
                    Layout.fillWidth: true
                    horizontalAlignment: Text.AlignHCenter
                    text: root.hubOnline ? Tr.tr("Clipboard is empty") : Tr.tr("Hub service offline")
                    font: Tokens.font.title.small
                    color: Colours.palette.m3onSurface
                }

                StyledText {
                    Layout.alignment: Qt.AlignHCenter
                    Layout.fillWidth: true
                    horizontalAlignment: Text.AlignHCenter
                    wrapMode: Text.Wrap
                    text: root.hubOnline
                        ? Tr.tr("Clipboard text can include passwords. Items expire after 24 hours.")
                        : Tr.tr("Start smartdesk-hub.service to sync clipboard over Tailscale.")
                    font: Tokens.font.body.small
                    color: Colours.palette.m3onSurfaceVariant
                }
            }

            ClippingRectangle {
                anchors.fill: parent
                visible: root.clipItems.length > 0
                radius: Tokens.rounding.large
                color: "transparent"

                StyledFlickable {
                    id: clipFlickable

                    anchors.fill: parent
                    anchors.rightMargin: clipScrollBar.implicitWidth + Tokens.spacing.extraSmall
                    flickableDirection: Flickable.VerticalFlick
                    contentWidth: width
                    contentHeight: clipColumn.implicitHeight

                    ColumnLayout {
                        id: clipColumn

                        width: clipFlickable.width
                        spacing: Tokens.spacing.small

                        Repeater {
                            model: ScriptModel {
                                values: root.clipItems
                                objectProp: "id"
                            }

                            delegate: StyledRect {
                                id: clipCard

                                required property var modelData

                                readonly property bool isPinned: modelData.pinned === true
                                readonly property bool fromPhone: modelData.origin === "phone"
                                readonly property bool justCopied: root.copiedClipId === modelData.id

                                Layout.fillWidth: true
                                implicitHeight: clipLayout.implicitHeight + Tokens.padding.small * 2
                                radius: Tokens.rounding.medium
                                color: isPinned ? Colours.palette.m3secondaryContainer : Colours.tPalette.m3surfaceContainer

                                ColumnLayout {
                                    id: clipLayout

                                    anchors.fill: parent
                                    anchors.margins: Tokens.padding.small
                                    spacing: 4

                                    RowLayout {
                                        Layout.fillWidth: true
                                        spacing: Tokens.spacing.extraSmall

                                        StyledRect {
                                            implicitWidth: originRow.implicitWidth + Tokens.padding.small * 1.4
                                            implicitHeight: originRow.implicitHeight + 4
                                            radius: Tokens.rounding.small
                                            color: clipCard.fromPhone ? Colours.palette.m3primaryContainer : Colours.palette.m3surfaceContainerHighest

                                            RowLayout {
                                                id: originRow

                                                anchors.centerIn: parent
                                                spacing: 3

                                                MaterialIcon {
                                                    text: clipCard.fromPhone ? "smartphone" : "laptop"
                                                    fontStyle: Tokens.font.icon.small
                                                    color: clipCard.fromPhone ? Colours.palette.m3onPrimaryContainer : Colours.palette.m3onSurfaceVariant
                                                }

                                                StyledText {
                                                    text: clipCard.fromPhone ? Tr.tr("Phone") : Tr.tr("Laptop")
                                                    font: Tokens.font.body.builders.small.weight(Font.Medium).build()
                                                    color: clipCard.fromPhone ? Colours.palette.m3onPrimaryContainer : Colours.palette.m3onSurfaceVariant
                                                }
                                            }
                                        }

                                        StyledText {
                                            text: root.relativeTime(clipCard.modelData.createdAt)
                                            font: Tokens.font.body.small
                                            color: Colours.palette.m3onSurfaceVariant
                                        }

                                        Item {
                                            Layout.fillWidth: true
                                        }

                                        IconButton {
                                            icon: clipCard.justCopied ? "check" : "content_copy"
                                            type: clipCard.justCopied ? IconButton.Filled : IconButton.Text
                                            isRound: true
                                            onClicked: root.copyClipToWayland(clipCard.modelData.id, clipCard.modelData.text)
                                        }

                                        IconButton {
                                            icon: "keep"
                                            type: clipCard.isPinned ? IconButton.Tonal : IconButton.Text
                                            isRound: true
                                            onClicked: root.togglePin(clipCard.modelData.id)
                                        }

                                        IconButton {
                                            icon: "delete"
                                            type: IconButton.Text
                                            isRound: true
                                            onClicked: root.deleteClip(clipCard.modelData.id)
                                        }
                                    }

                                    StyledText {
                                        Layout.fillWidth: true
                                        text: String(clipCard.modelData.text || "").replace(/\r?\n/g, " ↵ ")
                                        font: Tokens.font.body.small
                                        color: clipCard.isPinned ? Colours.palette.m3onSecondaryContainer : Colours.palette.m3onSurface
                                        wrapMode: Text.Wrap
                                        maximumLineCount: 2
                                        elide: Text.ElideRight
                                    }
                                }
                            }
                        }
                    }
                }

                StyledScrollBar {
                    id: clipScrollBar

                    anchors.top: parent.top
                    anchors.bottom: parent.bottom
                    anchors.right: parent.right
                    flickable: clipFlickable
                }
            }
        }
    }
}
