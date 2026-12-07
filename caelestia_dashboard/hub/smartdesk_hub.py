#!/usr/bin/env python3
"""Smart Desk Companion Hub Server (stdlib only).

Owns:
  - Local file store (~/SmartDeskHub) with streamed upload, HTTP Range download,
    retention sweep, and loopback-only local file add.
  - Clipboard store (20 items, 8 KB max, 24 h expiry, pin exemption) + Wayland
    wl-paste/wl-copy bridge with SHA-256 echo suppression.
  - HTTP API bound strictly to 127.0.0.1 and the Tailscale IPv4 address.
    Never binds 0.0.0.0 or any LAN interface.
"""

from __future__ import annotations

import argparse
import errno
import fcntl
import hashlib
import hmac
import ipaddress
import json
import logging
import mimetypes
import os
import re
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
import uuid
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Tuple

LOG = logging.getLogger("smartdesk.hub")

DEFAULT_CONFIG: Dict[str, Any] = {
    "port": 8765,
    "storeDir": "~/SmartDeskHub",
    "retentionDays": 7,
    "maxItemsShown": 50,
    "maxFileBytes": 4 * 1024 * 1024 * 1024,  # 4 GiB
    "minFreeBytes": 100 * 1024 * 1024,       # 100 MiB free-space guard
    "clipboardMaxItems": 20,
    "clipboardMaxBytes": 8 * 1024,           # 8 KiB
    "clipboardExpiryHours": 24,
    "clipboardAutoSync": True,
}

ITEM_ID_RE = re.compile(r"^[a-f0-9]{16,64}$")
CONTROL_CHAR_RE = re.compile(r"[\x00-\x1f\x7f]")
TAILSCALE_CGNAT_NET = ipaddress.IPv4Network("100.64.0.0/10")

CHUNK_SIZE = 64 * 1024
ECHO_SUPPRESS_SECONDS = 3.5
CLIPBOARD_POLL_SECONDS = 0.7
TAILSCALE_WATCH_SECONDS = 10.0
SWEEP_INTERVAL_SECONDS = 3600.0
TEMP_ORPHAN_MAX_AGE_SECONDS = 24 * 3600.0
FICLONE_IOCTL = 0x40049409  # Linux ioctl for Btrfs/XFS reflink copy


def is_tailscale_ipv4(addr: str) -> bool:
    try:
        ip = ipaddress.IPv4Address(addr.strip())
    except ValueError:
        return False
    return ip in TAILSCALE_CGNAT_NET


def is_loopback_peer(peer_ip: str) -> bool:
    try:
        return ipaddress.ip_address(peer_ip).is_loopback
    except ValueError:
        return False


def validate_client_filename(raw_name: str) -> str:
    """Validate and sanitize a client-supplied filename.

    Rejects path traversal (`..`), path separators, control characters,
    leading dots, and empty names.
    """
    if not isinstance(raw_name, str):
        raise ValueError("Filename must be a string")
    if "\x00" in raw_name or CONTROL_CHAR_RE.search(raw_name):
        raise ValueError("Filename contains control characters")
    if "/" in raw_name or "\\" in raw_name:
        raise ValueError("Filename must not contain path separators")
    cleaned = raw_name.strip()
    if not cleaned:
        raise ValueError("Filename is empty")
    if cleaned in (".", "..") or ".." in cleaned:
        raise ValueError("Filename must not contain '..'")
    if cleaned.startswith("."):
        raise ValueError("Filename must not start with a dot")
    if len(cleaned) > 255:
        stem, ext = os.path.splitext(cleaned)
        ext = ext[:32]
        cleaned = stem[: 255 - len(ext)] + ext
    return cleaned


def deduplicate_filename(name: str, existing_names: set[str]) -> str:
    """Deduplicate display filenames using `name (2).ext`."""
    if name not in existing_names:
        return name
    stem, ext = os.path.splitext(name)
    counter = 2
    while True:
        candidate = f"{stem} ({counter}){ext}"
        if candidate not in existing_names:
            return candidate
        counter += 1


def safe_content_disposition(filename: str) -> str:
    """Build a safe RFC 5987 Content-Disposition header value."""
    safe_ascii = re.sub(r'[^A-Za-z0-9._ ()-]', "_", filename).strip() or "download"
    utf8_quoted = urllib.parse.quote(filename, safe="")
    return f'attachment; filename="{safe_ascii}"; filename*=UTF-8\'\'{utf8_quoted}'


def parse_range_header(range_header: str, total_size: int) -> Optional[Tuple[int, int]]:
    """Parse a single-range HTTP Range header.

    Returns (start, end) inclusive, or None if invalid/unsatisfiable.
    """
    if total_size <= 0 or not range_header:
        return None
    header = range_header.strip()
    if not header.lower().startswith("bytes="):
        return None
    spec = header[6:].strip()
    if "," in spec or "-" not in spec:
        return None
    start_s, end_s = spec.split("-", 1)
    start_s = start_s.strip()
    end_s = end_s.strip()
    try:
        if start_s == "":
            # Suffix range: bytes=-N
            suffix = int(end_s)
            if suffix <= 0:
                return None
            if suffix >= total_size:
                return (0, total_size - 1)
            return (total_size - suffix, total_size - 1)
        start = int(start_s)
        if start < 0 or start >= total_size:
            return None
        if end_s == "":
            return (start, total_size - 1)
        end = int(end_s)
        if end < start:
            return None
        return (start, min(end, total_size - 1))
    except ValueError:
        return None


def atomic_write_json(path: Path, data: Any, mode: int = 0o600) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_name(f".{path.name}.{os.getpid()}.{threading.get_ident()}.tmp")
    payload = json.dumps(data, indent=2, ensure_ascii=False).encode("utf-8")
    fd = os.open(tmp_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, mode)
    try:
        os.write(fd, payload)
        os.fsync(fd)
    finally:
        os.close(fd)
    os.chmod(tmp_path, mode)
    os.replace(tmp_path, path)


