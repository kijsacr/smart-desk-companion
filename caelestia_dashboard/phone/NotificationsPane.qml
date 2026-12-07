pragma ComponentBehavior: Bound

import QtQuick
import QtQuick.Layouts
import Quickshell
import Quickshell.Io
import Quickshell.Widgets
import M3Shapes
import Caelestia.Config
import Caelestia.I18n
import qs.components
import qs.components.controls
import qs.components.containers
import qs.services

Item {
    id: root

    property string databaseUrl: "https://smart-desk-companion-cf7fd-default-rtdb.asia-southeast1.firebasedatabase.app"
    property string notificationsNode: "notifications"
    property bool paneActive: true

    readonly property string cacheFilePath: "/tmp/smartdesk_phone_notifs_cache.json"

    property var notificationsList: []
    property string lastPayloadFingerprint: ""
    property bool initialBatchRendered: false
    property bool isLoading: false
    property bool isConnected: true
    property string statusText: Tr.tr("Synced with Firebase")

    // Persistent in-memory cache across tab switches & dashboard open/close
    PersistentProperties {
        id: persistentCache

        property string cachedJson: ""

        reloadableId: "smartdesk_phone_notifications_v3"
    }

    // Disk cache watched live (updated both by QML and smartdesk-notifd.service)
    FileView {
        id: diskCacheView

        printErrors: false
        path: root.cacheFilePath
        watchChanges: true
        onFileChanged: reload()
        onLoaded: {
            const raw = text();
            if (!raw || !raw.trim())
                return;
            try {
                const parsed = JSON.parse(raw);
                if (Array.isArray(parsed)) {
                    root.applyIncomingItems(parsed, false);
                }
            } catch (e) {}
        }
    }

    // Crisp vector SVG logos for phone apps (including yellow Snapchat ghost icon)
    readonly property var appLogoSvgs: ({
        "whatsapp": `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#25D366"/><path fill="#FFFFFF" d="M32.1 12C21.1 12 12.2 20.9 12.2 31.8c0 3.5.9 6.9 2.7 9.9L12 52l10.6-2.8c2.9 1.6 6.1 2.4 9.5 2.4 11 0 19.9-8.9 19.9-19.8C52 20.9 43.1 12 32.1 12zm11.6 28.1c-.5 1.4-2.8 2.6-4 2.8-1.1.2-2.5.3-4-.2-.9-.3-2.1-.7-3.6-1.4-6.4-2.8-10.6-9.2-10.9-9.6-.3-.4-2.6-3.5-2.6-6.6 0-3.1 1.6-4.7 2.2-5.3.6-.6 1.3-.8 1.7-.8.4 0 .8 0 1.2.1.4 0 .9-.1 1.4 1.1.5 1.3 1.8 4.4 2 4.7.2.3.3.7.1 1.1-.2.4-.3.7-.6 1-.3.4-.7.8-1 1.1-.3.3-.7.7-.3 1.3.4.6 1.7 2.8 3.6 4.5 2.5 2.2 4.6 2.9 5.2 3.2.6.3 1 .2 1.4-.2.4-.4 1.6-1.9 2-2.5.4-.6.9-.5 1.5-.3.6.2 3.8 1.8 4.4 2.1.6.3 1.1.5 1.2.8.2.3.2 1.7-.3 3.1z"/></svg>`,
        "instagram": `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><defs><linearGradient id="ig" x1="0%" y1="100%" x2="100%" y2="0%"><stop offset="0%" stop-color="#FEDA75"/><stop offset="25%" stop-color="#FA7E1E"/><stop offset="50%" stop-color="#D62976"/><stop offset="75%" stop-color="#962FBF"/><stop offset="100%" stop-color="#4F5BD5"/></linearGradient></defs><rect width="64" height="64" rx="16" fill="url(#ig)"/><rect x="14" y="14" width="36" height="36" rx="10" fill="none" stroke="#FFFFFF" stroke-width="3.8"/><circle cx="32" cy="32" r="8.8" fill="none" stroke="#FFFFFF" stroke-width="3.8"/><circle cx="42.5" cy="21.5" r="2.4" fill="#FFFFFF"/></svg>`,
        "snapchat": `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#FFFC00"/><path fill="#FFFFFF" stroke="#111111" stroke-width="2.4" stroke-linejoin="round" d="M32 14c-6.8 0-11.2 4.5-11.2 11.4v3.4c-1.1.2-2.4-.2-3.4.5-.8.6-.7 1.8.2 2.4 1.1.7 2.4.9 3.1 1.6.5.6-.3 2.5-1.9 4.5-1.8 2.2-4.3 3.4-5.7 3.9-.9.3-1.2 1.2-.8 2 .6 1.2 2.9 1.8 5.2 2.2.5.1.8.6 1 1.4.2.9.8 1.2 1.7 1.2 1.1 0 2.5-.3 4.1-.3 1.7 0 3.1.9 4.5 1.8 1 .6 2 1 3.2 1s2.2-.4 3.2-1c1.4-.9 2.8-1.8 4.5-1.8 1.6 0 3 .3 4.1.3.9 0 1.5-.3 1.7-1.2.2-.8.5-1.3 1-1.4 2.3-.4 4.6-1 5.2-2.2.4-.8.1-1.7-.8-2-1.4-.5-3.9-1.7-5.7-3.9-1.6-2-2.4-3.9-1.9-4.5.7-.7 2-.9 3.1-1.6.9-.6 1-1.8.2-2.4-1-.7-2.3-.3-3.4-.5v-3.4C43.2 18.5 38.8 14 32 14z"/></svg>`,
        "gmail": `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#FFFFFF"/><path fill="#4285F4" d="M14 23.5v22c0 1.9 1.6 3.5 3.5 3.5H21V30.8l-7-5.3z"/><path fill="#34A853" d="M43 49h3.5c1.9 0 3.5-1.6 3.5-3.5v-22l-7 5.3V49z"/><path fill="#EA4335" d="M43 20.2L32 28.6 21 20.2V16l11 8.4L43 16v4.2z"/><path fill="#C5221F" d="M14 20.3v3.2l7 5.3V20.2l-3.1-2.4c-2.1-1.6-3.9-.2-3.9 2.5z"/><path fill="#FBBC04" d="M50 20.3c0-2.7-1.8-4.1-3.9-2.5L43 20.2v8.6l7-5.3v-3.2z"/></svg>`,
        "calendar": `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#FFFFFF"/><path fill="#4285F4" d="M15 15h24v10H15z"/><path fill="#EA4335" d="M39 15h10v10H39z"/><path fill="#FBBC04" d="M39 25h10v14H39z"/><path fill="#34A853" d="M15 39h24v10H15z"/><path fill="#1967D2" d="M15 25h10v14H15z"/><path fill="#34A853" d="M39 39h10l-10 10z"/><text x="32" y="37" text-anchor="middle" font-family="sans-serif" font-weight="bold" font-size="14" fill="#1A73E8">31</text></svg>`,
        "messages": `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#1A73E8"/><path fill="#8AB4F8" d="M22 17h24c2.8 0 5 2.2 5 5v14c0 2.8-2.2 5-5 5H27l-5 5V22c0-2.8 2.2-5 5-5z"/><path fill="#FFFFFF" d="M18 22h24c2.8 0 5 2.2 5 5v13c0 2.8-2.2 5-5 5H23l-7 6V27c0-2.8 2.2-5 5-5z"/><rect x="23" y="29" width="14" height="2.6" rx="1.3" fill="#1A73E8"/><rect x="23" y="34.5" width="10" height="2.6" rx="1.3" fill="#1A73E8"/></svg>`,
        "phone": `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#00C853"/><path fill="#FFFFFF" d="M44.7 38.6c-2.4 0-4.7-.4-6.9-1.1-.7-.2-1.5-.1-2 .5l-4.4 4.4c-5.6-2.9-10.3-7.5-13.2-13.2l4.4-4.4c.6-.6.7-1.4.5-2.1-.7-2.2-1.1-4.5-1.1-6.9 0-1.1-.9-2-2-2H14c-1.1 0-2 .9-2 2 0 18.8 15.2 34 34 34 1.1 0 2-.9 2-2v-6.1c0-1.2-.9-2.1-2-2.1z"/></svg>`,
        "telegram": `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#2AABEE"/><path fill="#FFFFFF" d="M46.9 18.6L14.2 31.2c-2.2.9-2.2 2.1-.4 2.7l8.4 2.6 19.4-12.2c.9-.6 1.8-.3 1.1.4L27 38.9l-.6 8.6c.9 0 1.3-.4 1.8-.9l4.1-4 8.5 6.3c1.6.9 2.7.4 3.1-1.5l5.5-26c.6-2.3-.9-3.3-2.5-2.8z"/></svg>`,
        "discord": `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#5865F2"/><path fill="#FFFFFF" d="M44.8 21.3c-2.4-1.1-5-1.9-7.7-2.4-.3.6-.7 1.4-1 2-2.9-.4-5.8-.4-8.6 0-.3-.6-.6-1.4-1-2-2.7.5-5.3 1.3-7.7 2.4-4.9 7.3-6.2 14.4-5.5 21.4 3.2 2.4 6.4 3.8 9.5 4.8.8-1 1.5-2.1 2.1-3.3-1.1-.4-2.2-1-3.2-1.6.3-.2.5-.4.8-.6 6.1 2.8 12.8 2.8 18.8 0 .3.2.5.4.8.6-1 .6-2.1 1.2-3.2 1.6.6 1.2 1.3 2.3 2.1 3.3 3.1-1 6.3-2.4 9.5-4.8.8-8.1-1.3-15.1-5.7-21.4zM25.7 38.4c-1.8 0-3.3-1.7-3.3-3.7s1.5-3.7 3.3-3.7c1.9 0 3.4 1.7 3.3 3.7 0 2-1.5 3.7-3.3 3.7zm12.6 0c-1.8 0-3.3-1.7-3.3-3.7s1.5-3.7 3.3-3.7c1.9 0 3.4 1.7 3.3 3.7 0 2-1.4 3.7-3.3 3.7z"/></svg>`,
        "youtube": `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#FF0000"/><path fill="#FFFFFF" d="M26 22v20l17-10z"/></svg>`,
        "swiggy": `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#FC8019"/><path fill="#FFFFFF" d="M32 13c-8.3 0-15 6.5-15 14.5 0 10.2 13.1 22.4 14.1 23.3.5.4 1.3.4 1.8 0 1-.9 14.1-13.1 14.1-23.3C47 19.5 40.3 13 32 13zm0 19.5c-3 0-5.5-2.5-5.5-5.5S29 21.5 32 21.5s5.5 2.5 5.5 5.5-2.5 5.5-5.5 5.5z"/></svg>`,
        "zomato": `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#E23744"/><text x="32" y="42" text-anchor="middle" font-family="sans-serif" font-weight="900" font-style="italic" font-size="30" fill="#FFFFFF">Z</text></svg>`,
        "otp": `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#F59E0B"/><path fill="#FFFFFF" d="M37 22c-5.5 0-10 4.5-10 10 0 1.4.3 2.7.8 3.9L16 47.7V53h6v-4h4v-4h4l2.1-2.1c1.5.7 3.1 1.1 4.9 1.1 5.5 0 10-4.5 10-10s-4.5-12-10-12zm3 11c-1.7 0-3-1.3-3-3s1.3-3 3-3 3 1.3 3 3-1.3 3-3 3z"/></svg>`,
        "default": `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#5C6BC0"/><path fill="#FFFFFF" d="M32 50c2.2 0 4-1.8 4-4h-8c0 2.2 1.8 4 4 4zm12-12V28c0-6.1-3.3-11.3-9-12.6V14c0-1.7-1.3-3-3-3s-3 1.3-3 3v1.4c-5.7 1.3-9 6.5-9 12.6v10l-4 4v2h32v-2l-4-4z"/></svg>`
    })

    function cleanBaseUrl(): string {
        return root.databaseUrl.replace(/\/+$/, "");
    }

    function resolveAppKey(pkg: string, isOtp: bool, source: string): string {
        const p = (pkg || "").toLowerCase();
        const s = (source || "").toLowerCase();
        if (p.indexOf("whatsapp") !== -1 || s.indexOf("whatsapp") !== -1)
            return "whatsapp";
        if (p.indexOf("instagram") !== -1 || s.indexOf("instagram") !== -1)
            return "instagram";
        if (p.indexOf("snapchat") !== -1 || s.indexOf("snapchat") !== -1)
            return "snapchat";
        if (p.indexOf("calendar") !== -1)
            return "calendar";
        if (p.indexOf("gm") !== -1 || p.indexOf("gmail") !== -1)
            return "gmail";
        if (p.indexOf("telegram") !== -1)
            return "telegram";
        if (p.indexOf("discord") !== -1)
            return "discord";
        if (p.indexOf("youtube") !== -1)
            return "youtube";
        if (p.indexOf("swiggy") !== -1 || s.indexOf("swiggy") !== -1)
            return "swiggy";
        if (p.indexOf("zomato") !== -1 || s.indexOf("zomato") !== -1)
            return "zomato";
        if (p.indexOf("messaging") !== -1 || p.indexOf("mms") !== -1 || p.indexOf("sms") !== -1)
            return "messages";
        if (p.indexOf("dialer") !== -1 || p.indexOf("incallui") !== -1 || p.indexOf("telecom") !== -1 || p.indexOf("phone") !== -1)
            return "phone";
        if (isOtp)
            return "otp";
        return "default";
    }

    function getLogoDataUri(appKey: string): string {
        const svg = root.appLogoSvgs[appKey] || root.appLogoSvgs["default"];
        return "data:image/svg+xml;utf8," + encodeURIComponent(svg);
    }

    function appDisplayName(pkg: string, isOtp: bool, source: string): string {
        if (isOtp)
            return source ? `OTP • ${source}` : "OTP Alert";
        const p = (pkg || "").toLowerCase();
        if (p.indexOf("whatsapp") !== -1)
            return "WhatsApp";
        if (p.indexOf("instagram") !== -1)
            return "Instagram";
        if (p.indexOf("snapchat") !== -1)
            return "Snapchat";
        if (p.indexOf("calendar") !== -1)
            return "Calendar";
        if (p.indexOf("gm") !== -1 || p.indexOf("gmail") !== -1)
            return "Gmail";
        if (p.indexOf("telegram") !== -1)
            return "Telegram";
        if (p.indexOf("discord") !== -1)
            return "Discord";
        if (p.indexOf("youtube") !== -1)
            return "YouTube";
        if (p.indexOf("swiggy") !== -1)
            return "Swiggy";
        if (p.indexOf("zomato") !== -1)
            return "Zomato";
        if (p.indexOf("messaging") !== -1 || p.indexOf("mms") !== -1 || p.indexOf("sms") !== -1)
            return "Messages";
        if (p.indexOf("dialer") !== -1 || p.indexOf("incallui") !== -1 || p.indexOf("telecom") !== -1 || p.indexOf("phone") !== -1)
            return "Phone Call";
        const parts = (pkg || "App").split(".");
        const last = parts[parts.length - 1] || "Notification";
        return last.charAt(0).toUpperCase() + last.slice(1);
    }

    function formatOtpCode(rawCode: string): string {
        const digits = (rawCode || "").replace(/[^0-9]/g, "");
        if (digits.length === 6)
            return digits.slice(0, 3) + " " + digits.slice(3, 6);
        if (digits.length === 8)
            return digits.slice(0, 4) + " " + digits.slice(4, 8);
        return digits || rawCode;
    }

    function computeFingerprint(items: var): string {
        if (!Array.isArray(items) || items.length === 0)
            return "empty";
        const parts = [];
        for (let i = 0; i < items.length; i++) {
            const it = items[i];
            parts.push(`${it.id}:${it.epochMillis}:${it.title}:${it.message}`);
        }
        return parts.join("|");
    }

    function parseNotificationsPayload(data: var): var {
        if (!data || typeof data !== "object")
            return [];

        const items = [];
        let fallbackIdx = 0;

        function toItem(key: string, obj: var): var {
            if (!obj || typeof obj !== "object")
                return null;
            const pkg = String(obj.packageName || "");
            if (pkg.toLowerCase().indexOf("spotify") !== -1)
                return null;

            const isOtp = obj.isOtp === true;
            const source = String(obj.source || "");
            const otp = String(obj.otp || "");
            const sentAt = Number(obj.sentAt || 0);
            const epochMillis = Number(obj.epochMillis || sentAt || (++fallbackIdx));
            const rawTitle = String(obj.title || "");
            const rawMessage = String(obj.message || "");
            const timestamp = String(obj.timestamp || "");

            const title = isOtp ? (source || rawTitle || "OTP") : rawTitle;
            const message = isOtp ? formatOtpCode(otp || rawMessage) : rawMessage;

            if (!title.trim() && !message.trim())
                return null;

            const appKey = resolveAppKey(pkg, isOtp, source || title);

            return {
                id: key,
                packageName: pkg || "android.system",
                title: title || "Notification",
                message: message,
                timestamp: timestamp,
                epochMillis: epochMillis,
                isOtp: isOtp,
                source: source || title,
                otp: otp || (isOtp ? rawMessage : ""),
                appKey: appKey,
                appName: appDisplayName(pkg, isOtp, source || title),
                logoDataUri: getLogoDataUri(appKey)
            };
        }

        if (data.hasOwnProperty("packageName") && data.hasOwnProperty("title")) {
            const single = toItem("root", data);
            if (single)
                items.push(single);
        } else {
            const keys = Object.keys(data);
            for (let i = 0; i < keys.length; i++) {
                const k = keys[i];
                const parsed = toItem(k, data[k]);
                if (parsed)
                    items.push(parsed);
            }
        }

        items.sort((a, b) => b.epochMillis - a.epochMillis);
        return items;
    }

    function applyIncomingItems(items: var, saveToDisk: bool): void {
        if (!Array.isArray(items))
            return;

        const existingById = {};
        for (let i = 0; i < root.notificationsList.length; i++) {
            const ex = root.notificationsList[i];
            if (ex && ex.id) {
                existingById[ex.id] = ex;
            }
        }

        const hydrated = [];
        for (let i = 0; i < items.length; i++) {
            const it = items[i];
            if (!it || typeof it !== "object")
                continue;
            const idStr = String(it.id || "");
            const epochNum = Number(it.epochMillis || 0);
            const titleStr = String(it.title || "Notification");
            const msgStr = String(it.message || "");
            const prev = existingById[idStr];

            if (prev && prev.epochMillis === epochNum && prev.title === titleStr && prev.message === msgStr && prev.logoDataUri) {
                hydrated.push(prev);
            } else {
                const appKey = it.appKey || resolveAppKey(it.packageName || "", it.isOtp === true, it.source || titleStr);
                hydrated.push({
                    id: idStr,
                    packageName: String(it.packageName || ""),
                    title: titleStr,
                    message: msgStr,
                    timestamp: String(it.timestamp || ""),
                    epochMillis: epochNum,
                    isOtp: it.isOtp === true,
                    source: String(it.source || ""),
                    otp: String(it.otp || ""),
                    appKey: appKey,
                    appName: it.appName || appDisplayName(it.packageName || "", it.isOtp === true, it.source || titleStr),
                    logoDataUri: getLogoDataUri(appKey),
                    isLiveArrival: root.initialBatchRendered
                });
            }
        }

        const fp = computeFingerprint(hydrated);
        if (fp !== root.lastPayloadFingerprint) {
            root.lastPayloadFingerprint = fp;
            root.notificationsList = hydrated;
            root.initialBatchRendered = true;
            const serialized = JSON.stringify(hydrated);
            persistentCache.cachedJson = serialized;
            if (saveToDisk) {
                diskCacheView.setText(serialized);
            }
        }
        root.statusText = Tr.tr("Live • %1 active").arg(root.notificationsList.length);
    }

    function fetchNotifications(): void {
        const xhr = new XMLHttpRequest();
        const url = `${cleanBaseUrl()}/${root.notificationsNode}.json`;
        xhr.open("GET", url, true);
        xhr.onreadystatechange = function () {
            if (xhr.readyState !== XMLHttpRequest.DONE)
                return;
            root.isLoading = false;
            if (xhr.status >= 200 && xhr.status < 300) {
                root.isConnected = true;
                try {
                    const parsed = xhr.responseText && xhr.responseText.trim() ? JSON.parse(xhr.responseText) : null;
                    const items = root.parseNotificationsPayload(parsed);
                    root.applyIncomingItems(items, true);
                } catch (e) {
                    root.isConnected = false;
                    root.statusText = Tr.tr("Parse error");
                }
            } else {
                root.isConnected = false;
                root.statusText = Tr.tr("Offline (HTTP %1)").arg(xhr.status);
            }
        };
        root.isLoading = true;
        xhr.send();
    }

    function dismissNotification(notifId: string): void {
        if (!notifId)
            return;
        const remaining = root.notificationsList.filter(item => item.id !== notifId);
        root.applyIncomingItems(remaining, true);

        const xhr = new XMLHttpRequest();
        const targetPath = notifId === "root" ? `${cleanBaseUrl()}/${root.notificationsNode}.json` : `${cleanBaseUrl()}/${root.notificationsNode}/${encodeURIComponent(notifId)}.json`;
        xhr.open("DELETE", targetPath, true);
        xhr.onreadystatechange = function () {
            if (xhr.readyState === XMLHttpRequest.DONE)
                root.fetchNotifications();
        };
        xhr.send();
    }

    function dismissAllNotifications(): void {
        root.applyIncomingItems([], true);
        root.statusText = Tr.tr("Cleared all notifications");

        const xhr = new XMLHttpRequest();
        const url = `${cleanBaseUrl()}/${root.notificationsNode}.json`;
        xhr.open("DELETE", url, true);
        xhr.onreadystatechange = function () {
            if (xhr.readyState === XMLHttpRequest.DONE)
                root.fetchNotifications();
        };
        xhr.send();
    }

    Component.onCompleted: {
        if (persistentCache.cachedJson) {
            try {
                const cached = JSON.parse(persistentCache.cachedJson);
                if (Array.isArray(cached) && cached.length > 0) {
                    root.applyIncomingItems(cached, false);
                }
            } catch (e) {}
        }
        root.fetchNotifications();
    }

    onPaneActiveChanged: {
        if (paneActive)
            root.fetchNotifications();
    }

    Timer {
        id: pollTimer

        interval: 2500
        repeat: true
        running: root.visible && root.paneActive
        onTriggered: root.fetchNotifications()
    }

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
                color: Colours.palette.m3primaryContainer

                MaterialIcon {
                    anchors.centerIn: parent
                    text: "notifications_active"
                    fontStyle: Tokens.font.icon.medium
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
                        text: Tr.tr("Notifications")
                        font: Tokens.font.title.builders.small.weight(Font.DemiBold).build()
                        color: Colours.palette.m3onSurface
                    }

                    StyledRect {
                        visible: root.notificationsList.length > 0
                        implicitWidth: countText.implicitWidth + Tokens.padding.small * 1.6
                        implicitHeight: countText.implicitHeight + 2
                        radius: Tokens.rounding.full
                        color: Colours.palette.m3primary

                        StyledText {
                            id: countText

                            anchors.centerIn: parent
                            text: String(root.notificationsList.length)
                            font: Tokens.font.body.builders.small.weight(Font.Bold).build()
                            color: Colours.palette.m3onPrimary
                        }
                    }
                }

                RowLayout {
                    spacing: Tokens.spacing.extraSmall

                    StyledRect {
                        implicitWidth: 7
                        implicitHeight: 7
                        radius: Tokens.rounding.full
                        color: root.isConnected ? Colours.palette.m3primary : Colours.palette.m3error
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

            IconButton {
                icon: "refresh"
                type: IconButton.Tonal
                isRound: true
                onClicked: root.fetchNotifications()
            }

            IconButton {
                visible: root.notificationsList.length > 0
                icon: "clear_all"
                type: IconButton.Tonal
                isRound: true
                onClicked: root.dismissAllNotifications()
            }
        }

        // Empty State vs Notification Feed
        Item {
            Layout.fillWidth: true
            Layout.fillHeight: true

            Loader {
                anchors.centerIn: parent
                active: root.notificationsList.length === 0
                asynchronous: true

                sourceComponent: ColumnLayout {
                    spacing: Tokens.spacing.small

                    MaterialShape {
                        Layout.alignment: Qt.AlignHCenter
                        color: Colours.palette.m3surfaceContainerHigh
                        implicitSize: emptyIcon.implicitHeight + Tokens.padding.extraLarge * 1.2
                        shape: MaterialShape.ClamShell

                        MaterialIcon {
                            id: emptyIcon

                            anchors.centerIn: parent
                            text: "notifications_off"
                            fontStyle: Tokens.font.icon.builders.extraLarge.scale(1.3).build()
                            color: Colours.palette.m3onSurfaceVariant
                        }
                    }

                    StyledText {
                        Layout.alignment: Qt.AlignHCenter
                        text: Tr.tr("All caught up")
                        font: Tokens.font.title.medium
                        color: Colours.palette.m3onSurface
                    }

                    StyledText {
                        Layout.alignment: Qt.AlignHCenter
                        text: Tr.tr("Phone alerts appear here")
                        font: Tokens.font.body.small
                        color: Colours.palette.m3onSurfaceVariant
                    }
                }
            }

            ClippingRectangle {
                anchors.fill: parent
                visible: root.notificationsList.length > 0
                radius: Tokens.rounding.large
                color: "transparent"

                StyledFlickable {
                    id: notifFlickable

                    anchors.fill: parent
                    anchors.rightMargin: scrollBar.implicitWidth + Tokens.spacing.extraSmall
                    flickableDirection: Flickable.VerticalFlick
                    contentWidth: width
                    contentHeight: notifColumn.implicitHeight

                    ColumnLayout {
                        id: notifColumn

                        width: notifFlickable.width
                        spacing: Tokens.spacing.small

                        Repeater {
                            model: ScriptModel {
                                values: root.notificationsList
                                objectProp: "id"
                            }

                            delegate: StyledRect {
                                id: notifCard

                                required property int index
                                required property var modelData

                                readonly property bool isOtpCard: modelData.isOtp === true
                                property bool isDismissing: false
                                property real enterOpacity: 0
                                property real enterOffsetY: modelData.isLiveArrival ? -16 : 10
                                property real enterOffsetX: 0
                                property real enterScale: modelData.isLiveArrival ? 0.94 : 0.98

                                Layout.fillWidth: true
                                implicitHeight: cardRow.implicitHeight + Tokens.padding.small * 2
                                radius: Tokens.rounding.medium
                                color: isOtpCard ? Colours.palette.m3tertiaryContainer : Colours.tPalette.m3surfaceContainer

                                opacity: enterOpacity
                                scale: enterScale
                                transform: Translate {
                                    x: notifCard.enterOffsetX
                                    y: notifCard.enterOffsetY
                                }

                                Component.onCompleted: {
                                    staggerTimer.interval = modelData.isLiveArrival ? 10 : Math.min(index * 30, 140);
                                    staggerTimer.start();
                                }

                                Timer {
                                    id: staggerTimer

                                    repeat: false
                                    onTriggered: {
                                        notifCard.enterOpacity = 1;
                                        notifCard.enterOffsetY = 0;
                                        notifCard.enterScale = 1.0;
                                    }
                                }

                                Timer {
                                    id: dismissFinishTimer

                                    interval: 180
                                    repeat: false
                                    onTriggered: root.dismissNotification(notifCard.modelData.id)
                                }

                                Behavior on enterOpacity {
                                    Anim {
                                        type: Anim.DefaultEffects
                                    }
                                }

                                Behavior on enterOffsetY {
                                    Anim {
                                        easing: Tokens.anim.emphasizedDecel
                                    }
                                }

                                Behavior on enterOffsetX {
                                    Anim {
                                        easing: Tokens.anim.emphasized
                                    }
                                }

                                Behavior on enterScale {
                                    Anim {
                                        easing: Tokens.anim.emphasizedDecel
                                    }
                                }

                                RowLayout {
                                    id: cardRow

                                    anchors.fill: parent
                                    anchors.margins: Tokens.padding.small
                                    spacing: Tokens.spacing.small

                                    Item {
                                        Layout.alignment: Qt.AlignTop
                                        implicitWidth: 38
                                        implicitHeight: 38

                                        Image {
                                            anchors.fill: parent
                                            source: notifCard.modelData.logoDataUri
                                            sourceSize: Qt.size(76, 76)
                                            fillMode: Image.PreserveAspectFit
                                            smooth: true
                                            mipmap: true
                                        }

                                        StyledRect {
                                            visible: notifCard.isOtpCard
                                            anchors.right: parent.right
                                            anchors.bottom: parent.bottom
                                            anchors.rightMargin: -2
                                            anchors.bottomMargin: -2
                                            implicitWidth: 18
                                            implicitHeight: 18
                                            radius: Tokens.rounding.full
                                            color: Colours.palette.m3tertiary
                                            border.width: 2
                                            border.color: notifCard.color

                                            MaterialIcon {
                                                anchors.centerIn: parent
                                                text: "key"
                                                fontStyle: Tokens.font.icon.small
                                                color: Colours.palette.m3onTertiary
                                                fill: 1
                                            }
                                        }
                                    }

                                    ColumnLayout {
                                        Layout.fillWidth: true
                                        spacing: 2

                                        RowLayout {
                                            Layout.fillWidth: true
                                            spacing: Tokens.spacing.extraSmall

                                            StyledText {
                                                Layout.fillWidth: true
                                                text: notifCard.modelData.title
                                                font: Tokens.font.body.builders.medium.weight(Font.DemiBold).build()
                                                color: notifCard.isOtpCard ? Colours.palette.m3onTertiaryContainer : Colours.palette.m3onSurface
                                                elide: Text.ElideRight
                                                maximumLineCount: 1
                                            }

                                            StyledRect {
                                                implicitWidth: appTagText.implicitWidth + Tokens.padding.small
                                                implicitHeight: appTagText.implicitHeight + 2
                                                radius: Tokens.rounding.small
                                                color: notifCard.isOtpCard ? Colours.palette.m3tertiary : Colours.palette.m3surfaceContainerHighest

                                                StyledText {
                                                    id: appTagText

                                                    anchors.centerIn: parent
                                                    text: notifCard.modelData.appName
                                                    font: Tokens.font.body.builders.small.weight(Font.Medium).build()
                                                    color: notifCard.isOtpCard ? Colours.palette.m3onTertiary : Colours.palette.m3onSurfaceVariant
                                                }
                                            }

                                            StyledText {
                                                visible: Boolean(notifCard.modelData.timestamp)
                                                text: notifCard.modelData.timestamp
                                                font: Tokens.font.body.small
                                                color: notifCard.isOtpCard ? Colours.palette.m3onTertiaryContainer : Colours.palette.m3onSurfaceVariant
                                                opacity: 0.85
                                            }
                                        }

                                        StyledText {
                                            Layout.fillWidth: true
                                            text: notifCard.modelData.message
                                            font: notifCard.isOtpCard ? Tokens.font.title.builders.medium.weight(Font.Bold).build() : Tokens.font.body.small
                                            color: notifCard.isOtpCard ? Colours.palette.m3onTertiaryContainer : Colours.palette.m3onSurfaceVariant
                                            wrapMode: Text.Wrap
                                            maximumLineCount: 3
                                            elide: Text.ElideRight
                                        }
                                    }

                                    IconButton {
                                        Layout.alignment: Qt.AlignVCenter
                                        icon: "close"
                                        type: IconButton.Text
                                        isRound: true
                                        disabled: notifCard.isDismissing
                                        onClicked: {
                                            notifCard.isDismissing = true;
                                            notifCard.enterOpacity = 0;
                                            notifCard.enterOffsetX = 60;
                                            notifCard.enterScale = 0.95;
                                            dismissFinishTimer.start();
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                StyledScrollBar {
                    id: scrollBar

                    anchors.top: parent.top
                    anchors.bottom: parent.bottom
                    anchors.right: parent.right
                    flickable: notifFlickable
                }
            }
        }
    }
}
