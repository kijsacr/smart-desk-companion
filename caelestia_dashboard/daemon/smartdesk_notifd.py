#!/usr/bin/env python3
"""Smart Desk Companion standalone desktop notification daemon.

Polls Firebase Realtime Database (/notifications.json) in the background so
desktop notifications appear after login even if the Caelestia dashboard has
never been opened, and pre-warms the shared cache file read by NotificationsPane.
"""

from __future__ import annotations

import fcntl
import json
import os
import signal
import subprocess
import sys
import time
import urllib.request

DATABASE_URL = os.environ.get(
    "SMARTDESK_DATABASE_URL",
    "https://smart-desk-companion-cf7fd-default-rtdb.asia-southeast1.firebasedatabase.app",
).rstrip("/")
NOTIFICATIONS_NODE = os.environ.get("SMARTDESK_NOTIFICATIONS_NODE", "notifications")
DB_URL = f"{DATABASE_URL}/{NOTIFICATIONS_NODE}.json"

LOCK_PATH = "/tmp/smartdesk_notif_daemon.lock"
CACHE_PATH = "/tmp/smartdesk_phone_notifs_cache.json"
SEEN_PATH = "/tmp/smartdesk_phone_notifs_seen.json"
ICON_DIR = "/tmp/smartdesk_app_icons"
POLL_INTERVAL_SECONDS = 2.5