def copy_file_reflink(src: Path, dst: Path, mode: int = 0o600) -> int:
    """Copy src to dst using Linux FICLONE reflink when supported, else stream."""
    dst.parent.mkdir(parents=True, exist_ok=True)
    src_fd = os.open(src, os.O_RDONLY)
    dst_fd = os.open(dst, os.O_WRONLY | os.O_CREAT | os.O_EXCL, mode)
    try:
        try:
            fcntl.ioctl(dst_fd, FICLONE_IOCTL, src_fd)
            os.fsync(dst_fd)
            os.chmod(dst, mode)
            return os.fstat(dst_fd).st_size
        except OSError:
            # Reflink unsupported on this filesystem; fall back to streamed copy.
            total = 0
            while True:
                buf = os.read(src_fd, CHUNK_SIZE)
                if not buf:
                    break
                mv = memoryview(buf)
                written = 0
                while written < len(buf):
                    n = os.write(dst_fd, mv[written:])
                    written += n
                total += len(buf)
            os.fsync(dst_fd)
            os.chmod(dst, mode)
            return total
    except Exception:
        try:
            os.unlink(dst)
        except OSError:
            pass
        raise
    finally:
        os.close(src_fd)
        os.close(dst_fd)


def load_or_create_config(config_dir: Path) -> Dict[str, Any]:
    config_dir.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(config_dir, 0o700)
    except OSError:
        pass
    cfg_path = config_dir / "hub.json"
    merged = dict(DEFAULT_CONFIG)
    if cfg_path.exists():
        try:
            loaded = json.loads(cfg_path.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                merged.update(loaded)
        except Exception as exc:
            LOG.warning("Failed to parse %s (%s); using defaults", cfg_path, exc)
    else:
        atomic_write_json(cfg_path, merged, mode=0o600)
    return merged


def load_or_create_token(config_dir: Path) -> str:
    config_dir.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(config_dir, 0o700)
    except OSError:
        pass
    token_path = config_dir / "hub_token"
    if token_path.exists():
        token = token_path.read_text(encoding="utf-8").strip()
        if len(token) >= 16:
            try:
                os.chmod(token_path, 0o600)
            except OSError:
                pass
            return token
    token = secrets.token_urlsafe(32)
    fd = os.open(token_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        os.write(fd, (token + "\n").encode("utf-8"))
        os.fsync(fd)
    finally:
        os.close(fd)
    os.chmod(token_path, 0o600)
    return token


def query_tailscale_network() -> Tuple[Optional[str], Optional[str]]:
    """Return (tailscale_ipv4, magicdns_name) or (None, None) if unavailable."""
    ts_ip: Optional[str] = None
    ts_dns: Optional[str] = None
    try:
        res = subprocess.run(
            ["tailscale", "ip", "-4"],
            capture_output=True,
            text=True,
            timeout=3,
            check=False,
        )
        if res.returncode == 0:
            for line in res.stdout.splitlines():
                candidate = line.strip()
                if is_tailscale_ipv4(candidate):
                    ts_ip = candidate
                    break
    except (FileNotFoundError, subprocess.SubprocessError, OSError):
        return (None, None)

    if ts_ip:
        try:
            st = subprocess.run(
                ["tailscale", "status", "--json"],
                capture_output=True,
                text=True,
                timeout=3,
                check=False,
            )
            if st.returncode == 0 and st.stdout.strip():
                data = json.loads(st.stdout)
                self_node = data.get("Self") or {}
                dns_name = str(self_node.get("DNSName") or "").rstrip(".")
                if dns_name:
                    ts_dns = dns_name
        except Exception:
            pass
    return (ts_ip, ts_dns)


class HubStore:
    """Thread-safe persistent store for Share Hub items and clipboard history."""

    def __init__(
        self,
        config_dir: Path,
        config: Dict[str, Any],
        token: str,
        on_remote_clipboard: Optional[Callable[[str, str], None]] = None,
    ) -> None:
        self.config_dir = config_dir
        self.config_path = config_dir / "hub.json"
        self.config = dict(config)
        self.token = token
        self.on_remote_clipboard = on_remote_clipboard

        self.store_dir = Path(os.path.expanduser(str(self.config["storeDir"]))).resolve()
        self.files_dir = self.store_dir / "files"
        self.meta_dir = self.store_dir / ".hub"
        self.tmp_dir = self.meta_dir / "tmp"
        self.state_path = self.meta_dir / "state.json"

        self.store_dir.mkdir(parents=True, exist_ok=True)
        self.files_dir.mkdir(parents=True, exist_ok=True)
        self.meta_dir.mkdir(parents=True, exist_ok=True)
        self.tmp_dir.mkdir(parents=True, exist_ok=True)
        for d in (self.meta_dir, self.tmp_dir):
            try:
                os.chmod(d, 0o700)
            except OSError:
                pass

        self._cond = threading.Condition()
        self._rev: int = 0
        self._items: Dict[str, Dict[str, Any]] = {}
        self._clipboard: List[Dict[str, Any]] = []

        self.tailscale_ip: Optional[str] = None
        self.tailscale_dns: Optional[str] = None
        self.clipboard_bridge_active: bool = False

        self._load_state()

    def _load_state(self) -> None:
        if not self.state_path.exists():
            return
        try:
            raw = json.loads(self.state_path.read_text(encoding="utf-8"))
            if not isinstance(raw, dict):
                return
            self._rev = int(raw.get("rev") or 0)
            for item in raw.get("items", []):
                if not isinstance(item, dict):
                    continue
                item_id = str(item.get("id") or "")
                if not ITEM_ID_RE.match(item_id):
                    continue
                # Any upload interrupted by a restart cannot finish; drop it.
                if item.get("status") != "ready":
                    continue
                if not (self.files_dir / item_id).is_file():
                    continue
                self._items[item_id] = {
                    "id": item_id,
                    "name": str(item.get("name") or "file"),
                    "size": int(item.get("size") or 0),
                    "mime": str(item.get("mime") or "application/octet-stream"),
                    "source": "phone" if item.get("source") == "phone" else "pc",
                    "createdAt": int(item.get("createdAt") or 0),
                    "status": "ready",
                }
            for clip in raw.get("clipboard", []):
                if not isinstance(clip, dict):
                    continue
                text = clip.get("text")
                if not isinstance(text, str) or not text:
                    continue
                clip_id = str(clip.get("id") or uuid.uuid4().hex[:16])
                sha = str(clip.get("sha256") or hashlib.sha256(text.encode("utf-8")).hexdigest())
                self._clipboard.append(
                    {
                        "id": clip_id,
                        "text": text,
                        "origin": "phone" if clip.get("origin") == "phone" else "pc",
                        "sha256": sha,
                        "createdAt": int(clip.get("createdAt") or 0),
                        "pinned": bool(clip.get("pinned", False)),
                    }
                )
        except Exception as exc:
            LOG.warning("Failed to load state.json (%s); starting fresh", exc)

    def _persist_locked(self) -> None:
        payload = {
            "rev": self._rev,
            "items": list(self._items.values()),
            "clipboard": self._clipboard,
        }
        atomic_write_json(self.state_path, payload, mode=0o600)

    def _bump_rev_locked(self) -> int:
        self._rev += 1
        self._persist_locked()
        self._cond.notify_all()
        return self._rev

    def verify_token(self, auth_header: Optional[str]) -> bool:
        if not auth_header or not auth_header.startswith("Bearer "):
            return False
        supplied = auth_header[7:].strip()
        if not supplied:
            return False
        return hmac.compare_digest(supplied, self.token)

    def current_rev(self) -> int:
        with self._cond:
            return self._rev

    def wait_for_rev(self, since: int, timeout: float) -> Tuple[int, bool]:
        clamped = max(0.1, min(float(timeout), 60.0))
        deadline = time.monotonic() + clamped
        with self._cond:
            while self._rev <= since:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return (self._rev, False)
                self._cond.wait(timeout=remaining)
            return (self._rev, True)

    def list_items(self) -> Dict[str, Any]:
        with self._cond:
            max_shown = int(self.config.get("maxItemsShown", 50))
            items = sorted(
                self._items.values(),
                key=lambda x: (x["createdAt"], x["id"]),
                reverse=True,
            )[:max_shown]
            return {"rev": self._rev, "items": [dict(i) for i in items]}

    def get_item(self, item_id: str) -> Optional[Tuple[Dict[str, Any], Path]]:
        if not ITEM_ID_RE.match(item_id):
            return None
        with self._cond:
            item = self._items.get(item_id)
            if not item or item.get("status") != "ready":
                return None
            file_path = (self.files_dir / item_id).resolve()
            if file_path.parent != self.files_dir.resolve() or not file_path.is_file():
                return None
            return (dict(item), file_path)

    def check_disk_space(self, required_bytes: int) -> None:
        max_bytes = int(self.config.get("maxFileBytes", DEFAULT_CONFIG["maxFileBytes"]))
        if required_bytes > max_bytes:
            raise OverflowError(f"File exceeds maxFileBytes limit ({max_bytes} bytes)")
        min_free = int(self.config.get("minFreeBytes", DEFAULT_CONFIG["minFreeBytes"]))
        free = shutil.disk_usage(self.store_dir).free
        if free < required_bytes + min_free:
            raise OSError(errno.ENOSPC, "Insufficient disk space in storeDir")

    def begin_upload(self, raw_name: str, source: str, expected_size: int) -> Tuple[str, Path, Dict[str, Any]]:
        safe_name = validate_client_filename(raw_name)
        if source not in ("pc", "phone"):
            raise ValueError("source must be 'pc' or 'phone'")
        if expected_size < 0:
            raise ValueError("Invalid Content-Length")
        self.check_disk_space(expected_size)

        item_id = uuid.uuid4().hex
        mime = mimetypes.guess_type(safe_name)[0] or "application/octet-stream"
        now_ms = int(time.time() * 1000)

        with self._cond:
            existing = {it["name"] for it in self._items.values()}
            final_name = deduplicate_filename(safe_name, existing)
            item = {
                "id": item_id,
                "name": final_name,
                "size": expected_size,
                "mime": mime,
                "source": source,
                "createdAt": now_ms,
                "status": "uploading",
            }
            self._items[item_id] = item
            self._bump_rev_locked()

        tmp_path = self.tmp_dir / f"{item_id}.part"
        return (item_id, tmp_path, dict(item))

    def finish_upload(self, item_id: str, tmp_path: Path, actual_size: int) -> Dict[str, Any]:
        dest_path = self.files_dir / item_id
        os.chmod(tmp_path, 0o600)
        os.replace(tmp_path, dest_path)
        with self._cond:
            item = self._items.get(item_id)
            if not item:
                try:
                    dest_path.unlink(missing_ok=True)
                except OSError:
                    pass
                raise FileNotFoundError("Item was deleted during upload")
            item["size"] = actual_size
            item["status"] = "ready"
            self._bump_rev_locked()
            return dict(item)

    def abort_upload(self, item_id: str, tmp_path: Optional[Path]) -> None:
        if tmp_path is not None:
            try:
                tmp_path.unlink(missing_ok=True)
            except OSError:
                pass
        with self._cond:
            if item_id in self._items:
                del self._items[item_id]
                self._bump_rev_locked()

    def add_local_files(self, paths: List[str]) -> Tuple[int, List[Dict[str, Any]]]:
        if not isinstance(paths, list) or not paths:
            raise ValueError("paths must be a non-empty list")
        added: List[Dict[str, Any]] = []
        for raw_p in paths:
            if not isinstance(raw_p, str) or not raw_p.strip():
                raise ValueError("Invalid path entry")
            p = Path(os.path.expanduser(raw_p)).resolve()
            if not p.exists() or not p.is_file():
                raise FileNotFoundError(f"Not a regular file: {raw_p}")
            st = p.stat()
            self.check_disk_space(st.st_size)
            # Sanitize basename (strip leading dots if any local dotfile was dropped)
            base = p.name.lstrip(".")
            if not base:
                base = "file"
            base = CONTROL_CHAR_RE.sub("_", base).replace("..", "_")
            safe_name = validate_client_filename(base)
            item_id = uuid.uuid4().hex
            tmp_path = self.tmp_dir / f"{item_id}.part"
            try:
                copied_size = copy_file_reflink(p, tmp_path, mode=0o600)
                dest_path = self.files_dir / item_id
                os.replace(tmp_path, dest_path)
            except Exception:
                try:
                    tmp_path.unlink(missing_ok=True)
                except OSError:
                    pass
                raise

            mime = mimetypes.guess_type(safe_name)[0] or "application/octet-stream"
            now_ms = int(time.time() * 1000)
            with self._cond:
                existing = {it["name"] for it in self._items.values()}
                final_name = deduplicate_filename(safe_name, existing)
                item = {
                    "id": item_id,
                    "name": final_name,
                    "size": copied_size,
                    "mime": mime,
                    "source": "pc",
                    "createdAt": now_ms,
                    "status": "ready",
                }
                self._items[item_id] = item
                self._bump_rev_locked()
                added.append(dict(item))
        return (self.current_rev(), added)

    def delete_item(self, item_id: str) -> Optional[int]:
        if not ITEM_ID_RE.match(item_id):
            return None
        with self._cond:
            if item_id not in self._items:
                return None
            del self._items[item_id]
            file_path = self.files_dir / item_id
            try:
                file_path.unlink(missing_ok=True)
            except OSError:
                pass
            return self._bump_rev_locked()

    # ---- Clipboard ----

    def _expire_and_prune_clipboard_locked(self, now_ms: Optional[int] = None) -> bool:
        now = now_ms if now_ms is not None else int(time.time() * 1000)
        expiry_ms = int(float(self.config.get("clipboardExpiryHours", 24)) * 3600 * 1000)
        max_items = int(self.config.get("clipboardMaxItems", 20))
        changed = False

        # Expire non-pinned items older than expiry_ms
        kept: List[Dict[str, Any]] = []
        for entry in self._clipboard:
            if not entry.get("pinned") and expiry_ms > 0 and (now - entry["createdAt"]) > expiry_ms:
                changed = True
                continue
            kept.append(entry)
        self._clipboard = kept

        # Prune oldest unpinned items when over max_items (list is newest-first)
        if len(self._clipboard) > max_items:
            idx = len(self._clipboard) - 1
            while len(self._clipboard) > max_items and idx >= 0:
                if not self._clipboard[idx].get("pinned"):
                    self._clipboard.pop(idx)
                    changed = True
                idx -= 1
        return changed

    def list_clipboard(self, now_ms: Optional[int] = None) -> Dict[str, Any]:
        with self._cond:
            if self._expire_and_prune_clipboard_locked(now_ms=now_ms):
                self._bump_rev_locked()
            return {
                "rev": self._rev,
                "autoSync": bool(self.config.get("clipboardAutoSync", True)),
                "items": [dict(c) for c in self._clipboard],
            }

    def add_clipboard(
        self,
        text: str,
        origin: str,
        now_ms: Optional[int] = None,
    ) -> Tuple[int, Dict[str, Any], bool]:
        if not isinstance(text, str) or not text:
            raise ValueError("Clipboard text must be a non-empty string")
        if origin not in ("pc", "phone"):
            raise ValueError("origin must be 'pc' or 'phone'")
        encoded = text.encode("utf-8")
        max_bytes = int(self.config.get("clipboardMaxBytes", 8192))
        if len(encoded) > max_bytes:
            raise OverflowError(f"Clipboard text exceeds {max_bytes} byte limit")

        sha = hashlib.sha256(encoded).hexdigest()
        now = now_ms if now_ms is not None else int(time.time() * 1000)
        notify_remote = False

        with self._cond:
            self._expire_and_prune_clipboard_locked(now_ms=now)
            if self._clipboard and self._clipboard[0]["sha256"] == sha:
                return (self._rev, dict(self._clipboard[0]), True)

            entry = {
                "id": uuid.uuid4().hex[:16],
                "text": text,
                "origin": origin,
                "sha256": sha,
                "createdAt": now,
                "pinned": False,
            }
            self._clipboard.insert(0, entry)
            self._expire_and_prune_clipboard_locked(now_ms=now)
            rev = self._bump_rev_locked()
            notify_remote = (
                origin == "phone" and bool(self.config.get("clipboardAutoSync", True))
            )

        LOG.info("Clipboard added origin=%s len=%d sha=%s", origin, len(encoded), sha[:8])
        if notify_remote and self.on_remote_clipboard is not None:
            try:
                self.on_remote_clipboard(text, sha)
            except Exception as exc:
                LOG.warning("Failed to apply phone clipboard to Wayland (%s)", exc)
        return (rev, dict(entry), False)

    def delete_clipboard_item(self, clip_id: str) -> Optional[int]:
        with self._cond:
            for i, c in enumerate(self._clipboard):
                if c["id"] == clip_id:
                    self._clipboard.pop(i)
                    return self._bump_rev_locked()
            return None

    def clear_clipboard(self) -> int:
        with self._cond:
            self._clipboard.clear()
            return self._bump_rev_locked()

    def toggle_pin_clipboard(
        self, clip_id: str, pinned_override: Optional[bool] = None
    ) -> Optional[Tuple[int, Dict[str, Any]]]:
        with self._cond:
            for c in self._clipboard:
                if c["id"] == clip_id:
                    c["pinned"] = (
                        bool(pinned_override)
                        if pinned_override is not None
                        else not bool(c.get("pinned", False))
                    )
                    rev = self._bump_rev_locked()
                    return (rev, dict(c))
            return None

    def update_local_settings(self, payload: Dict[str, Any]) -> Dict[str, Any]:
        with self._cond:
            changed = False
            if "clipboardAutoSync" in payload:
                new_val = bool(payload["clipboardAutoSync"])
                if self.config.get("clipboardAutoSync") != new_val:
                    self.config["clipboardAutoSync"] = new_val
                    changed = True
            if changed:
                atomic_write_json(self.config_path, self.config, mode=0o600)
                self._bump_rev_locked()
            return {
                "rev": self._rev,
                "clipboardAutoSync": bool(self.config.get("clipboardAutoSync", True)),
            }

    def local_status(self) -> Dict[str, Any]:
        with self._cond:
            return {
                "rev": self._rev,
                "port": int(self.config.get("port", 8765)),
                "tailscaleOnline": self.tailscale_ip is not None,
                "tailscaleIp": self.tailscale_ip or "",
                "tailscaleDns": self.tailscale_dns or "",
                "clipboardAutoSync": bool(self.config.get("clipboardAutoSync", True)),
                "clipboardBridgeActive": self.clipboard_bridge_active,
                "storeDir": str(self.store_dir),
                "itemCount": len(self._items),
                "clipboardCount": len(self._clipboard),
            }

    # ---- Sweeper ----

    def sweep_now(self, now_sec: Optional[float] = None) -> Dict[str, int]:
        now = now_sec if now_sec is not None else time.time()
        now_ms = int(now * 1000)
        retention_days = float(self.config.get("retentionDays", 7))
        retention_ms = int(retention_days * 86400 * 1000)

        expired_items = 0
        orphan_files = 0
        stale_tmps = 0
        state_changed = False

        with self._cond:
            to_remove = [
                item_id
                for item_id, item in self._items.items()
                if item.get("status") == "ready"
                and retention_ms > 0
                and (now_ms - int(item.get("createdAt") or 0)) > retention_ms
            ]
            for item_id in to_remove:
                del self._items[item_id]
                try:
                    (self.files_dir / item_id).unlink(missing_ok=True)
                except OSError:
                    pass
                expired_items += 1
                state_changed = True

            known_ids = set(self._items.keys())
            if self._expire_and_prune_clipboard_locked(now_ms=now_ms):
                state_changed = True

            if state_changed:
                self._bump_rev_locked()

        # Remove orphaned files in files_dir not referenced in state
        if self.files_dir.is_dir():
            for p in self.files_dir.iterdir():
                if p.name not in known_ids:
                    try:
                        if p.is_file():
                            p.unlink()
                            orphan_files += 1
                    except OSError:
                        pass

        # Remove temp files older than 24 h
        if self.tmp_dir.is_dir():
            for p in self.tmp_dir.iterdir():
                try:
                    if p.is_file() and (now - p.stat().st_mtime) > TEMP_ORPHAN_MAX_AGE_SECONDS:
                        p.unlink()
                        stale_tmps += 1
                except OSError:
                    pass

        if expired_items or orphan_files or stale_tmps:
            LOG.info(
                "Sweeper removed expired_items=%d orphan_files=%d stale_tmps=%d",
                expired_items,
                orphan_files,
                stale_tmps,
            )
        return {
            "expiredItems": expired_items,
            "orphanFiles": orphan_files,
            "staleTmps": stale_tmps,
        }


class WaylandClipboardBridge:
    """Bridges Wayland clipboard (wl-paste / wl-copy) <-> HubStore with echo suppression."""

    def __init__(self, store: HubStore, poll_interval: float = CLIPBOARD_POLL_SECONDS) -> None:
        self.store = store
        self.poll_interval = poll_interval
        self._stop = threading.Event()
        self._thread: Optional[threading.Thread] = None
        self._lock = threading.Lock()
        self._suppress_hashes: Dict[str, float] = {}
        self._last_local_sha: Optional[str] = None
        self._warned_unavailable = False

    def _build_env(self) -> Optional[Dict[str, str]]:
        env = dict(os.environ)
        if env.get("WAYLAND_DISPLAY"):
            return env
        runtime_dir = env.get("XDG_RUNTIME_DIR") or f"/run/user/{os.getuid()}"
        rpath = Path(runtime_dir)
        if rpath.is_dir():
            for candidate in sorted(rpath.glob("wayland-*")):
                if not candidate.name.endswith(".lock") and candidate.is_socket():
                    env["XDG_RUNTIME_DIR"] = runtime_dir
                    env["WAYLAND_DISPLAY"] = candidate.name
                    return env
        return None

    def _is_suppressed(self, sha: str) -> bool:
        now = time.monotonic()
        with self._lock:
            expired = [k for k, ts in self._suppress_hashes.items() if ts <= now]
            for k in expired:
                del self._suppress_hashes[k]
            return sha in self._suppress_hashes

    def apply_remote_clip(self, text: str, sha: str) -> None:
        env = self._build_env()
        if env is None or shutil.which("wl-copy") is None:
            return
        with self._lock:
            self._suppress_hashes[sha] = time.monotonic() + ECHO_SUPPRESS_SECONDS
            self._last_local_sha = sha
        try:
            proc = subprocess.Popen(
                ["wl-copy", "--type", "text/plain;charset=utf-8"],
                stdin=subprocess.PIPE,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                env=env,
            )
            assert proc.stdin is not None
            proc.stdin.write(text.encode("utf-8"))
            proc.stdin.close()
            # wl-copy forks into the background to serve Wayland selections.
            try:
                proc.wait(timeout=1.5)
            except subprocess.TimeoutExpired:
                pass
            LOG.info("Applied remote clipboard to Wayland len=%d sha=%s", len(text.encode("utf-8")), sha[:8])
        except Exception as exc:
            LOG.warning("wl-copy failed: %s", exc)

    def _read_wayland_text(self, env: Dict[str, str]) -> Optional[str]:
        types_res = subprocess.run(
            ["wl-paste", "--list-types"],
            capture_output=True,
            text=True,
            timeout=1.5,
            env=env,
            check=False,
        )
        if types_res.returncode != 0:
            return None
        types = {line.strip() for line in types_res.stdout.splitlines() if line.strip()}
        chosen_type: Optional[str] = None
        for preferred in ("text/plain;charset=utf-8", "text/plain", "UTF8_STRING"):
            if preferred in types:
                chosen_type = preferred
                break
        if chosen_type is None:
            return None

        paste_res = subprocess.run(
            ["wl-paste", "--no-newline", "--type", chosen_type],
            capture_output=True,
            timeout=1.5,
            env=env,
            check=False,
        )
        if paste_res.returncode != 0 or not paste_res.stdout:
            return None
        max_bytes = int(self.store.config.get("clipboardMaxBytes", 8192))
        if len(paste_res.stdout) > max_bytes:
            return None
        try:
            return paste_res.stdout.decode("utf-8")
        except UnicodeDecodeError:
            return None

    def _run(self) -> None:
        while not self._stop.is_set():
            env = self._build_env()
            if env is None or shutil.which("wl-paste") is None or shutil.which("wl-copy") is None:
                self.store.clipboard_bridge_active = False
                if not self._warned_unavailable:
                    LOG.warning(
                        "Wayland clipboard bridge inactive (WAYLAND_DISPLAY or wl-clipboard unavailable); "
                        "file sync remains active."
                    )
                    self._warned_unavailable = True
                self._stop.wait(5.0)
                continue

            if not self.store.clipboard_bridge_active:
                LOG.info("Wayland clipboard bridge active on %s", env.get("WAYLAND_DISPLAY"))
                self.store.clipboard_bridge_active = True
                self._warned_unavailable = False

            if bool(self.store.config.get("clipboardAutoSync", True)):
                try:
                    text = self._read_wayland_text(env)
                    if text and text.strip():
                        sha = hashlib.sha256(text.encode("utf-8")).hexdigest()
                        with self._lock:
                            same_as_last = sha == self._last_local_sha
                        if not same_as_last:
                            with self._lock:
                                self._last_local_sha = sha
                            if not self._is_suppressed(sha):
                                try:
                                    self.store.add_clipboard(text, origin="pc")
                                except (ValueError, OverflowError):
                                    pass
                except Exception:
                    pass
            self._stop.wait(self.poll_interval)

    def start(self) -> None:
        self._thread = threading.Thread(target=self._run, name="wayland-clipboard", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=2.0)


class HubHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = True
    daemon_threads = True

    def __init__(self, server_address: Tuple[str, int], store: HubStore) -> None:
        self.store = store
        super().__init__(server_address, HubRequestHandler)


class HubRequestHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, format: str, *args: Any) -> None:
        # Never log tokens or clipboard bodies; keep concise access logs.
        LOG.debug("%s - %s", self.client_address[0], format % args)

    @property
    def store(self) -> HubStore:
        return self.server.store  # type: ignore[attr-defined]

    def _send_json(self, status: int, obj: Any) -> None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        if int(status) >= 400:
            self.close_connection = True
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        if self.close_connection:
            self.send_header("Connection", "close")
        self.end_headers()
        self.wfile.write(body)

    def _require_auth(self) -> bool:
        if not self.store.verify_token(self.headers.get("Authorization")):
            self._send_json(HTTPStatus.UNAUTHORIZED, {"error": "Unauthorized"})
            return False
        return True

    def _require_loopback(self) -> bool:
        peer = self.client_address[0]
        if not is_loopback_peer(peer):
            self._send_json(HTTPStatus.FORBIDDEN, {"error": "Loopback access only"})
            return False
        return True

    def _read_json_body(self, max_bytes: int = 256 * 1024) -> Optional[Dict[str, Any]]:
        raw_len = self.headers.get("Content-Length")
        if raw_len is None:
            self._send_json(HTTPStatus.LENGTH_REQUIRED, {"error": "Content-Length required"})
            return None
        try:
            length = int(raw_len)
        except ValueError:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "Invalid Content-Length"})
            return None
        if length < 0 or length > max_bytes:
            self._send_json(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, {"error": "Payload too large"})
            return None
        data = self.rfile.read(length) if length > 0 else b"{}"
        try:
            parsed = json.loads(data.decode("utf-8"))
        except Exception:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "Invalid JSON body"})
            return None
        if not isinstance(parsed, dict):
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "JSON object expected"})
            return None
        return parsed

    def do_GET(self) -> None:
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path
        query = urllib.parse.parse_qs(parsed.query)

        if path == "/api/health":
            self._send_json(HTTPStatus.OK, {"ok": True})
            return

        if not self._require_auth():
            return

        if path == "/api/items":
            self._send_json(HTTPStatus.OK, self.store.list_items())
            return

        if path == "/api/poll":
            try:
                since = int(query.get("since", ["0"])[0])
            except ValueError:
                since = 0
            try:
                timeout = float(query.get("timeout", ["25"])[0])
            except ValueError:
                timeout = 25.0
            rev, changed = self.store.wait_for_rev(since=since, timeout=timeout)
            self._send_json(HTTPStatus.OK, {"rev": rev, "changed": changed})
            return

        if path == "/api/clipboard":
            self._send_json(HTTPStatus.OK, self.store.list_clipboard())
            return

        if path == "/api/local/status":
            if not self._require_loopback():
                return
            self._send_json(HTTPStatus.OK, self.store.local_status())
            return

        if path.startswith("/api/files/"):
            item_id = path[len("/api/files/") :]
            self._handle_file_download(item_id)
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})

    def _handle_file_download(self, item_id: str) -> None:
        found = self.store.get_item(item_id)
        if not found:
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "File not found"})
            return
        item, file_path = found
        total_size = file_path.stat().st_size
        range_hdr = self.headers.get("Range")

        start = 0
        end = total_size - 1
        status = HTTPStatus.OK
        if range_hdr:
            if total_size == 0:
                self.send_response(HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                self.send_header("Content-Range", "bytes */0")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            parsed_range = parse_range_header(range_hdr, total_size)
            if parsed_range is None:
                self.send_response(HTTPStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                self.send_header("Content-Range", f"bytes */{total_size}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            start, end = parsed_range
            status = HTTPStatus.PARTIAL_CONTENT

        content_length = (end - start + 1) if total_size > 0 else 0
        self.send_response(status)
        self.send_header("Content-Type", item["mime"])
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Disposition", safe_content_disposition(item["name"]))
        self.send_header("Content-Length", str(content_length))
        if status == HTTPStatus.PARTIAL_CONTENT:
            self.send_header("Content-Range", f"bytes {start}-{end}/{total_size}")
        self.end_headers()

        if content_length == 0:
            return
        remaining = content_length
        with open(file_path, "rb") as f:
            f.seek(start)
            while remaining > 0:
                chunk = f.read(min(CHUNK_SIZE, remaining))
                if not chunk:
                    break
                try:
                    self.wfile.write(chunk)
                except (BrokenPipeError, ConnectionResetError):
                    break
                remaining -= len(chunk)

    def do_PUT(self) -> None:
        parsed = urllib.parse.urlsplit(self.path)
        if parsed.path != "/api/files":
            self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})
            return
        if not self._require_auth():
            return

        query = urllib.parse.parse_qs(parsed.query)
        raw_name = query.get("name", [""])[0]
        source = query.get("source", ["phone"])[0]

        raw_len = self.headers.get("Content-Length")
        if raw_len is None:
            self._send_json(HTTPStatus.LENGTH_REQUIRED, {"error": "Content-Length header is required"})
            return
        try:
            expected_size = int(raw_len)
        except ValueError:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": "Invalid Content-Length"})
            return

        try:
            item_id, tmp_path, _ = self.store.begin_upload(raw_name, source, expected_size)
        except ValueError as exc:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": str(exc)})
            return
        except OverflowError as exc:
            self._send_json(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, {"error": str(exc)})
            return
        except OSError as exc:
            if exc.errno == errno.ENOSPC:
                self._send_json(HTTPStatus.INSUFFICIENT_STORAGE, {"error": "Insufficient disk space"})
            else:
                self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"error": "Storage error"})
            return

        bytes_written = 0
        try:
            fd = os.open(tmp_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            try:
                remaining = expected_size
                while remaining > 0:
                    chunk = self.rfile.read(min(CHUNK_SIZE, remaining))
                    if not chunk:
                        raise IOError("Client disconnected mid-upload")
                    mv = memoryview(chunk)
                    w = 0
                    while w < len(chunk):
                        w += os.write(fd, mv[w:])
                    bytes_written += len(chunk)
                    remaining -= len(chunk)
                os.fsync(fd)
            finally:
                os.close(fd)
            if bytes_written != expected_size:
                raise IOError("Incomplete upload")
            item = self.store.finish_upload(item_id, tmp_path, bytes_written)
            LOG.info("Uploaded file id=%s source=%s size=%d", item_id[:8], source, bytes_written)
            self._send_json(HTTPStatus.CREATED, {"rev": self.store.current_rev(), "item": item})
        except Exception as exc:
            self.store.abort_upload(item_id, tmp_path)
            LOG.warning("Upload aborted id=%s (%s)", item_id[:8], exc)
            try:
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": "Upload failed"})
            except OSError:
                pass

    def do_POST(self) -> None:
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path

        if not self._require_auth():
            return

        if path == "/api/local/add":
            if not self._require_loopback():
                return
            body = self._read_json_body()
            if body is None:
                return
            try:
                rev, added = self.store.add_local_files(body.get("paths"))
                self._send_json(HTTPStatus.CREATED, {"rev": rev, "items": added})
            except ValueError as exc:
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": str(exc)})
            except FileNotFoundError as exc:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": str(exc)})
            except OverflowError as exc:
                self._send_json(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, {"error": str(exc)})
            except OSError as exc:
                if exc.errno == errno.ENOSPC:
                    self._send_json(HTTPStatus.INSUFFICIENT_STORAGE, {"error": "Insufficient disk space"})
                else:
                    self._send_json(HTTPStatus.INTERNAL_SERVER_ERROR, {"error": "Failed to add local file"})
            return

        if path == "/api/local/settings":
            if not self._require_loopback():
                return
            body = self._read_json_body()
            if body is None:
                return
            res = self.store.update_local_settings(body)
            self._send_json(HTTPStatus.OK, res)
            return

        if path == "/api/clipboard":
            max_body = int(self.store.config.get("clipboardMaxBytes", 8192)) + 16 * 1024
            body = self._read_json_body(max_bytes=max_body)
            if body is None:
                return
            try:
                rev, item, deduped = self.store.add_clipboard(
                    text=body.get("text"),
                    origin=str(body.get("origin") or "phone"),
                )
                status = HTTPStatus.OK if deduped else HTTPStatus.CREATED
                self._send_json(status, {"rev": rev, "item": item, "deduped": deduped})
            except ValueError as exc:
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": str(exc)})
            except OverflowError as exc:
                self._send_json(HTTPStatus.REQUEST_ENTITY_TOO_LARGE, {"error": str(exc)})
            return

        if path.startswith("/api/clipboard/") and path.endswith("/pin"):
            clip_id = path[len("/api/clipboard/") : -len("/pin")]
            pinned_override: Optional[bool] = None
            raw_len = self.headers.get("Content-Length")
            if raw_len and int(raw_len) > 0:
                body = self._read_json_body()
                if body is None:
                    return
                if "pinned" in body:
                    pinned_override = bool(body["pinned"])
            res = self.store.toggle_pin_clipboard(clip_id, pinned_override=pinned_override)
            if res is None:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "Clipboard item not found"})
            else:
                rev, item = res
                self._send_json(HTTPStatus.OK, {"rev": rev, "item": item})
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})

    def do_DELETE(self) -> None:
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path

        if not self._require_auth():
            return

        if path.startswith("/api/items/"):
            item_id = path[len("/api/items/") :]
            rev = self.store.delete_item(item_id)
            if rev is None:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "Item not found"})
            else:
                self._send_json(HTTPStatus.OK, {"ok": True, "rev": rev})
            return

        if path == "/api/clipboard":
            rev = self.store.clear_clipboard()
            self._send_json(HTTPStatus.OK, {"ok": True, "rev": rev})
            return

        if path.startswith("/api/clipboard/"):
            clip_id = path[len("/api/clipboard/") :]
            rev = self.store.delete_clipboard_item(clip_id)
            if rev is None:
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "Clipboard item not found"})
            else:
                self._send_json(HTTPStatus.OK, {"ok": True, "rev": rev})
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not found"})


