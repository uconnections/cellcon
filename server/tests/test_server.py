"""End-to-end integration tests for CellCon sync & chunked cloud backup server."""

from __future__ import annotations

import asyncio
import base64
import datetime
import hashlib
import json
import os
import secrets
import struct
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), "..")))

from cellcon_server.app import CellConApp
from cellcon_server.backup import (
    BackupError,
    sign_s3_v4_headers,
    unwrap_backup_payload,
    wrap_backup_payload,
)
from cellcon_server.config import ServerConfig


def make_envelope(payload_bytes: bytes = b"opaque-e2ee-ciphertext", key_version: int = 1) -> dict:
    return {
        "ciphertext": base64.b64encode(payload_bytes).decode("ascii"),
        "nonce": base64.b64encode(secrets.token_bytes(12)).decode("ascii"),
        "tag": base64.b64encode(secrets.token_bytes(16)).decode("ascii"),
        "keyVersion": key_version,
    }


def make_auth_bundle(password: str = "correct-horse-battery-staple"):
    auth_salt = secrets.token_bytes(16)
    kdf_salt = secrets.token_bytes(16)
    iterations = 10000
    auth_key = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), auth_salt, iterations, dklen=32)
    return {
        "authKey": base64.b64encode(auth_key).decode("ascii"),
        "authSalt": base64.b64encode(auth_salt).decode("ascii"),
        "kdfSalt": base64.b64encode(kdf_salt).decode("ascii"),
        "kdfParams": {
            "alg": "PBKDF2-HMAC-SHA256",
            "iterations": iterations,
            "hashLen": 32,
        },
        "wrappedAmk": make_envelope(secrets.token_bytes(32)),
    }


async def http_request(
    port: int,
    method: str,
    path: str,
    *,
    body: dict | None = None,
    token: str | None = None,
) -> tuple[int, dict]:
    reader, writer = await asyncio.open_connection("127.0.0.1", port)
    try:
        raw_body = json.dumps(body).encode("utf-8") if body is not None else b""
        headers = [
            f"{method} {path} HTTP/1.1",
            f"Host: 127.0.0.1:{port}",
            "Connection: close",
        ]
        if token:
            headers.append(f"Authorization: Bearer {token}")
        if body is not None:
            headers.append("Content-Type: application/json")
            headers.append(f"Content-Length: {len(raw_body)}")
        raw_req = ("\r\n".join(headers) + "\r\n\r\n").encode("iso-8859-1") + raw_body
        writer.write(raw_req)
        await writer.drain()

        head = await reader.readuntil(b"\r\n\r\n")
        lines = head[:-4].decode("iso-8859-1").split("\r\n")
        status = int(lines[0].split(" ")[1])
        cl = 0
        for line in lines[1:]:
            if line.lower().startswith("content-length:"):
                cl = int(line.split(":", 1)[1].strip())
        resp_body = await reader.readexactly(cl) if cl > 0 else b""
        data = json.loads(resp_body.decode("utf-8")) if resp_body else {}
        return status, data
    finally:
        writer.close()
        await writer.wait_closed()