APP_LOGO_SVGS = {
    "whatsapp": '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#25D366"/><path fill="#FFFFFF" d="M32.1 12C21.1 12 12.2 20.9 12.2 31.8c0 3.5.9 6.9 2.7 9.9L12 52l10.6-2.8c2.9 1.6 6.1 2.4 9.5 2.4 11 0 19.9-8.9 19.9-19.8C52 20.9 43.1 12 32.1 12zm11.6 28.1c-.5 1.4-2.8 2.6-4 2.8-1.1.2-2.5.3-4-.2-.9-.3-2.1-.7-3.6-1.4-6.4-2.8-10.6-9.2-10.9-9.6-.3-.4-2.6-3.5-2.6-6.6 0-3.1 1.6-4.7 2.2-5.3.6-.6 1.3-.8 1.7-.8.4 0 .8 0 1.2.1.4 0 .9-.1 1.4 1.1.5 1.3 1.8 4.4 2 4.7.2.3.3.7.1 1.1-.2.4-.3.7-.6 1-.3.4-.7.8-1 1.1-.3.3-.7.7-.3 1.3.4.6 1.7 2.8 3.6 4.5 2.5 2.2 4.6 2.9 5.2 3.2.6.3 1 .2 1.4-.2.4-.4 1.6-1.9 2-2.5.4-.6.9-.5 1.5-.3.6.2 3.8 1.8 4.4 2.1.6.3 1.1.5 1.2.8.2.3.2 1.7-.3 3.1z"/></svg>',
    "instagram": '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><defs><linearGradient id="ig" x1="0%" y1="100%" x2="100%" y2="0%"><stop offset="0%" stop-color="#FEDA75"/><stop offset="25%" stop-color="#FA7E1E"/><stop offset="50%" stop-color="#D62976"/><stop offset="75%" stop-color="#962FBF"/><stop offset="100%" stop-color="#4F5BD5"/></linearGradient></defs><rect width="64" height="64" rx="16" fill="url(#ig)"/><rect x="14" y="14" width="36" height="36" rx="10" fill="none" stroke="#FFFFFF" stroke-width="3.8"/><circle cx="32" cy="32" r="8.8" fill="none" stroke="#FFFFFF" stroke-width="3.8"/><circle cx="42.5" cy="21.5" r="2.4" fill="#FFFFFF"/></svg>',
    "snapchat": '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#FFFC00"/><path fill="#FFFFFF" stroke="#111111" stroke-width="2.4" stroke-linejoin="round" d="M32 14c-6.8 0-11.2 4.5-11.2 11.4v3.4c-1.1.2-2.4-.2-3.4.5-.8.6-.7 1.8.2 2.4 1.1.7 2.4.9 3.1 1.6.5.6-.3 2.5-1.9 4.5-1.8 2.2-4.3 3.4-5.7 3.9-.9.3-1.2 1.2-.8 2 .6 1.2 2.9 1.8 5.2 2.2.5.1.8.6 1 1.4.2.9.8 1.2 1.7 1.2 1.1 0 2.5-.3 4.1-.3 1.7 0 3.1.9 4.5 1.8 1 .6 2 1 3.2 1s2.2-.4 3.2-1c1.4-.9 2.8-1.8 4.5-1.8 1.6 0 3 .3 4.1.3.9 0 1.5-.3 1.7-1.2.2-.8.5-1.3 1-1.4 2.3-.4 4.6-1 5.2-2.2.4-.8.1-1.7-.8-2-1.4-.5-3.9-1.7-5.7-3.9-1.6-2-2.4-3.9-1.9-4.5.7-.7 2-.9 3.1-1.6.9-.6 1-1.8.2-2.4-1-.7-2.3-.3-3.4-.5v-3.4C43.2 18.5 38.8 14 32 14z"/></svg>',
    "gmail": '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#FFFFFF"/><path fill="#4285F4" d="M14 23.5v22c0 1.9 1.6 3.5 3.5 3.5H21V30.8l-7-5.3z"/><path fill="#34A853" d="M43 49h3.5c1.9 0 3.5-1.6 3.5-3.5v-22l-7 5.3V49z"/><path fill="#EA4335" d="M43 20.2L32 28.6 21 20.2V16l11 8.4L43 16v4.2z"/><path fill="#C5221F" d="M14 20.3v3.2l7 5.3V20.2l-3.1-2.4c-2.1-1.6-3.9-.2-3.9 2.5z"/><path fill="#FBBC04" d="M50 20.3c0-2.7-1.8-4.1-3.9-2.5L43 20.2v8.6l7-5.3v-3.2z"/></svg>',
    "calendar": '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#FFFFFF"/><path fill="#4285F4" d="M15 15h24v10H15z"/><path fill="#EA4335" d="M39 15h10v10H39z"/><path fill="#FBBC04" d="M39 25h10v14H39z"/><path fill="#34A853" d="M15 39h24v10H15z"/><path fill="#1967D2" d="M15 25h10v14H15z"/><path fill="#34A853" d="M39 39h10l-10 10z"/><text x="32" y="37" text-anchor="middle" font-family="sans-serif" font-weight="bold" font-size="14" fill="#1A73E8">31</text></svg>',
    "messages": '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#1A73E8"/><path fill="#8AB4F8" d="M22 17h24c2.8 0 5 2.2 5 5v14c0 2.8-2.2 5-5 5H27l-5 5V22c0-2.8 2.2-5 5-5z"/><path fill="#FFFFFF" d="M18 22h24c2.8 0 5 2.2 5 5v13c0 2.8-2.2 5-5 5H23l-7 6V27c0-2.8 2.2-5 5-5z"/><rect x="23" y="29" width="14" height="2.6" rx="1.3" fill="#1A73E8"/><rect x="23" y="34.5" width="10" height="2.6" rx="1.3" fill="#1A73E8"/></svg>',
    "phone": '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#00C853"/><path fill="#FFFFFF" d="M44.7 38.6c-2.4 0-4.7-.4-6.9-1.1-.7-.2-1.5-.1-2 .5l-4.4 4.4c-5.6-2.9-10.3-7.5-13.2-13.2l4.4-4.4c.6-.6.7-1.4.5-2.1-.7-2.2-1.1-4.5-1.1-6.9 0-1.1-.9-2-2-2H14c-1.1 0-2 .9-2 2 0 18.8 15.2 34 34 34 1.1 0 2-.9 2-2v-6.1c0-1.2-.9-2.1-2-2.1z"/></svg>',
    "telegram": '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#2AABEE"/><path fill="#FFFFFF" d="M46.9 18.6L14.2 31.2c-2.2.9-2.2 2.1-.4 2.7l8.4 2.6 19.4-12.2c.9-.6 1.8-.3 1.1.4L27 38.9l-.6 8.6c.9 0 1.3-.4 1.8-.9l4.1-4 8.5 6.3c1.6.9 2.7.4 3.1-1.5l5.5-26c.6-2.3-.9-3.3-2.5-2.8z"/></svg>',
    "discord": '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#5865F2"/><path fill="#FFFFFF" d="M44.8 21.3c-2.4-1.1-5-1.9-7.7-2.4-.3.6-.7 1.4-1 2-2.9-.4-5.8-.4-8.6 0-.3-.6-.6-1.4-1-2-2.7.5-5.3 1.3-7.7 2.4-4.9 7.3-6.2 14.4-5.5 21.4 3.2 2.4 6.4 3.8 9.5 4.8.8-1 1.5-2.1 2.1-3.3-1.1-.4-2.2-1-3.2-1.6.3-.2.5-.4.8-.6 6.1 2.8 12.8 2.8 18.8 0 .3.2.5.4.8.6-1 .6-2.1 1.2-3.2 1.6.6 1.2 1.3 2.3 2.1 3.3 3.1-1 6.3-2.4 9.5-4.8.8-8.1-1.3-15.1-5.7-21.4zM25.7 38.4c-1.8 0-3.3-1.7-3.3-3.7s1.5-3.7 3.3-3.7c1.9 0 3.4 1.7 3.3 3.7 0 2-1.5 3.7-3.3 3.7zm12.6 0c-1.8 0-3.3-1.7-3.3-3.7s1.5-3.7 3.3-3.7c1.9 0 3.4 1.7 3.3 3.7 0 2-1.4 3.7-3.3 3.7z"/></svg>',
    "youtube": '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#FF0000"/><path fill="#FFFFFF" d="M26 22v20l17-10z"/></svg>',
    "swiggy": '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#FC8019"/><path fill="#FFFFFF" d="M32 13c-8.3 0-15 6.5-15 14.5 0 10.2 13.1 22.4 14.1 23.3.5.4 1.3.4 1.8 0 1-.9 14.1-13.1 14.1-23.3C47 19.5 40.3 13 32 13zm0 19.5c-3 0-5.5-2.5-5.5-5.5S29 21.5 32 21.5s5.5 2.5 5.5 5.5-2.5 5.5-5.5 5.5z"/></svg>',
    "zomato": '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#E23744"/><text x="32" y="42" text-anchor="middle" font-family="sans-serif" font-weight="900" font-style="italic" font-size="30" fill="#FFFFFF">Z</text></svg>',
    "otp": '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#F59E0B"/><path fill="#FFFFFF" d="M37 22c-5.5 0-10 4.5-10 10 0 1.4.3 2.7.8 3.9L16 47.7V53h6v-4h4v-4h4l2.1-2.1c1.5.7 3.1 1.1 4.9 1.1 5.5 0 10-4.5 10-10s-4.5-12-10-12zm3 11c-1.7 0-3-1.3-3-3s1.3-3 3-3 3 1.3 3 3-1.3 3-3 3z"/></svg>',
    "default": '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 64 64"><rect width="64" height="64" rx="16" fill="#5C6BC0"/><path fill="#FFFFFF" d="M32 50c2.2 0 4-1.8 4-4h-8c0 2.2 1.8 4 4 4zm12-12V28c0-6.1-3.3-11.3-9-12.6V14c0-1.7-1.3-3-3-3s-3 1.3-3 3v1.4c-5.7 1.3-9 6.5-9 12.6v10l-4 4v2h32v-2l-4-4z"/></svg>',
}


