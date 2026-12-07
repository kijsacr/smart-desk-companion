pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Layouts
import QtQuick.Shapes
import Quickshell
import Quickshell.Io
import Quickshell.Widgets
import Caelestia.Config
import Caelestia.I18n
import qs.components
import qs.components.controls
import qs.components.containers
import qs.components.filedialog
import qs.services
import qs.utils

Item {
    id: root

    property bool paneActive: true

    implicitWidth: 840
    implicitHeight: 420

    property int hubPort: 8765
    property string hubToken: ""
    property string storeDir: `${Paths.home}/SmartDeskHub`
    property bool hubOnline: false
    property bool tailscaleOnline: false
    property string tailscaleIp: ""
    property string tailscaleDns: ""
    property int currentRev: 0
    property var itemsList: []
    property string statusText: Tr.tr("Connecting to hub...")
    property string bannerMessage: ""
    property bool showPairPanel: false
    property bool revealToken: false
    property string qrImageSource: ""
    property bool qrAvailable: false
    property var activePollXhr: null

    readonly property string configDir: `${Paths.home}/.config/smartdesk`
    readonly property string downloadsDir: `${Paths.home}/Downloads/SmartDesk`
    readonly property string qrTmpPath: "/tmp/smartdesk_pair_qr.png"

    function baseUrl(): string {
        return `http://127.0.0.1:${root.hubPort}`;
    }

    function pairAddress(): string {
        if (root.tailscaleIp)
            return `${root.tailscaleIp}:${root.hubPort}`;
        if (root.tailscaleDns)
            return `${root.tailscaleDns}:${root.hubPort}`;
        return `100.x.y.z:${root.hubPort}`;
    }

    function formatSize(bytes: real): string {
        const b = Math.max(0, Number(bytes || 0));
        if (b < 1024)
            return `${b} B`;
        if (b < 1024 * 1024)
            return `${(b / 1024).toFixed(1)} KB`;
        if (b < 1024 * 1024 * 1024)
            return `${(b / (1024 * 1024)).toFixed(1)} MB`;
        return `${(b / (1024 * 1024 * 1024)).toFixed(2)} GB`;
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

    function showBanner(msg: string): void {
        root.bannerMessage = msg;
        bannerTimer.restart();
    }

    FileView {
        id: tokenFile

        printErrors: false
        path: `${root.configDir}/hub_token`
        watchChanges: true
        onFileChanged: reload()
        onLoaded: {
            root.hubToken = (text() || "").trim();
            if (root.hubToken && root.paneActive && root.visible) {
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
                if (parsed.storeDir)
                    root.storeDir = String(parsed.storeDir).replace(/^~/, Paths.home);
            } catch (e) {}
            if (root.hubToken && root.paneActive && root.visible)
                root.refreshAll();
        }
    }

    FileDialog {
        id: addFilePicker

        title: Tr.tr("Send file to Share Hub")
        filterLabel: Tr.tr("All files")
        filters: ["*"]
        onAccepted: path => {
            if (path)
                root.addLocalPaths([path]);
        }
    }

    Process {
        id: qrGenerator

        running: false
        onExited: (code, status) => {
            if (code === 0) {
                root.qrAvailable = true;
                root.qrImageSource = `file://${root.qrTmpPath}?t=${Date.now()}`;
            } else {
                root.qrAvailable = false;
                root.qrImageSource = "";
            }
        }
    }

    Process {
        id: saveProc

        running: false
        stdout: StdioCollector {
            onStreamFinished: {
                const savedPath = (text || "").trim();
                if (savedPath)
                    root.showBanner(Tr.tr("Saved to %1").arg(savedPath));
            }
        }
    }

    function generatePairQr(): void {
        if (!root.hubToken)
            return;
        const payload = JSON.stringify({
            host: root.pairAddress(),
            token: root.hubToken
        });
        qrGenerator.command = [
            "python3",
            "-c",
            "import os, shutil, subprocess, sys; " +
            "sys.exit(2) if not shutil.which('qrencode') else None; " +
            "os.umask(0o077); " +
            "r = subprocess.run(['qrencode', '-s', '6', '-m', '2', '-o', sys.argv[1]], input=sys.argv[2].encode('utf-8')); " +
            "sys.exit(r.returncode)",
            root.qrTmpPath,
            payload
        ];
        qrGenerator.running = true;
    }

    function cleanupPairQr(): void {
        root.qrImageSource = "";
        root.qrAvailable = false;
        Quickshell.execDetached(["rm", "-f", root.qrTmpPath]);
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
                    root.tailscaleIp = String(data.tailscaleIp || "");
                    root.tailscaleDns = String(data.tailscaleDns || "");
                    if (data.storeDir)
                        root.storeDir = String(data.storeDir);
                    if (root.tailscaleOnline) {
                        root.statusText = Tr.tr("Connected • %1:%2").arg(root.tailscaleIp).arg(root.hubPort);
                    } else {
                        root.statusText = Tr.tr("Hub running • Tailscale off");
                    }
                    if (root.showPairPanel && !root.qrAvailable)
                        root.generatePairQr();
                } catch (e) {}
            } else {
                root.hubOnline = false;
                root.tailscaleOnline = false;
                root.statusText = st === 0 ? Tr.tr("Hub not running") : Tr.tr("Hub error (%1)").arg(st);
            }
        });

        sendAuthed("GET", "/api/items", null, function (st, body) {
            if (st >= 200 && st < 300) {
                try {
                    const data = JSON.parse(body);
                    root.hubOnline = true;
                    root.currentRev = Number(data.rev || 0);
                    root.itemsList = Array.isArray(data.items) ? data.items : [];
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

    function addLocalPaths(paths: var): void {
        if (!Array.isArray(paths) || paths.length === 0)
            return;
        sendAuthed("POST", "/api/local/add", { paths: paths }, function (st, body) {
            if (st >= 200 && st < 300) {
                root.showBanner(Tr.tr("Added %1 file(s) to Share Hub").arg(paths.length));
                root.refreshAll();
            } else {
                root.showBanner(Tr.tr("Could not add file(s) (HTTP %1)").arg(st));
            }
        });
    }

    function openItem(item: var): void {
        if (!item || !item.id || item.status !== "ready")
            return;
        const srcPath = `${root.storeDir}/files/${item.id}`;
        Quickshell.execDetached([
            "python3",
            "-c",
            "import os, shutil, subprocess, sys; " +
            "src, item_id, name = sys.argv[1], sys.argv[2], os.path.basename(sys.argv[3]); " +
            "d = os.path.join('/tmp/smartdesk_open', item_id); os.makedirs(d, exist_ok=True); " +
            "dst = os.path.join(d, name); shutil.copy2(src, dst); " +
            "subprocess.Popen(['xdg-open', dst])",
            srcPath,
            String(item.id),
            String(item.name || "file")
        ]);
    }

    function saveItem(item: var): void {
        if (!item || !item.id || item.status !== "ready")
            return;
        const srcPath = `${root.storeDir}/files/${item.id}`;
        saveProc.command = [
            "python3",
            "-c",
            "import os, shutil, sys; " +
            "src, out_dir, name = sys.argv[1], sys.argv[2], os.path.basename(sys.argv[3]); " +
            "os.makedirs(out_dir, exist_ok=True); " +
            "stem, ext = os.path.splitext(name); dst = os.path.join(out_dir, name); n = 2; " +
            "while os.path.exists(dst): dst = os.path.join(out_dir, f'{stem} ({n}){ext}'); n += 1\n" +
            "shutil.copy2(src, dst); print(dst)",
            srcPath,
            root.downloadsDir,
            String(item.name || "file")
        ];
        saveProc.running = true;
    }

    function showFolder(): void {
        Quickshell.execDetached([
            "bash",
            "-c",
            `mkdir -p "${root.downloadsDir}" && xdg-open "${root.downloadsDir}"`
        ]);
    }

    function deleteItem(itemId: string): void {
        sendAuthed("DELETE", `/api/items/${encodeURIComponent(itemId)}`, null, function () {
            root.refreshAll();
        });
    }

    function copyText(text: string, label: string): void {
        if (!text)
            return;
        Quickshell.execDetached(["wl-copy", "--type", "text/plain;charset=utf-8", "--", text]);
        root.showBanner(Tr.tr("Copied %1").arg(label));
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
        id: bannerTimer

        interval: 3500
        repeat: false
        onTriggered: root.bannerMessage = ""
    }

    onShowPairPanelChanged: {
        if (showPairPanel) {
            generatePairQr();
        } else {
            root.revealToken = false;
            cleanupPairQr();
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

    Component.onDestruction: {
        stopLongPoll();
        cleanupPairQr();
    }

    ColumnLayout {
        anchors.fill: parent
        anchors.margins: Tokens.padding.medium
        spacing: Tokens.spacing.small

        // Top Header Bar
        RowLayout {
            Layout.fillWidth: true
            spacing: Tokens.spacing.small

            StyledRect {
                implicitWidth: 40
                implicitHeight: 40
                radius: Tokens.rounding.medium
                color: Colours.palette.m3primaryContainer

                MaterialIcon {
                    anchors.centerIn: parent
                    text: "share"
                    fontStyle: Tokens.font.icon.large
                    color: Colours.palette.m3onPrimaryContainer
                    fill: 1
                }
            }

            ColumnLayout {
                Layout.fillWidth: true
                spacing: 1

                RowLayout {
                    spacing: Tokens.spacing.small

                    StyledText {
                        text: Tr.tr("Share Hub")
                        font: Tokens.font.title.builders.medium.weight(Font.DemiBold).build()
                        color: Colours.palette.m3onSurface
                    }

                    StyledRect {
                        visible: root.itemsList.length > 0
                        implicitWidth: itemCountText.implicitWidth + Tokens.padding.small * 1.8
                        implicitHeight: itemCountText.implicitHeight + 2
                        radius: Tokens.rounding.full
                        color: Colours.palette.m3primary

                        StyledText {
                            id: itemCountText

                            anchors.centerIn: parent
                            text: String(root.itemsList.length)
                            font: Tokens.font.body.builders.small.weight(Font.Bold).build()
                            color: Colours.palette.m3onPrimary
                        }
                    }
                }

                RowLayout {
                    spacing: Tokens.spacing.extraSmall

                    StyledRect {
                        implicitWidth: 8
                        implicitHeight: 8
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
                        text: root.bannerMessage || root.statusText
                        font: Tokens.font.body.small
                        color: root.bannerMessage ? Colours.palette.m3primary : Colours.palette.m3onSurfaceVariant
                        elide: Text.ElideRight
                        maximumLineCount: 1
                    }
                }
            }

            IconTextButton {
                icon: "upload_file"
                text: Tr.tr("Add files")
                type: IconTextButton.Tonal
                disabled: !root.hubOnline
                onClicked: addFilePicker.open()
            }

            IconTextButton {
                icon: root.showPairPanel ? "close" : "qr_code_2"
                text: root.showPairPanel ? Tr.tr("Close") : Tr.tr("Pair phone")
                type: root.showPairPanel ? IconTextButton.Filled : IconTextButton.Tonal
                onClicked: root.showPairPanel = !root.showPairPanel
            }

            IconButton {
                icon: "folder_open"
                type: IconButton.Tonal
                isRound: true
                onClicked: root.showFolder()
            }

            IconButton {
                icon: "refresh"
                type: IconButton.Tonal
                isRound: true
                onClicked: root.refreshAll()
            }
        }

        // Pair Phone Panel (shown when toggled)
        StyledRect {
            visible: root.showPairPanel
            Layout.fillWidth: true
            Layout.fillHeight: true
            radius: Tokens.rounding.large
            color: Colours.tPalette.m3surfaceContainer

            RowLayout {
                anchors.fill: parent
                anchors.margins: Tokens.padding.large
                spacing: Tokens.spacing.large

                ColumnLayout {
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    spacing: Tokens.spacing.small

                    StyledText {
                        text: Tr.tr("Pair Moto G67 over Tailscale")
                        font: Tokens.font.title.builders.medium.weight(Font.DemiBold).build()
                        color: Colours.palette.m3onSurface
                    }

                    StyledText {
                        Layout.fillWidth: true
                        wrapMode: Text.Wrap
                        text: Tr.tr("Ensure Tailscale is signed in to the same account on both laptop and phone, then enter these values in Smart Desk → Share Hub.")
                        font: Tokens.font.body.small
                        color: Colours.palette.m3onSurfaceVariant
                    }

                    // Hub Address
                    StyledRect {
                        Layout.fillWidth: true
                        implicitHeight: addrRow.implicitHeight + Tokens.padding.small * 2
                        radius: Tokens.rounding.medium
                        color: Colours.palette.m3surfaceContainerHigh

                        RowLayout {
                            id: addrRow

                            anchors.fill: parent
                            anchors.margins: Tokens.padding.small
                            spacing: Tokens.spacing.small

                            ColumnLayout {
                                Layout.fillWidth: true
                                spacing: 2

                                StyledText {
                                    text: Tr.tr("Hub Address")
                                    font: Tokens.font.body.small
                                    color: Colours.palette.m3onSurfaceVariant
                                }

                                StyledText {
                                    Layout.fillWidth: true
                                    text: root.tailscaleOnline
                                        ? (root.tailscaleDns ? `${root.tailscaleIp}:${root.hubPort}  (${root.tailscaleDns})` : `${root.tailscaleIp}:${root.hubPort}`)
                                        : Tr.tr("Tailscale offline — run 'tailscale up'")
                                    font: Tokens.font.body.builders.medium.weight(Font.DemiBold).build()
                                    color: root.tailscaleOnline ? Colours.palette.m3onSurface : Colours.palette.m3error
                                    elide: Text.ElideRight
                                }
                            }

                            IconButton {
                                icon: "content_copy"
                                type: IconButton.Tonal
                                isRound: true
                                disabled: !root.tailscaleOnline
                                onClicked: root.copyText(root.pairAddress(), Tr.tr("hub address"))
                            }
                        }
                    }

                    // Auth Token
                    StyledRect {
                        Layout.fillWidth: true
                        implicitHeight: tokRow.implicitHeight + Tokens.padding.small * 2
                        radius: Tokens.rounding.medium
                        color: Colours.palette.m3surfaceContainerHigh

                        RowLayout {
                            id: tokRow

                            anchors.fill: parent
                            anchors.margins: Tokens.padding.small
                            spacing: Tokens.spacing.small

                            ColumnLayout {
                                Layout.fillWidth: true
                                spacing: 2

                                StyledText {
                                    text: Tr.tr("Auth Token (~/.config/smartdesk/hub_token)")
                                    font: Tokens.font.body.small
                                    color: Colours.palette.m3onSurfaceVariant
                                }

                                StyledText {
                                    Layout.fillWidth: true
                                    text: {
                                        if (!root.hubToken)
                                            return Tr.tr("Not generated yet");
                                        return root.revealToken ? root.hubToken : "••••••••••••••••••••••••••••";
                                    }
                                    font: Tokens.font.body.builders.medium.weight(Font.DemiBold).build()
                                    color: Colours.palette.m3onSurface
                                    elide: Text.ElideRight
                                }
                            }

                            IconButton {
                                icon: root.revealToken ? "visibility_off" : "visibility"
                                type: IconButton.Text
                                isRound: true
                                disabled: !root.hubToken
                                onClicked: root.revealToken = !root.revealToken
                            }

                            IconButton {
                                icon: "content_copy"
                                type: IconButton.Tonal
                                isRound: true
                                disabled: !root.hubToken
                                onClicked: root.copyText(root.hubToken, Tr.tr("hub token"))
                            }
                        }
                    }

                    Item {
                        Layout.fillHeight: true
                    }
                }

                // QR Code box
                StyledRect {
                    Layout.alignment: Qt.AlignVCenter
                    implicitWidth: 220
                    implicitHeight: 220
                    radius: Tokens.rounding.large
                    color: root.qrAvailable ? "#FFFFFF" : Colours.palette.m3surfaceContainerHigh

                    Image {
                        visible: root.qrAvailable && Boolean(root.qrImageSource)
                        anchors.fill: parent
                        anchors.margins: 10
                        source: root.qrImageSource
                        fillMode: Image.PreserveAspectFit
                        cache: false
                        smooth: false
                    }

                    ColumnLayout {
                        visible: !root.qrAvailable
                        anchors.centerIn: parent
                        width: parent.width - 24
                        spacing: Tokens.spacing.extraSmall

                        MaterialIcon {
                            Layout.alignment: Qt.AlignHCenter
                            text: "qr_code_2"
                            fontStyle: Tokens.font.icon.extraLarge
                            color: Colours.palette.m3onSurfaceVariant
                        }

                        StyledText {
                            Layout.fillWidth: true
                            horizontalAlignment: Text.AlignHCenter
                            wrapMode: Text.Wrap
                            text: Tr.tr("Install 'qrencode' for QR pairing, or copy address & token.")
                            font: Tokens.font.body.small
                            color: Colours.palette.m3onSurfaceVariant
                        }
                    }
                }
            }
        }

        // Main Share Hub View (Drop Zone + File List)
        ColumnLayout {
            visible: !root.showPairPanel
            Layout.fillWidth: true
            Layout.fillHeight: true
            spacing: Tokens.spacing.small

            // Drag-and-Drop Zone
            Item {
                id: dropZone

                Layout.fillWidth: true
                implicitHeight: 68

                StyledRect {
                    anchors.fill: parent
                    radius: Tokens.rounding.large
                    color: dropArea.containsDrag
                        ? Colours.palette.m3primaryContainer
                        : Colours.tPalette.m3surfaceContainer
                }

                Shape {
                    anchors.fill: parent

                    ShapePath {
                        fillColor: "transparent"
                        strokeWidth: dropArea.containsDrag ? 2.5 : 1.5
                        strokeColor: dropArea.containsDrag
                            ? Colours.palette.m3primary
                            : Colours.palette.m3outline
                        strokeStyle: ShapePath.DashLine
                        dashPattern: [6, 4]

                        startX: 16
                        startY: 2
                        PathLine { x: dropZone.width - 16; y: 2 }
                        PathQuad { x: dropZone.width - 2; y: 16; controlX: dropZone.width - 2; controlY: 2 }
                        PathLine { x: dropZone.width - 2; y: dropZone.height - 16 }
                        PathQuad { x: dropZone.width - 16; y: dropZone.height - 2; controlX: dropZone.width - 2; controlY: dropZone.height - 2 }
                        PathLine { x: 16; y: dropZone.height - 2 }
                        PathQuad { x: 2; y: dropZone.height - 16; controlX: 2; controlY: dropZone.height - 2 }
                        PathLine { x: 2; y: 16 }
                        PathQuad { x: 16; y: 2; controlX: 2; controlY: 2 }
                    }
                }

                RowLayout {
                    anchors.centerIn: parent
                    spacing: Tokens.spacing.small

                    MaterialIcon {
                        text: dropArea.containsDrag ? "download" : "drive_folder_upload"
                        fontStyle: Tokens.font.icon.large
                        color: dropArea.containsDrag ? Colours.palette.m3onPrimaryContainer : Colours.palette.m3primary
                    }

                    StyledText {
                        text: dropArea.containsDrag
                            ? Tr.tr("Release to send to Share Hub")
                            : Tr.tr("Drop files to send to your phone")
                        font: Tokens.font.body.builders.medium.weight(Font.DemiBold).build()
                        color: dropArea.containsDrag ? Colours.palette.m3onPrimaryContainer : Colours.palette.m3onSurface
                    }

                    StyledText {
                        visible: !dropArea.containsDrag
                        text: Tr.tr("• or use Add files / smartdesk-send")
                        font: Tokens.font.body.small
                        color: Colours.palette.m3onSurfaceVariant
                    }
                }

                DropArea {
                    id: dropArea

                    anchors.fill: parent
                    onDropped: drop => {
                        if (!drop.hasUrls)
                            return;
                        const paths = [];
                        for (let i = 0; i < drop.urls.length; i++) {
                            const u = String(drop.urls[i]);
                            if (u.startsWith("file://")) {
                                paths.push(decodeURIComponent(u.slice(7)));
                            }
                        }
                        if (paths.length > 0) {
                            drop.acceptProposedAction();
                            root.addLocalPaths(paths);
                        }
                    }
                }
            }

            // File Items List
            Item {
                Layout.fillWidth: true
                Layout.fillHeight: true

                ColumnLayout {
                    anchors.centerIn: parent
                    visible: root.itemsList.length === 0
                    spacing: Tokens.spacing.extraSmall

                    MaterialIcon {
                        Layout.alignment: Qt.AlignHCenter
                        text: root.hubOnline ? "folder_shared" : "cloud_off"
                        fontStyle: Tokens.font.icon.builders.extraLarge.scale(1.3).build()
                        color: root.hubOnline ? Colours.palette.m3onSurfaceVariant : Colours.palette.m3error
                    }

                    StyledText {
                        Layout.alignment: Qt.AlignHCenter
                        text: root.hubOnline ? Tr.tr("No shared files yet") : Tr.tr("Hub service offline")
                        font: Tokens.font.title.medium
                        color: Colours.palette.m3onSurface
                    }

                    StyledText {
                        Layout.alignment: Qt.AlignHCenter
                        text: root.hubOnline
                            ? Tr.tr("Files travel directly over Tailscale and auto-expire after 7 days.")
                            : Tr.tr("Run 'systemctl --user start smartdesk-hub.service' to start the hub.")
                        font: Tokens.font.body.small
                        color: Colours.palette.m3onSurfaceVariant
                    }
                }

                ClippingRectangle {
                    anchors.fill: parent
                    visible: root.itemsList.length > 0
                    radius: Tokens.rounding.large
                    color: "transparent"

                    StyledFlickable {
                        id: itemsFlickable

                        anchors.fill: parent
                        anchors.rightMargin: itemsScrollBar.implicitWidth + Tokens.spacing.extraSmall
                        flickableDirection: Flickable.VerticalFlick
                        contentWidth: width
                        contentHeight: itemsColumn.implicitHeight

                        ColumnLayout {
                            id: itemsColumn

                            width: itemsFlickable.width
                            spacing: Tokens.spacing.small

                            Repeater {
                                model: ScriptModel {
                                    values: root.itemsList
                                    objectProp: "id"
                                }

                                delegate: StyledRect {
                                    id: itemCard

                                    required property var modelData

                                    readonly property bool isUploading: modelData.status === "uploading"
                                    readonly property bool fromPhone: modelData.source === "phone"

                                    Layout.fillWidth: true
                                    implicitHeight: itemRow.implicitHeight + Tokens.padding.small * 2
                                    radius: Tokens.rounding.medium
                                    color: Colours.tPalette.m3surfaceContainer

                                    RowLayout {
                                        id: itemRow

                                        anchors.fill: parent
                                        anchors.margins: Tokens.padding.small
                                        spacing: Tokens.spacing.small

                                        StyledRect {
                                            implicitWidth: 38
                                            implicitHeight: 38
                                            radius: Tokens.rounding.medium
                                            color: itemCard.fromPhone ? Colours.palette.m3primaryContainer : Colours.palette.m3secondaryContainer

                                            MaterialIcon {
                                                anchors.centerIn: parent
                                                text: itemCard.isUploading ? "sync" : (itemCard.fromPhone ? "smartphone" : "laptop")
                                                fontStyle: Tokens.font.icon.medium
                                                color: itemCard.fromPhone ? Colours.palette.m3onPrimaryContainer : Colours.palette.m3onSecondaryContainer

                                                RotationAnimation on rotation {
                                                    running: itemCard.isUploading
                                                    from: 0
                                                    to: 360
                                                    duration: 1100
                                                    loops: Animation.Infinite
                                                }
                                            }
                                        }

                                        ColumnLayout {
                                            Layout.fillWidth: true
                                            spacing: 2

                                            StyledText {
                                                Layout.fillWidth: true
                                                text: itemCard.modelData.name
                                                font: Tokens.font.body.builders.medium.weight(Font.DemiBold).build()
                                                color: Colours.palette.m3onSurface
                                                elide: Text.ElideMiddle
                                                maximumLineCount: 1
                                            }

                                            RowLayout {
                                                spacing: Tokens.spacing.small

                                                StyledText {
                                                    text: itemCard.isUploading ? Tr.tr("Uploading...") : root.formatSize(itemCard.modelData.size)
                                                    font: Tokens.font.body.small
                                                    color: itemCard.isUploading ? Colours.palette.m3primary : Colours.palette.m3onSurfaceVariant
                                                }

                                                StyledRect {
                                                    implicitWidth: srcLabel.implicitWidth + Tokens.padding.small
                                                    implicitHeight: srcLabel.implicitHeight + 2
                                                    radius: Tokens.rounding.small
                                                    color: Colours.palette.m3surfaceContainerHighest

                                                    StyledText {
                                                        id: srcLabel

                                                        anchors.centerIn: parent
                                                        text: itemCard.fromPhone ? Tr.tr("Phone") : Tr.tr("Laptop")
                                                        font: Tokens.font.body.small
                                                        color: Colours.palette.m3onSurfaceVariant
                                                    }
                                                }

                                                StyledText {
                                                    text: root.relativeTime(itemCard.modelData.createdAt)
                                                    font: Tokens.font.body.small
                                                    color: Colours.palette.m3onSurfaceVariant
                                                }
                                            }
                                        }

                                        IconButton {
                                            icon: "open_in_new"
                                            type: IconButton.Text
                                            isRound: true
                                            disabled: itemCard.isUploading
                                            onClicked: root.openItem(itemCard.modelData)
                                        }

                                        IconButton {
                                            icon: "download"
                                            type: IconButton.Tonal
                                            isRound: true
                                            disabled: itemCard.isUploading
                                            onClicked: root.saveItem(itemCard.modelData)
                                        }

                                        IconButton {
                                            icon: "delete"
                                            type: IconButton.Text
                                            isRound: true
                                            onClicked: root.deleteItem(itemCard.modelData.id)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    StyledScrollBar {
                        id: itemsScrollBar

                        anchors.top: parent.top
                        anchors.bottom: parent.bottom
                        anchors.right: parent.right
                        flickable: itemsFlickable
                    }
                }
            }
        }
    }
}