class TestWsClient:
    """Minimal masked RFC 6455 client for integration tests."""

    def __init__(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        self.reader = reader
        self.writer = writer

    @classmethod
    async def connect(cls, port: int, token: str) -> "TestWsClient":
        reader, writer = await asyncio.open_connection("127.0.0.1", port)
        key = base64.b64encode(secrets.token_bytes(16)).decode("ascii")
        req = (
            "GET /api/v1/ws HTTP/1.1\r\n"
            f"Host: 127.0.0.1:{port}\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            "Sec-WebSocket-Version: 13\r\n"
            f"Authorization: Bearer {token}\r\n"
            "\r\n"
        )
        writer.write(req.encode("iso-8859-1"))
        await writer.drain()
        head = await reader.readuntil(b"\r\n\r\n")
        status_line = head.split(b"\r\n", 1)[0].decode("iso-8859-1")
        if "101" not in status_line:
            raise AssertionError(f"Expected 101 WebSocket upgrade, got: {status_line}")
        return cls(reader, writer)

    async def send_json(self, obj: dict) -> None:
        payload = json.dumps(obj).encode("utf-8")
        mask = secrets.token_bytes(4)
        header = bytearray([0x81])
        n = len(payload)
        if n < 126:
            header.append(0x80 | n)
        else:
            header.append(0x80 | 126)
            header.extend(struct.pack("!H", n))
        header.extend(mask)
        masked = bytes(b ^ mask[i & 3] for i, b in enumerate(payload))
        self.writer.write(bytes(header) + masked)
        await self.writer.drain()

    async def recv_json(self, timeout: float = 3.0) -> dict:
        b0, b1 = await asyncio.wait_for(self.reader.readexactly(2), timeout=timeout)
        opcode = b0 & 0x0F
        length = b1 & 0x7F
        if length == 126:
            length = struct.unpack("!H", await self.reader.readexactly(2))[0]
        elif length == 127:
            length = struct.unpack("!Q", await self.reader.readexactly(8))[0]
        payload = await self.reader.readexactly(length) if length else b""
        if opcode == 0x8:
            return {"_closed": True}
        return json.loads(payload.decode("utf-8"))

    async def close(self) -> None:
        self.writer.close()
        try:
            await self.writer.wait_closed()
        except Exception:
            pass


class TestCellConCryptoAndSigning(unittest.TestCase):
    def test_ccbk_outer_backup_encryption_roundtrip_and_tamper(self) -> None:
        key = secrets.token_bytes(32)
        plaintext = b'{"itemId":"sms_1"}\n' * 10
        blob = wrap_backup_payload(plaintext, key)
        self.assertTrue(blob.startswith(b"CCBK\x01\x01"))
        self.assertNotIn(b"sms_1", blob)
        self.assertEqual(unwrap_backup_payload(blob, key), plaintext)

        # Flip one byte -> MUST fail authentication check
        tampered = bytearray(blob)
        tampered[25] ^= 0xFF
        with self.assertRaises(BackupError):
            unwrap_backup_payload(bytes(tampered), key)

        # Wrong key -> MUST fail
        with self.assertRaises(BackupError):
            unwrap_backup_payload(blob, secrets.token_bytes(32))

    def test_s3_sigv4_headers(self) -> None:
        headers = sign_s3_v4_headers(
            method="PUT",
            url="https://s3.us-east-1.amazonaws.com/my-bucket/cellcon/chunk.bin",
            region="us-east-1",
            access_key="AKIAEXAMPLE",
            secret_key="secretkeyexample",
            payload=b"hello",
            content_type="application/octet-stream",
            amz_dt=datetime.datetime(2026, 12, 31, 12, 0, 0, tzinfo=datetime.timezone.utc),
        )
        self.assertTrue(headers["Authorization"].startswith("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/20261231/us-east-1/s3/aws4_request"))
        self.assertEqual(headers["x-amz-date"], "20261231T120000Z")
        self.assertEqual(headers["x-amz-content-sha256"], hashlib.sha256(b"hello").hexdigest())


class TestCellConServerIntegration(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.backup_dir = os.path.join(self._tmpdir.name, "backups")
        self.db_path = os.path.join(self._tmpdir.name, "cellcon.sqlite3")
        self.backup_key = base64.b64encode(secrets.token_bytes(32)).decode("ascii")
        self.config = ServerConfig(
            host="127.0.0.1",
            port=0,
            db_path=self.db_path,
            backup_backend="local",
            backup_local_dir=self.backup_dir,
            backup_chunk_max_records=5,
            backup_chunk_max_bytes=64 * 1024,
            backup_key_b64=self.backup_key,
            enable_backup_scheduler=False,
        )
        self.app = CellConApp(self.config)
        await self.app.start()
        self.port = self.app.bound_port

    async def asyncTearDown(self) -> None:
        await self.app.stop()
        self._tmpdir.cleanup()

    async def _register_alice_two_devices(self) -> tuple[dict, dict, dict]:
        bundle = make_auth_bundle("my-strong-passphrase")
        status, dev_a = await http_request(
            self.port,
            "POST",
            "/api/v1/auth/register",
            body={
                "username": "alice",
                **bundle,
                "device": {"name": "Pixel 9", "platform": "android"},
            },
        )
        self.assertEqual(status, 201, dev_a)

        # Prelogin fetches salts + kdf params
        st, pre = await http_request(
            self.port, "POST", "/api/v1/auth/prelogin", body={"username": "ALICE"}
        )
        self.assertEqual(st, 200)
        self.assertEqual(pre["authSalt"], bundle["authSalt"])

        # Login second device
        st, dev_b = await http_request(
            self.port,
            "POST",
            "/api/v1/auth/login",
            body={
                "username": "alice",
                "authKey": bundle["authKey"],
                "device": {"name": "Galaxy Tab", "platform": "android"},
            },
        )
        self.assertEqual(st, 200, dev_b)
        self.assertEqual(dev_b["wrappedAmk"], bundle["wrappedAmk"])
        return bundle, dev_a, dev_b

    async def test_health_auth_refresh_and_validation(self) -> None:
        st, health = await http_request(self.port, "GET", "/api/v1/health")
        self.assertEqual(st, 200)
        self.assertTrue(health["ok"])

        bundle, dev_a, _ = await self._register_alice_two_devices()

        # Duplicate username -> 409
        st, _ = await http_request(
            self.port,
            "POST",
            "/api/v1/auth/register",
            body={"username": "alice", **bundle, "device": {"name": "Dup", "platform": "android"}},
        )
        self.assertEqual(st, 409)

        # Wrong authKey -> 401
        wrong_key = base64.b64encode(secrets.token_bytes(32)).decode("ascii")
        st, _ = await http_request(
            self.port,
            "POST",
            "/api/v1/auth/login",
            body={
                "username": "alice",
                "authKey": wrong_key,
                "device": {"name": "Rogue", "platform": "android"},
            },
        )
        self.assertEqual(st, 401)

        # Refresh token rotation
        st, refreshed = await http_request(
            self.port,
            "POST",
            "/api/v1/auth/refresh",
            body={"refreshToken": dev_a["refreshToken"]},
        )
        self.assertEqual(st, 200)
        self.assertNotEqual(refreshed["accessToken"], dev_a["accessToken"])
        # Old refresh token no longer works
        st, _ = await http_request(
            self.port,
            "POST",
            "/api/v1/auth/refresh",
            body={"refreshToken": dev_a["refreshToken"]},
        )
        self.assertEqual(st, 401)

        # Malformed nonce length -> 400
        bad_env = make_envelope()
        bad_env["nonce"] = base64.b64encode(b"short").decode("ascii")
        st, _ = await http_request(
            self.port,
            "POST",
            "/api/v1/sync/push",
            token=refreshed["accessToken"],
            body={
                "items": [
                    {
                        "itemId": "sms_bad_nonce",
                        "kind": "sms",
                        "clientTimestamp": 1000,
                        "envelope": bad_env,
                    }
                ]
            },
        )
        self.assertEqual(st, 400)

        # Logout revokes session
        st, _ = await http_request(self.port, "POST", "/api/v1/auth/logout", token=refreshed["accessToken"])
        self.assertEqual(st, 200)
        st, _ = await http_request(self.port, "GET", "/api/v1/devices", token=refreshed["accessToken"])
        self.assertEqual(st, 401)

    async def test_multi_device_ws_sync_commands_and_revocation(self) -> None:
        _, dev_a, dev_b = await self._register_alice_two_devices()

        ws_a = await TestWsClient.connect(self.port, dev_a["accessToken"])
        ws_b = await TestWsClient.connect(self.port, dev_b["accessToken"])
        try:
            conn_a = await ws_a.recv_json()
            conn_b = await ws_b.recv_json()
            self.assertEqual(conn_a["type"], "connected")
            self.assertEqual(conn_b["type"], "connected")
            # A receives B's online presence
            pres = await ws_a.recv_json()
            self.assertEqual(pres["type"], "device.presence")
            self.assertEqual(pres["deviceId"], dev_b["deviceId"])
            self.assertTrue(pres["online"])

            # Ping/pong
            await ws_a.send_json({"type": "ping"})
            pong = await ws_a.recv_json()
            self.assertEqual(pong["type"], "pong")

            # Push encrypted SMS + Call + Annotation from A
            items = [
                {
                    "itemId": "sms_opaque_1001",
                    "kind": "sms",
                    "clientTimestamp": 2000,
                    "envelope": make_envelope(b"enc-sms-body-1"),
                },
                {
                    "itemId": "call_opaque_2001",
                    "kind": "call",
                    "clientTimestamp": 2100,
                    "envelope": make_envelope(b"enc-call-record-1"),
                },
                {
                    "itemId": "ann_opaque_3001",
                    "kind": "annotation",
                    "clientTimestamp": 2200,
                    "envelope": make_envelope(b"enc-note-followup"),
                },
            ]
            st, push_res = await http_request(
                self.port, "POST", "/api/v1/sync/push", token=dev_a["accessToken"], body={"items": items}
            )
            self.assertEqual(st, 200)
            self.assertEqual(len(push_res["accepted"]), 3)
            self.assertEqual(push_res["latestSeq"], 3)

            # B receives live WebSocket sync.items event
            evt = await ws_b.recv_json()
            self.assertEqual(evt["type"], "sync.items")
            self.assertEqual(len(evt["items"]), 3)
            self.assertEqual(evt["latestSeq"], 3)

            # Stale LWW write is skipped
            st, stale_res = await http_request(
                self.port,
                "POST",
                "/api/v1/sync/push",
                token=dev_b["accessToken"],
                body={
                    "items": [
                        {
                            "itemId": "sms_opaque_1001",
                            "kind": "sms",
                            "clientTimestamp": 1500,  # older than 2000
                            "envelope": make_envelope(b"stale-overwrite"),
                        }
                    ]
                },
            )
            self.assertEqual(st, 200)
            self.assertEqual(len(stale_res["accepted"]), 0)
            self.assertEqual(stale_res["skipped"][0]["reason"], "stale_write")

            # Pull with kind filter
            st, pull_sms = await http_request(
                self.port, "GET", "/api/v1/sync/pull?since=0&kind=sms", token=dev_b["accessToken"]
            )
            self.assertEqual(st, 200)
            self.assertEqual(len(pull_sms["items"]), 1)
            self.assertEqual(pull_sms["items"][0]["itemId"], "sms_opaque_1001")

            # Remote command: B asks A to send SMS
            st, cmd = await http_request(
                self.port,
                "POST",
                "/api/v1/commands",
                token=dev_b["accessToken"],
                body={
                    "targetDeviceId": dev_a["deviceId"],
                    "commandType": "send_sms",
                    "envelope": make_envelope(b"enc-send-sms-cmd"),
                },
            )
            self.assertEqual(st, 201)
            cmd_evt = await ws_a.recv_json()
            self.assertEqual(cmd_evt["type"], "command.created")
            self.assertEqual(cmd_evt["command"]["commandId"], cmd["commandId"])

            # Wrong device (B) cannot ack A's command
            st, _ = await http_request(
                self.port,
                "POST",
                f"/api/v1/commands/{cmd['commandId']}/ack",
                token=dev_b["accessToken"],
                body={"status": "completed"},
            )
            self.assertEqual(st, 403)

            # A completes command -> B receives command.updated over WS
            st, acked = await http_request(
                self.port,
                "POST",
                f"/api/v1/commands/{cmd['commandId']}/ack",
                token=dev_a["accessToken"],
                body={"status": "completed", "resultEnvelope": make_envelope(b"enc-sent-ok")},
            )
            self.assertEqual(st, 200)
            self.assertEqual(acked["status"], "completed")
            upd_evt = await ws_b.recv_json()
            self.assertEqual(upd_evt["type"], "command.updated")
            self.assertEqual(upd_evt["command"]["status"], "completed")

            # Revoke B from A -> B gets kicked & REST returns 401
            st, rev = await http_request(
                self.port,
                "DELETE",
                f"/api/v1/devices/{dev_b['deviceId']}",
                token=dev_a["accessToken"],
            )
            self.assertEqual(st, 200)
            self.assertTrue(rev["ok"])
            rev_msg = await ws_b.recv_json()
            self.assertEqual(rev_msg["type"], "device.revoked")
            st, _ = await http_request(self.port, "GET", "/api/v1/devices", token=dev_b["accessToken"])
            self.assertEqual(st, 401)
        finally:
            await ws_a.close()
            await ws_b.close()

    async def test_chunked_cloud_backup_verify_tamper_and_restore(self) -> None:
        _, dev_a, _ = await self._register_alice_two_devices()
        account_id = dev_a["accountId"]

        # Push 12 encrypted records (max 5 per chunk -> expect 3 chunks: 5, 5, 2)
        items = [
            {
                "itemId": f"sms_backup_{i:04d}",
                "kind": "sms",
                "clientTimestamp": 5000 + i,
                "envelope": make_envelope(f"secret-payload-{i}".encode("utf-8")),
            }
            for i in range(12)
        ]
        st, _ = await http_request(
            self.port, "POST", "/api/v1/sync/push", token=dev_a["accessToken"], body={"items": items}
        )
        self.assertEqual(st, 200)

        # Trigger backup
        st, bres = await http_request(
            self.port, "POST", "/api/v1/backup/trigger", token=dev_a["accessToken"]
        )
        self.assertEqual(st, 200, bres)
        chunks = bres["createdChunks"]
        self.assertEqual(len(chunks), 3)
        self.assertEqual([c["recordCount"] for c in chunks], [5, 5, 2])
        self.assertTrue(all(c["encrypted"] for c in chunks))

        # Status shows 0 pending
        st, bstat = await http_request(
            self.port, "GET", "/api/v1/backup/status", token=dev_a["accessToken"]
        )
        self.assertEqual(st, 200)
        self.assertEqual(bstat["pendingRecords"], 0)
        self.assertEqual(bstat["chunkCount"], 3)
        self.assertTrue(bstat["outerEncryptionEnabled"])

        # Re-running trigger skips when nothing new
        st, bres2 = await http_request(
            self.port, "POST", "/api/v1/backup/trigger", token=dev_a["accessToken"]
        )
        self.assertEqual(st, 200)
        self.assertTrue(bres2["skipped"])

        # Raw stored chunk MUST NOT contain plaintext metadata or payload
        first_chunk_path = os.path.join(self.backup_dir, chunks[0]["storageKey"])
        with open(first_chunk_path, "rb") as f:
            raw_blob = f.read()
        self.assertTrue(raw_blob.startswith(b"CCBK\x01\x01"))
        self.assertNotIn(b"sms_backup_0000", raw_blob)

        # Verify passes
        st, ver = await http_request(
            self.port, "POST", "/api/v1/backup/verify", token=dev_a["accessToken"]
        )
        self.assertEqual(st, 200)
        self.assertTrue(ver["ok"])
        self.assertEqual(ver["checked"], 3)

        # Simulate DB data loss for sync_items, then restore from chunks
        with self.app.db._lock:
            self.app.db._conn.execute("DELETE FROM sync_items WHERE account_id = ?", (account_id,))
        st, empty_pull = await http_request(
            self.port, "GET", "/api/v1/sync/pull?since=0", token=dev_a["accessToken"]
        )
        self.assertEqual(len(empty_pull["items"]), 0)

        st, rest = await http_request(
            self.port, "POST", "/api/v1/backup/restore", token=dev_a["accessToken"], body={}
        )
        self.assertEqual(st, 200)
        self.assertEqual(rest["chunksProcessed"], 3)
        self.assertEqual(rest["restoredRecords"], 12)

        st, restored_pull = await http_request(
            self.port, "GET", "/api/v1/sync/pull?since=0", token=dev_a["accessToken"]
        )
        self.assertEqual(len(restored_pull["items"]), 12)

        # Tamper with stored chunk -> verify MUST fail and restore MUST return 502
        with open(first_chunk_path, "wb") as f:
            f.write(raw_blob[:-1] + bytes([raw_blob[-1] ^ 0xFF]))
        st, ver_bad = await http_request(
            self.port, "POST", "/api/v1/backup/verify", token=dev_a["accessToken"]
        )
        self.assertEqual(st, 200)
        self.assertFalse(ver_bad["ok"])

        st, rest_bad = await http_request(
            self.port, "POST", "/api/v1/backup/restore", token=dev_a["accessToken"], body={}
        )
        self.assertEqual(st, 502)

        # Restore original chunk file so we can test bare-metal disaster recovery (wiped DB)
        with open(first_chunk_path, "wb") as f:
            f.write(raw_blob)

        fresh_db_path = os.path.join(self._tmpdir.name, "fresh.sqlite3")
        from cellcon_server.backup import ChunkBackupManager
        from cellcon_server.db import CellConDB

        fresh_db = CellConDB(fresh_db_path)
        try:
            fresh_mgr = ChunkBackupManager(
                fresh_db,
                ServerConfig(
                    db_path=fresh_db_path,
                    backup_backend="local",
                    backup_local_dir=self.backup_dir,
                    backup_key_b64=self.backup_key,
                    enable_backup_scheduler=False,
                ),
            )
            bare_res = fresh_mgr.restore_bare_metal_account(account_id)
            self.assertEqual(bare_res["username"], "alice")
            self.assertEqual(bare_res["chunksIndexed"], 3)
            self.assertEqual(bare_res["restoredRecords"], 12)
            items_restored, _, _ = fresh_db.pull_sync_items(account_id=account_id, since_seq=0, limit=50)
            self.assertEqual(len(items_restored), 12)
        finally:
            fresh_db.close()


if __name__ == "__main__":
    unittest.main()