def resolve_key(pkg: str, is_otp: bool, source: str) -> str:
    p = (pkg or "").lower()
    s = (source or "").lower()
    if "whatsapp" in p or "whatsapp" in s:
        return "whatsapp"
    if "instagram" in p or "instagram" in s:
        return "instagram"
    if "snapchat" in p or "snapchat" in s:
        return "snapchat"
    if "calendar" in p:
        return "calendar"
    if "gm" in p or "gmail" in p:
        return "gmail"
    if "telegram" in p:
        return "telegram"
    if "discord" in p:
        return "discord"
    if "youtube" in p:
        return "youtube"
    if "swiggy" in p or "swiggy" in s:
        return "swiggy"
    if "zomato" in p or "zomato" in s:
        return "zomato"
    if "messaging" in p or "mms" in p or "sms" in p:
        return "messages"
    if "dialer" in p or "incallui" in p or "telecom" in p or "phone" in p:
        return "phone"
    if is_otp:
        return "otp"
    return "default"


def app_name(pkg: str, is_otp: bool, source: str) -> str:
    if is_otp:
        return f"OTP • {source}" if source else "OTP Alert"
    p = (pkg or "").lower()
    if "whatsapp" in p:
        return "WhatsApp"
    if "instagram" in p:
        return "Instagram"
    if "snapchat" in p:
        return "Snapchat"
    if "calendar" in p:
        return "Calendar"
    if "gm" in p or "gmail" in p:
        return "Gmail"
    if "telegram" in p:
        return "Telegram"
    if "discord" in p:
        return "Discord"
    if "youtube" in p:
        return "YouTube"
    if "swiggy" in p:
        return "Swiggy"
    if "zomato" in p:
        return "Zomato"
    if "messaging" in p or "mms" in p or "sms" in p:
        return "Messages"
    if "dialer" in p or "incallui" in p or "telecom" in p or "phone" in p:
        return "Phone Call"
    last = (pkg or "App").split(".")[-1] or "Notification"
    return last[:1].upper() + last[1:]


def fmt_otp(code: str) -> str:
    digits = "".join(ch for ch in (code or "") if ch.isdigit())
    if len(digits) == 6:
        return digits[:3] + " " + digits[3:]
    if len(digits) == 8:
        return digits[:4] + " " + digits[4:]
    return digits or code