class HubDaemon:
    """Manages loopback HTTP server, dynamic Tailscale HTTP server, sweeper, and clipboard bridge."""

    def __init__(
        self,
        config_dir: Path,
        enable_clipboard_bridge: bool = True,
        enable_tailscale_watcher: bool = True,
    ) -> None:
        self.config_dir = config_dir
        self.config = load_or_create_config(config_dir)
        self.token = load_or_create_token(config_dir)
        self.port = int(self.config.get("port", 8765))
        self.enable_clipboard_bridge = enable_clipboard_bridge
        self.enable_tailscale_watcher = enable_tailscale_watcher

        self.clipboard_bridge: Optional[WaylandClipboardBridge] = None
        self.store = HubStore(
            config_dir=config_dir,
            config=self.config,
            token=self.token,
            on_remote_clipboard=self._handle_remote_clipboard,
        )
        if self.enable_clipboard_bridge:
            self.clipboard_bridge = WaylandClipboardBridge(self.store)

        self._stop = threading.Event()
        self._loopback_server: Optional[HubHTTPServer] = None
        self._loopback_thread: Optional[threading.Thread] = None
        self._ts_server: Optional[HubHTTPServer] = None
        self._ts_thread: Optional[threading.Thread] = None
        self._ts_bound_ip: Optional[str] = None
        self._watcher_thread: Optional[threading.Thread] = None
        self._sweeper_thread: Optional[threading.Thread] = None

    def _handle_remote_clipboard(self, text: str, sha: str) -> None:
        if self.clipboard_bridge is not None:
            self.clipboard_bridge.apply_remote_clip(text, sha)

    def _start_ts_server(self, ip: str) -> None:
        self._stop_ts_server()
        try:
            srv = HubHTTPServer((ip, self.port), self.store)
        except OSError as exc:
            LOG.warning("Could not bind Tailscale IP %s:%d (%s); will retry", ip, self.port, exc)
            return
        t = threading.Thread(target=srv.serve_forever, name=f"hub-ts-{ip}", daemon=True)
        t.start()
        self._ts_server = srv
        self._ts_thread = t
        self._ts_bound_ip = ip
        LOG.info("Hub listening on Tailscale http://%s:%d", ip, self.port)

    def _stop_ts_server(self) -> None:
        if self._ts_server is not None:
            try:
                self._ts_server.shutdown()
                self._ts_server.server_close()
            except Exception:
                pass
        if self._ts_thread is not None:
            self._ts_thread.join(timeout=2.0)
        self._ts_server = None
        self._ts_thread = None
        if self._ts_bound_ip:
            LOG.info("Stopped Tailscale listener on %s", self._ts_bound_ip)
        self._ts_bound_ip = None

    def _tailscale_watch_loop(self) -> None:
        while not self._stop.is_set():
            ts_ip, ts_dns = query_tailscale_network()
            self.store.tailscale_ip = ts_ip
            self.store.tailscale_dns = ts_dns
            if ts_ip != self._ts_bound_ip:
                if ts_ip is None:
                    self._stop_ts_server()
                else:
                    self._start_ts_server(ts_ip)
            self._stop.wait(TAILSCALE_WATCH_SECONDS)

    def _sweeper_loop(self) -> None:
        while not self._stop.is_set():
            try:
                self.store.sweep_now()
            except Exception as exc:
                LOG.warning("Sweeper error: %s", exc)
            self._stop.wait(SWEEP_INTERVAL_SECONDS)

    def start(self) -> None:
        self._loopback_server = HubHTTPServer(("127.0.0.1", self.port), self.store)
        self._loopback_thread = threading.Thread(
            target=self._loopback_server.serve_forever, name="hub-loopback", daemon=True
        )
        self._loopback_thread.start()
        LOG.info(
            "Smart Desk Hub listening on loopback http://127.0.0.1:%d (store=%s)",
            self.port,
            self.store.store_dir,
        )

        if self.enable_tailscale_watcher:
            self._watcher_thread = threading.Thread(
                target=self._tailscale_watch_loop, name="tailscale-watcher", daemon=True
            )
            self._watcher_thread.start()

        self._sweeper_thread = threading.Thread(
            target=self._sweeper_loop, name="hub-sweeper", daemon=True
        )
        self._sweeper_thread.start()

        if self.clipboard_bridge is not None:
            self.clipboard_bridge.start()

    def stop(self) -> None:
        self._stop.set()
        if self.clipboard_bridge is not None:
            self.clipboard_bridge.stop()
        self._stop_ts_server()
        if self._loopback_server is not None:
            try:
                self._loopback_server.shutdown()
                self._loopback_server.server_close()
            except Exception:
                pass
        if self._loopback_thread is not None:
            self._loopback_thread.join(timeout=2.0)

    def serve_until_signal(self) -> None:
        self.start()
        try:
            while not self._stop.is_set():
                self._stop.wait(1.0)
        finally:
            self.stop()


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Smart Desk Companion Share Hub & Clipboard Server")
    parser.add_argument(
        "--config-dir",
        default=os.path.expanduser("~/.config/smartdesk"),
        help="Directory for hub.json and hub_token (default: ~/.config/smartdesk)",
    )
    parser.add_argument(
        "--no-clipboard-bridge",
        action="store_true",
        help="Disable the Wayland wl-paste/wl-copy bridge",
    )
    parser.add_argument("--debug", action="store_true", help="Enable debug logging")
    args = parser.parse_args(argv)

    logging.basicConfig(
        level=logging.DEBUG if args.debug else logging.INFO,
        format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
    )

    daemon = HubDaemon(
        config_dir=Path(args.config_dir),
        enable_clipboard_bridge=not args.no_clipboard_bridge,
        enable_tailscale_watcher=True,
    )

    def _on_sig(signum: int, _frame: Any) -> None:
        LOG.info("Received signal %d; shutting down hub", signum)
        daemon.stop()

    signal.signal(signal.SIGTERM, _on_sig)
    signal.signal(signal.SIGINT, _on_sig)

    daemon.serve_until_signal()
    return 0


if __name__ == "__main__":
    sys.exit(main())
