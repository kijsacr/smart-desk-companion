#!/usr/bin/env python3
"""Unit tests for smartdesk_hub.py (stdlib unittest only)."""

from __future__ import annotations

import hashlib
import http.client
import json
import os
import stat
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

import smartdesk_hub as hub


class SmartDeskHubTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.config_dir = self.root / "config"
        self.store_dir = self.root / "store"
        self.config_dir.mkdir(parents=True)
        cfg = dict(hub.DEFAULT_CONFIG)
        cfg["port"] = 0  # Ephemeral port for parallel-safe tests
        cfg["storeDir"] = str(self.store_dir)
        cfg["minFreeBytes"] = 0
        hub.atomic_write_json(self.config_dir / "hub.json", cfg, mode=0o600)

        self.token = hub.load_or_create_token(self.config_dir)
        self.applied_remote_clips: list[tuple[str, str]] = []
        self.store = hub.HubStore(
            config_dir=self.config_dir,
            config=cfg,
            token=self.token,
            on_remote_clipboard=lambda text, sha: self.applied_remote_clips.append((text, sha)),
        )
        self.server = hub.HubHTTPServer(("127.0.0.1", 0), self.store)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self) -> None:
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=2.0)
        self.tmp.cleanup()

    def _req(
        self,
        method: str,
        path: str,
        body: bytes | None = None,
        headers: dict[str, str] | None = None,
        auth: bool = True,
    ) -> tuple[int, dict[str, str], bytes]:
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        hdrs = dict(headers or {})
        if auth and "Authorization" not in hdrs:
            hdrs["Authorization"] = f"Bearer {self.token}"
        if body is not None and "Content-Length" not in hdrs:
            hdrs["Content-Length"] = str(len(body))
        conn.request(method, path, body=body, headers=hdrs)
        resp = conn.getresponse()
        data = resp.read()
        resp_headers = {k.lower(): v for k, v in resp.getheaders()}
        conn.close()
        return resp.status, resp_headers, data

    def test_health_public_and_auth_required_everywhere_else(self) -> None:
        status, _, data = self._req("GET", "/api/health", auth=False)
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(data), {"ok": True})

        for method, path in [
            ("GET", "/api/items"),
            ("GET", "/api/clipboard"),
            ("GET", "/api/poll?since=0&timeout=1"),
            ("GET", "/api/local/status"),
            ("POST", "/api/clipboard"),
            ("DELETE", "/api/clipboard"),
        ]:
            st, _, _ = self._req(method, path, body=b"{}" if method == "POST" else None, auth=False)
            self.assertEqual(st, 401, f"{method} {path} should require auth")
            st2, _, _ = self._req(
                method,
                path,
                body=b"{}" if method == "POST" else None,
                headers={"Authorization": "Bearer wrong-token"},
                auth=False,
            )
            self.assertEqual(st2, 401, f"{method} {path} should reject wrong token")

    def test_token_file_permissions_0600(self) -> None:
        token_path = self.config_dir / "hub_token"
        mode = stat.S_IMODE(token_path.stat().st_mode)
        self.assertEqual(mode, 0o600)

    def test_path_traversal_and_bad_filenames_rejected(self) -> None:
        bad_names = [
            "../evil.txt",
            "../../etc/passwd",
            "a/b.txt",
            "a\\b.txt",
            ".hidden",
            "..",
            ".",
            "bad\x00name.txt",
            "line\nbreak.txt",
            "",
        ]
        for bad in bad_names:
            q = hub.urllib.parse.quote(bad, safe="")
            status, _, _ = self._req("PUT", f"/api/files?name={q}&source=phone", body=b"abc")
            self.assertEqual(status, 400, f"Expected 400 for bad filename {bad!r}")

    def test_streamed_upload_dedupe_and_range_download(self) -> None:
        payload = bytes(range(256)) * 1024  # 256 KiB
        status, _, data = self._req("PUT", "/api/files?name=report.bin&source=phone", body=payload)
        self.assertEqual(status, 201)
        item1 = json.loads(data)["item"]
        self.assertEqual(item1["name"], "report.bin")
        self.assertEqual(item1["size"], len(payload))
        self.assertEqual(item1["status"], "ready")

        # File stored on disk under random id with 0600 permissions
        stored_file = self.store.files_dir / item1["id"]
        self.assertTrue(stored_file.is_file())
        self.assertEqual(stat.S_IMODE(stored_file.stat().st_mode), 0o600)

        # Duplicate filename gets (2)
        status2, _, data2 = self._req("PUT", "/api/files?name=report.bin&source=phone", body=b"hello")
        self.assertEqual(status2, 201)
        self.assertEqual(json.loads(data2)["item"]["name"], "report (2).bin")

        # Full download
        st_full, hdr_full, full_bytes = self._req("GET", f"/api/files/{item1['id']}")
        self.assertEqual(st_full, 200)
        self.assertEqual(full_bytes, payload)
        self.assertEqual(hdr_full.get("accept-ranges"), "bytes")
        self.assertIn("report.bin", hdr_full.get("content-disposition", ""))

        # Partial Range download
        st_part, hdr_part, part_bytes = self._req(
            "GET", f"/api/files/{item1['id']}", headers={"Range": "bytes=100-199"}
        )
        self.assertEqual(st_part, 206)
        self.assertEqual(part_bytes, payload[100:200])
        self.assertEqual(hdr_part.get("content-range"), f"bytes 100-199/{len(payload)}")

        # Suffix Range download
        st_suf, _, suf_bytes = self._req(
            "GET", f"/api/files/{item1['id']}", headers={"Range": "bytes=-16"}
        )
        self.assertEqual(st_suf, 206)
        self.assertEqual(suf_bytes, payload[-16:])

        # Invalid Range -> 416
        st_bad, _, _ = self._req(
            "GET", f"/api/files/{item1['id']}", headers={"Range": f"bytes={len(payload)+10}-"}
        )
        self.assertEqual(st_bad, 416)

    def test_upload_size_limit_rejected(self) -> None:
        self.store.config["maxFileBytes"] = 10
        st, _, _ = self._req("PUT", "/api/files?name=big.bin&source=phone", body=b"01234567890")
        self.assertEqual(st, 413)

    def test_local_add_and_loopback_enforcement(self) -> None:
        sample = self.root / "local_doc.txt"
        sample.write_bytes(b"hello from laptop")
        body = json.dumps({"paths": [str(sample)]}).encode("utf-8")
        st, _, data = self._req("POST", "/api/local/add", body=body)
        self.assertEqual(st, 201)
        items = json.loads(data)["items"]
        self.assertEqual(len(items), 1)
        self.assertEqual(items[0]["name"], "local_doc.txt")
        self.assertEqual(items[0]["source"], "pc")

        # Non-loopback peer check rejects tailnet/LAN IPs
        self.assertTrue(hub.is_loopback_peer("127.0.0.1"))
        self.assertTrue(hub.is_loopback_peer("::1"))
        self.assertFalse(hub.is_loopback_peer("100.64.0.5"))
        self.assertFalse(hub.is_loopback_peer("192.168.1.20"))

        with mock.patch.object(hub, "is_loopback_peer", return_value=False):
            st_forb, _, _ = self._req("POST", "/api/local/add", body=body)
            self.assertEqual(st_forb, 403)
            st_forb2, _, _ = self._req(
                "POST", "/api/local/settings", body=json.dumps({"clipboardAutoSync": False}).encode()
            )
            self.assertEqual(st_forb2, 403)

    def test_long_poll_wakes_immediately_on_change(self) -> None:
        start_rev = self.store.current_rev()
        result: dict[str, object] = {}

        def poller() -> None:
            t0 = time.monotonic()
            st, _, data = self._req("GET", f"/api/poll?since={start_rev}&timeout=10")
            result["elapsed"] = time.monotonic() - t0
            result["status"] = st
            result["body"] = json.loads(data)

        t = threading.Thread(target=poller)
        t.start()
        time.sleep(0.15)
        self._req(
            "POST",
            "/api/clipboard",
            body=json.dumps({"text": "wake up!", "origin": "pc"}).encode("utf-8"),
        )
        t.join(timeout=3.0)
        self.assertEqual(result["status"], 200)
        self.assertTrue(result["body"]["changed"])  # type: ignore[index]
        self.assertGreater(result["body"]["rev"], start_rev)  # type: ignore[index]
        self.assertLess(result["elapsed"], 2.0)  # type: ignore[operator]

    def test_retention_and_orphan_sweep(self) -> None:
        st, _, data = self._req("PUT", "/api/files?name=old.txt&source=pc", body=b"old")
        self.assertEqual(st, 201)
        old_id = json.loads(data)["item"]["id"]

        st2, _, data2 = self._req("PUT", "/api/files?name=fresh.txt&source=pc", body=b"fresh")
        self.assertEqual(st2, 201)
        fresh_id = json.loads(data2)["item"]["id"]

        # Age the first item by 8 days (> 7d retention)
        now = time.time()
        self.store._items[old_id]["createdAt"] = int((now - 8 * 86400) * 1000)

        # Plant an orphan file and a stale temp file (> 24 h)
        orphan = self.store.files_dir / "deadbeefdeadbeefdeadbeefdeadbeef"
        orphan.write_bytes(b"orphan")
        stale_tmp = self.store.tmp_dir / "stale.part"
        stale_tmp.write_bytes(b"partial")
        old_mtime = now - 26 * 3600
        os.utime(stale_tmp, (old_mtime, old_mtime))

        summary = self.store.sweep_now(now_sec=now)
        self.assertEqual(summary["expiredItems"], 1)
        self.assertEqual(summary["orphanFiles"], 1)
        self.assertEqual(summary["staleTmps"], 1)
        self.assertFalse((self.store.files_dir / old_id).exists())
        self.assertTrue((self.store.files_dir / fresh_id).exists())
        self.assertFalse(orphan.exists())
        self.assertFalse(stale_tmp.exists())

    def test_clipboard_limits_dedupe_pin_expiry_and_remote_callback(self) -> None:
        # Reject > 8 KB
        too_big = "x" * 8193
        st_big, _, _ = self._req(
            "POST",
            "/api/clipboard",
            body=json.dumps({"text": too_big, "origin": "phone"}).encode("utf-8"),
        )
        self.assertEqual(st_big, 413)

        # Phone clip triggers remote callback when autoSync=True
        st1, _, d1 = self._req(
            "POST",
            "/api/clipboard",
            body=json.dumps({"text": "clip-0", "origin": "phone"}).encode("utf-8"),
        )
        self.assertEqual(st1, 201)
        first_id = json.loads(d1)["item"]["id"]
        self.assertEqual(len(self.applied_remote_clips), 1)
        self.assertEqual(self.applied_remote_clips[0][0], "clip-0")

        # Consecutive duplicate is skipped
        st_dup, _, d_dup = self._req(
            "POST",
            "/api/clipboard",
            body=json.dumps({"text": "clip-0", "origin": "phone"}).encode("utf-8"),
        )
        self.assertEqual(st_dup, 200)
        self.assertTrue(json.loads(d_dup)["deduped"])

        # Pin first item so it survives pruning & expiry
        st_pin, _, d_pin = self._req("POST", f"/api/clipboard/{first_id}/pin", body=b"{}")
        self.assertEqual(st_pin, 200)
        self.assertTrue(json.loads(d_pin)["item"]["pinned"])

        # Add 25 more clips -> max 20 total, pinned item survives
        for i in range(1, 26):
            self._req(
                "POST",
                "/api/clipboard",
                body=json.dumps({"text": f"clip-{i}", "origin": "pc"}).encode("utf-8"),
            )
        st_list, _, d_list = self._req("GET", "/api/clipboard")
        self.assertEqual(st_list, 200)
        clips = json.loads(d_list)["items"]
        self.assertEqual(len(clips), 20)
        ids = {c["id"] for c in clips}
        self.assertIn(first_id, ids)

        # Advance 25 hours -> unpinned expire, pinned remains
        future_ms = int((time.time() + 25 * 3600) * 1000)
        after_expiry = self.store.list_clipboard(now_ms=future_ms)["items"]
        self.assertEqual(len(after_expiry), 1)
        self.assertEqual(after_expiry[0]["id"], first_id)

        # Turn off autoSync via loopback settings -> phone clip no longer triggers remote callback
        st_set, _, _ = self._req(
            "POST",
            "/api/local/settings",
            body=json.dumps({"clipboardAutoSync": False}).encode("utf-8"),
        )
        self.assertEqual(st_set, 200)
        before_cb = len(self.applied_remote_clips)
        self._req(
            "POST",
            "/api/clipboard",
            body=json.dumps({"text": "from-phone-while-paused", "origin": "phone"}).encode("utf-8"),
        )
        self.assertEqual(len(self.applied_remote_clips), before_cb)

        # Clear all
        st_clr, _, _ = self._req("DELETE", "/api/clipboard")
        self.assertEqual(st_clr, 200)
        self.assertEqual(self.store.list_clipboard()["items"], [])

    def test_tailscale_ipv4_validation(self) -> None:
        self.assertTrue(hub.is_tailscale_ipv4("100.64.0.1"))
        self.assertTrue(hub.is_tailscale_ipv4("100.127.255.254"))
        self.assertFalse(hub.is_tailscale_ipv4("0.0.0.0"))
        self.assertFalse(hub.is_tailscale_ipv4("192.168.1.10"))
        self.assertFalse(hub.is_tailscale_ipv4("10.0.0.5"))
        self.assertFalse(hub.is_tailscale_ipv4("not-an-ip"))

    def test_echo_suppression_window(self) -> None:
        bridge = hub.WaylandClipboardBridge(self.store)
        sha = hashlib.sha256(b"hello").hexdigest()
        with bridge._lock:
            bridge._suppress_hashes[sha] = time.monotonic() + 2.0
        self.assertTrue(bridge._is_suppressed(sha))
        with bridge._lock:
            bridge._suppress_hashes[sha] = time.monotonic() - 0.1
        self.assertFalse(bridge._is_suppressed(sha))


if __name__ == "__main__":
    unittest.main()