def ensure_icons() -> None:
    os.makedirs(ICON_DIR, exist_ok=True)
    for key, svg in APP_LOGO_SVGS.items():
        path = os.path.join(ICON_DIR, f"{key}.svg")
        if not os.path.exists(path):
            with open(path, "w", encoding="utf-8") as f:
                f.write(svg)


def main() -> int:
    lock_fd = open(LOCK_PATH, "w", encoding="utf-8")
    try:
        fcntl.flock(lock_fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except IOError:
        return 0

    stop = False

    def _on_sig(_signum: int, _frame: object) -> None:
        nonlocal stop
        stop = True

    signal.signal(signal.SIGTERM, _on_sig)
    signal.signal(signal.SIGINT, _on_sig)

    ensure_icons()

    try:
        with open(SEEN_PATH, "r", encoding="utf-8") as f:
            seen = set(json.load(f))
        first_run = False
    except Exception:
        seen = set()
        first_run = True

    last_cache_str = ""
    while not stop:
        try:
            req = urllib.request.Request(DB_URL, headers={"Accept": "application/json"})
            with urllib.request.urlopen(req, timeout=4) as resp:
                raw = resp.read().decode("utf-8").strip()
                data = json.loads(raw) if raw else None

            items = []
            if isinstance(data, dict):
                entries = (
                    [("root", data)]
                    if ("packageName" in data and "title" in data)
                    else list(data.items())
                )
                idx = 0
                for k, obj in entries:
                    if not isinstance(obj, dict):
                        continue
                    pkg = str(obj.get("packageName") or "")
                    if "spotify" in pkg.lower():
                        continue
                    is_otp = obj.get("isOtp") is True
                    source = str(obj.get("source") or "")
                    otp = str(obj.get("otp") or "")
                    sent_at = int(obj.get("sentAt") or 0)
                    idx += 1
                    epoch = int(obj.get("epochMillis") or sent_at or idx)
                    raw_t = str(obj.get("title") or "")
                    raw_m = str(obj.get("message") or "")
                    ts = str(obj.get("timestamp") or "")
                    title = (source or raw_t or "OTP") if is_otp else raw_t
                    msg = fmt_otp(otp or raw_m) if is_otp else raw_m
                    if not title.strip() and not msg.strip():
                        continue
                    akey = resolve_key(pkg, is_otp, source or title)
                    aname = app_name(pkg, is_otp, source or title)
                    items.append(
                        {
                            "id": str(k),
                            "packageName": pkg or "android.system",
                            "title": title or "Notification",
                            "message": msg,
                            "timestamp": ts,
                            "epochMillis": epoch,
                            "isOtp": is_otp,
                            "source": source or title,
                            "otp": otp or (raw_m if is_otp else ""),
                            "appKey": akey,
                            "appName": aname,
                        }
                    )

            items.sort(key=lambda x: x["epochMillis"], reverse=True)
            cache_str = json.dumps(items)
            if cache_str != last_cache_str:
                last_cache_str = cache_str
                tmp_c = CACHE_PATH + ".tmp"
                with open(tmp_c, "w", encoding="utf-8") as f:
                    f.write(cache_str)
                os.replace(tmp_c, CACHE_PATH)

            seen_dirty = False
            now_ms = int(time.time() * 1000)
            for it in items:
                sig = f"{it['id']}_{it['epochMillis']}"
                if sig not in seen:
                    seen.add(sig)
                    seen_dirty = True
                    if not first_run or (
                        it["epochMillis"] > 0 and abs(now_ms - it["epochMillis"]) < 25000
                    ):
                        icon_file = os.path.join(ICON_DIR, f"{it['appKey']}.svg")
                        summary = (
                            f"OTP • {it['title']}"
                            if it["isOtp"]
                            else f"{it['title']} ({it['appName']})"
                        )
                        body = (
                            f"Verification code: {it['message']}"
                            if it["isOtp"]
                            else it["message"]
                        )
                        urg = "critical" if it["isOtp"] else "normal"
                        subprocess.Popen(
                            [
                                "notify-send",
                                "-a",
                                it["appName"],
                                "-u",
                                urg,
                                "-i",
                                icon_file,
                                "-h",
                                f"STRING:image-path:{icon_file}",
                                summary,
                                body,
                            ]
                        )
            first_run = False
            if seen_dirty:
                tmp_s = SEEN_PATH + ".tmp"
                with open(tmp_s, "w", encoding="utf-8") as f:
                    json.dump(list(seen)[-200:], f)
                os.replace(tmp_s, SEEN_PATH)
        except Exception:
            pass

        time.sleep(POLL_INTERVAL_SECONDS)

    return 0


if __name__ == "__main__":
    sys.exit(main())
