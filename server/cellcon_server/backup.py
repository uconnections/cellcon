"""Secure chunked cloud backup manager.

Records stored in SQLite are already end-to-end encrypted (AES-256-GCM) by the client.
This module splits those E2EE records into bounded gzip-compressed chunks, optionally
wraps each chunk in an authenticated server-side backup envelope (CCBK v1:
AES-256-CBC via OpenSSL + Encrypt-then-MAC HMAC-SHA256 using HKDF-derived keys),
computes SHA-256 checksums, uploads chunks & manifests with retries to a pluggable
cloud backend (local dir, S3-compatible object store with SigV4, or generic HTTP),
and supports integrity verification & idempotent restore.
"""

from __future__ import annotations

import base64
import datetime
import gzip
import hashlib
import hmac
import json
import os
import secrets
import shutil
import subprocess
import time
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from abc import ABC, abstractmethod
from typing import Any

from .config import ServerConfig
from .db import CellConDB
from .security import hkdf_sha256, new_id, now_ms

ENVELOPE_MAGIC = b"CCBK"
ENVELOPE_VERSION = b"\x01"
ENVELOPE_FLAGS_AES_CBC_HMAC = b"\x01"


class BackupError(Exception):
    pass


# ---- Optional outer authenticated backup encryption (CCBK v1) ----


def _parse_backup_key(key_b64: str) -> bytes | None:
    if not key_b64:
        return None
    raw = base64.b64decode(key_b64, validate=True)
    if len(raw) != 32:
        raise BackupError("CELLCON_BACKUP_KEY must decode to exactly 32 bytes")
    return raw


def _derive_backup_subkeys(master_key: bytes) -> tuple[bytes, bytes]:
    enc_key = hkdf_sha256(master_key, b"cellcon:backup:salt", b"cellcon:backup:enc:v1", 32)
    mac_key = hkdf_sha256(master_key, b"cellcon:backup:salt", b"cellcon:backup:mac:v1", 32)
    return enc_key, mac_key


def _openssl_aes_256_cbc(data: bytes, key: bytes, iv: bytes, *, decrypt: bool) -> bytes:
    if not shutil.which("openssl"):
        raise BackupError("openssl binary is required when CELLCON_BACKUP_KEY is configured")
    cmd = [
        "openssl",
        "enc",
        "-aes-256-cbc",
        "-K",
        key.hex(),
        "-iv",
        iv.hex(),
        "-nosalt",
    ]
    if decrypt:
        cmd.append("-d")
    proc = subprocess.run(cmd, input=data, capture_output=True, check=False)
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="replace").strip()
        raise BackupError(f"OpenSSL cipher failed: {err}")
    return proc.stdout


def wrap_backup_payload(data: bytes, master_key: bytes) -> bytes:
    enc_key, mac_key = _derive_backup_subkeys(master_key)
    iv = secrets.token_bytes(16)
    ciphertext = _openssl_aes_256_cbc(data, enc_key, iv, decrypt=False)
    header = ENVELOPE_MAGIC + ENVELOPE_VERSION + ENVELOPE_FLAGS_AES_CBC_HMAC + iv
    tag = hmac.new(mac_key, header + ciphertext, hashlib.sha256).digest()
    return header + ciphertext + tag


def unwrap_backup_payload(blob: bytes, master_key: bytes) -> bytes:
    min_len = len(ENVELOPE_MAGIC) + 1 + 1 + 16 + 32
    if len(blob) < min_len:
        raise BackupError("Encrypted backup chunk is truncated")
    if blob[:4] != ENVELOPE_MAGIC:
        raise BackupError("Invalid backup chunk magic header")
    if blob[4:5] != ENVELOPE_VERSION or blob[5:6] != ENVELOPE_FLAGS_AES_CBC_HMAC:
        raise BackupError("Unsupported backup chunk envelope version")
    enc_key, mac_key = _derive_backup_subkeys(master_key)
    tag = blob[-32:]
    body = blob[:-32]
    expected_tag = hmac.new(mac_key, body, hashlib.sha256).digest()
    if not hmac.compare_digest(tag, expected_tag):
        raise BackupError("Backup chunk authentication tag mismatch (tampered or wrong key)")
    iv = body[6:22]
    ciphertext = body[22:]
    return _openssl_aes_256_cbc(ciphertext, enc_key, iv, decrypt=True)


# ---- Pluggable cloud backup backends ----


class BackupStore(ABC):
    backend_name: str

    @abstractmethod
    def put_object(self, key: str, data: bytes, content_type: str = "application/octet-stream") -> None:
        ...

    @abstractmethod
    def get_object(self, key: str) -> bytes:
        ...

    @abstractmethod
    def exists(self, key: str) -> bool:
        ...

    @abstractmethod
    def list_keys(self, prefix: str) -> list[str]:
        ...


class LocalDirBackupStore(BackupStore):
    backend_name = "local"

    def __init__(self, root_dir: str) -> None:
        self.root = os.path.abspath(root_dir)
        os.makedirs(self.root, exist_ok=True)

    def _safe_path(self, key: str) -> str:
        rel = key.lstrip("/").replace("\\", "/")
        full = os.path.abspath(os.path.join(self.root, rel))
        if not (full == self.root or full.startswith(self.root + os.sep)):
            raise BackupError(f"Unsafe backup storage key: {key}")
        return full

    def put_object(self, key: str, data: bytes, content_type: str = "application/octet-stream") -> None:
        path = self._safe_path(key)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        tmp = f"{path}.tmp.{secrets.token_hex(4)}"
        with open(tmp, "wb") as f:
            f.write(data)
            f.flush()
            os.fsync(f.fileno())
        os.replace(tmp, path)

    def get_object(self, key: str) -> bytes:
        path = self._safe_path(key)
        if not os.path.isfile(path):
            raise BackupError(f"Backup object not found: {key}")
        with open(path, "rb") as f:
            return f.read()

    def exists(self, key: str) -> bool:
        return os.path.isfile(self._safe_path(key))

    def list_keys(self, prefix: str) -> list[str]:
        rel_prefix = prefix.lstrip("/").replace("\\", "/")
        base = self._safe_path(rel_prefix) if rel_prefix else self.root
        if not os.path.isdir(base):
            return []
        keys: list[str] = []
        for dirpath, _, filenames in os.walk(base):
            for name in filenames:
                if ".tmp." in name:
                    continue
                full = os.path.join(dirpath, name)
                rel = os.path.relpath(full, self.root).replace(os.sep, "/")
                keys.append(rel)
        keys.sort()
        return keys


def sign_s3_v4_headers(
    *,
    method: str,
    url: str,
    region: str,
    access_key: str,
    secret_key: str,
    payload: bytes = b"",
    content_type: str | None = None,
    amz_dt: datetime.datetime | None = None,
) -> dict[str, str]:
    """Build AWS Signature Version 4 headers for S3-compatible requests."""
    if amz_dt is None:
        amz_dt = datetime.datetime.now(datetime.timezone.utc)
    amz_date = amz_dt.strftime("%Y%m%dT%H%M%SZ")
    date_stamp = amz_dt.strftime("%Y%m%d")

    parsed = urllib.parse.urlsplit(url)
    host = parsed.netloc
    canonical_uri = urllib.parse.quote(parsed.path or "/", safe="/-_.~")
    qs_pairs = urllib.parse.parse_qsl(parsed.query, keep_blank_values=True)
    qs_pairs.sort()
    canonical_querystring = "&".join(
        f"{urllib.parse.quote(k, safe='-_.~')}={urllib.parse.quote(v, safe='-_.~')}"
        for k, v in qs_pairs
    )
    payload_hash = hashlib.sha256(payload).hexdigest()

    headers: dict[str, str] = {
        "host": host,
        "x-amz-content-sha256": payload_hash,
        "x-amz-date": amz_date,
    }
    if content_type:
        headers["content-type"] = content_type

    sorted_keys = sorted(headers.keys())
    canonical_headers = "".join(f"{k}:{headers[k]}\n" for k in sorted_keys)
    signed_headers = ";".join(sorted_keys)

    canonical_request = "\n".join(
        [
            method.upper(),
            canonical_uri,
            canonical_querystring,
            canonical_headers,
            signed_headers,
            payload_hash,
        ]
    )
    credential_scope = f"{date_stamp}/{region}/s3/aws4_request"
    string_to_sign = "\n".join(
        [
            "AWS4-HMAC-SHA256",
            amz_date,
            credential_scope,
            hashlib.sha256(canonical_request.encode("utf-8")).hexdigest(),
        ]
    )

    def _hmac(key: bytes, msg: str) -> bytes:
        return hmac.new(key, msg.encode("utf-8"), hashlib.sha256).digest()

    k_date = _hmac(("AWS4" + secret_key).encode("utf-8"), date_stamp)
    k_region = _hmac(k_date, region)
    k_service = _hmac(k_region, "s3")
    k_signing = _hmac(k_service, "aws4_request")
    signature = hmac.new(k_signing, string_to_sign.encode("utf-8"), hashlib.sha256).hexdigest()

    auth_header = (
        f"AWS4-HMAC-SHA256 Credential={access_key}/{credential_scope}, "
        f"SignedHeaders={signed_headers}, Signature={signature}"
    )

    out = {
        "Authorization": auth_header,
        "x-amz-content-sha256": payload_hash,
        "x-amz-date": amz_date,
    }
    if content_type:
        out["Content-Type"] = content_type
    return out


class S3BackupStore(BackupStore):
    """Pure-stdlib S3-compatible object storage backend (AWS S3, MinIO, R2, B2)."""

    backend_name = "s3"

    def __init__(self, config: ServerConfig) -> None:
        if not config.s3_bucket or not config.s3_access_key or not config.s3_secret_key:
            raise BackupError(
                "S3 backup backend requires CELLCON_S3_BUCKET, CELLCON_S3_ACCESS_KEY, CELLCON_S3_SECRET_KEY"
            )
        self.bucket = config.s3_bucket
        self.region = config.s3_region
        self.access_key = config.s3_access_key
        self.secret_key = config.s3_secret_key
        self.prefix = config.s3_prefix
        self.endpoint = (
            config.s3_endpoint.rstrip("/")
            if config.s3_endpoint
            else f"https://s3.{self.region}.amazonaws.com"
        )
        self.force_path_style = config.s3_force_path_style

    def _object_url(self, key: str) -> str:
        full_key = f"{self.prefix}/{key.lstrip('/')}" if self.prefix else key.lstrip("/")
        if self.force_path_style:
            return f"{self.endpoint}/{self.bucket}/{full_key}"
        parsed = urllib.parse.urlsplit(self.endpoint)
        return f"{parsed.scheme}://{self.bucket}.{parsed.netloc}/{full_key}"

    def put_object(self, key: str, data: bytes, content_type: str = "application/octet-stream") -> None:
        url = self._object_url(key)
        headers = sign_s3_v4_headers(
            method="PUT",
            url=url,
            region=self.region,
            access_key=self.access_key,
            secret_key=self.secret_key,
            payload=data,
            content_type=content_type,
        )
        req = urllib.request.Request(url, data=data, headers=headers, method="PUT")
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                if resp.status >= 300:
                    raise BackupError(f"S3 PUT failed with HTTP {resp.status}")
        except urllib.error.URLError as exc:
            raise BackupError(f"S3 PUT error: {exc}") from exc

    def get_object(self, key: str) -> bytes:
        url = self._object_url(key)
        headers = sign_s3_v4_headers(
            method="GET",
            url=url,
            region=self.region,
            access_key=self.access_key,
            secret_key=self.secret_key,
        )
        req = urllib.request.Request(url, headers=headers, method="GET")
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                return resp.read()
        except urllib.error.URLError as exc:
            raise BackupError(f"S3 GET error: {exc}") from exc

    def exists(self, key: str) -> bool:
        url = self._object_url(key)
        headers = sign_s3_v4_headers(
            method="HEAD",
            url=url,
            region=self.region,
            access_key=self.access_key,
            secret_key=self.secret_key,
        )
        req = urllib.request.Request(url, headers=headers, method="HEAD")
        try:
            with urllib.request.urlopen(req, timeout=15) as resp:
                return resp.status == 200
        except urllib.error.HTTPError as exc:
            if exc.code == 404:
                return False
            raise BackupError(f"S3 HEAD error: {exc}") from exc
        except urllib.error.URLError as exc:
            raise BackupError(f"S3 HEAD error: {exc}") from exc

    def list_keys(self, prefix: str) -> list[str]:
        full_prefix = f"{self.prefix}/{prefix.lstrip('/')}" if self.prefix else prefix.lstrip("/")
        keys: list[str] = []
        continuation: str | None = None
        while True:
            params: dict[str, str] = {"list-type": "2", "prefix": full_prefix}
            if continuation:
                params["continuation-token"] = continuation
            qs = urllib.parse.urlencode(params)
            if self.force_path_style:
                url = f"{self.endpoint}/{self.bucket}?{qs}"
            else:
                parsed = urllib.parse.urlsplit(self.endpoint)
                url = f"{parsed.scheme}://{self.bucket}.{parsed.netloc}?{qs}"
            headers = sign_s3_v4_headers(
                method="GET",
                url=url,
                region=self.region,
                access_key=self.access_key,
                secret_key=self.secret_key,
            )
            req = urllib.request.Request(url, headers=headers, method="GET")
            try:
                with urllib.request.urlopen(req, timeout=30) as resp:
                    xml_bytes = resp.read()
            except urllib.error.URLError as exc:
                raise BackupError(f"S3 LIST error: {exc}") from exc

            root = ET.fromstring(xml_bytes)
            ns = ""
            if root.tag.startswith("{"):
                ns = root.tag.split("}", 1)[0] + "}"
            for elem in root.findall(f".//{ns}Contents/{ns}Key"):
                if elem.text:
                    k = elem.text
                    if self.prefix and k.startswith(self.prefix + "/"):
                        k = k[len(self.prefix) + 1 :]
                    keys.append(k)
            trunc = root.find(f"{ns}IsTruncated")
            if trunc is not None and (trunc.text or "").lower() == "true":
                tok = root.find(f"{ns}NextContinuationToken")
                continuation = tok.text if tok is not None else None
                if not continuation:
                    break
            else:
                break
        keys.sort()
        return keys


class HttpBackupStore(BackupStore):
    """Generic HTTP PUT/GET/HEAD backup store."""

    backend_name = "http"

    def __init__(self, base_url: str, token: str = "") -> None:
        if not base_url:
            raise BackupError("HTTP backup backend requires CELLCON_HTTP_BACKUP_URL")
        self.base_url = base_url.rstrip("/")
        self.token = token

    def _headers(self, content_type: str | None = None) -> dict[str, str]:
        h: dict[str, str] = {}
        if self.token:
            h["Authorization"] = f"Bearer {self.token}"
        if content_type:
            h["Content-Type"] = content_type
        return h

    def put_object(self, key: str, data: bytes, content_type: str = "application/octet-stream") -> None:
        url = f"{self.base_url}/{key.lstrip('/')}"
        req = urllib.request.Request(url, data=data, headers=self._headers(content_type), method="PUT")
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                if resp.status >= 300:
                    raise BackupError(f"HTTP backup PUT failed with {resp.status}")
        except urllib.error.URLError as exc:
            raise BackupError(f"HTTP backup PUT error: {exc}") from exc

    def get_object(self, key: str) -> bytes:
        url = f"{self.base_url}/{key.lstrip('/')}"
        req = urllib.request.Request(url, headers=self._headers(), method="GET")
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                return resp.read()
        except urllib.error.URLError as exc:
            raise BackupError(f"HTTP backup GET error: {exc}") from exc

    def exists(self, key: str) -> bool:
        url = f"{self.base_url}/{key.lstrip('/')}"
        req = urllib.request.Request(url, headers=self._headers(), method="HEAD")
        try:
            with urllib.request.urlopen(req, timeout=15) as resp:
                return resp.status == 200
        except urllib.error.HTTPError as exc:
            if exc.code == 404:
                return False
            raise BackupError(f"HTTP backup HEAD error: {exc}") from exc
        except urllib.error.URLError as exc:
            raise BackupError(f"HTTP backup HEAD error: {exc}") from exc

    def list_keys(self, prefix: str) -> list[str]:
        qs = urllib.parse.urlencode({"prefix": prefix})
        url = f"{self.base_url}/_list?{qs}"
        req = urllib.request.Request(url, headers=self._headers(), method="GET")
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                keys = data.get("keys")
                if isinstance(keys, list):
                    return sorted(str(k) for k in keys)
                return []
        except urllib.error.URLError as exc:
            raise BackupError(f"HTTP backup LIST error: {exc}") from exc


def create_backup_store(config: ServerConfig) -> BackupStore | None:
    backend = config.backup_backend
    if backend == "disabled":
        return None
    if backend == "local":
        return LocalDirBackupStore(config.backup_local_dir)
    if backend == "s3":
        return S3BackupStore(config)
    if backend == "http":
        return HttpBackupStore(config.http_backup_url, config.http_backup_token)
    raise BackupError(f"Unsupported CELLCON_BACKUP_BACKEND: {backend}")


class ChunkBackupManager:
    """Chunks, compresses, checksums, uploads, verifies, and restores E2EE sync items."""

    def __init__(self, db: CellConDB, config: ServerConfig, store: BackupStore | None = None) -> None:
        self.db = db
        self.config = config
        self.store = store if store is not None else create_backup_store(config)
        self._backup_key = _parse_backup_key(config.backup_key_b64)

    @property
    def enabled(self) -> bool:
        return self.store is not None

    def status_for_account(self, account_id: str) -> dict[str, Any]:
        last_seq = self.db.get_last_backed_up_seq(account_id)
        pending = self.db.count_pending_backup_items(account_id, last_seq)
        chunks = self.db.list_backup_chunks(account_id)
        uploaded = [c for c in chunks if c["status"] == "uploaded"]
        total_stored = sum(c["storedBytes"] for c in uploaded)
        last_ts = max((c["uploadedAt"] or 0 for c in uploaded), default=0)
        return {
            "enabled": self.enabled,
            "backend": self.store.backend_name if self.store else "disabled",
            "outerEncryptionEnabled": self._backup_key is not None,
            "lastBackedUpSeq": last_seq,
            "pendingRecords": pending,
            "chunkCount": len(uploaded),
            "failedChunks": sum(1 for c in chunks if c["status"] == "failed"),
            "totalStoredBytes": total_stored,
            "lastBackupAt": last_ts or None,
            "chunkMaxRecords": self.config.backup_chunk_max_records,
            "chunkMaxBytes": self.config.backup_chunk_max_bytes,
        }

    def backup_account(self, account_id: str) -> dict[str, Any]:
        if not self.store:
            return {"createdChunks": [], "skipped": True, "reason": "backup_disabled"}

        max_records = max(1, self.config.backup_chunk_max_records)
        max_bytes = max(256, self.config.backup_chunk_max_bytes)
        last_seq = self.db.get_last_backed_up_seq(account_id)

        created: list[dict[str, Any]] = []
        cursor = last_seq

        while True:
            items, _, has_more = self.db.pull_sync_items(
                account_id=account_id,
                since_seq=cursor,
                limit=max_records,
            )
            if not items:
                break

            # Partition items respecting both max_records and max_bytes uncompressed JSONL
            batches: list[list[tuple[dict[str, Any], bytes]]] = []
            current: list[tuple[dict[str, Any], bytes]] = []
            current_bytes = 0
            for item in items:
                line = (json.dumps(item, separators=(",", ":"), sort_keys=True) + "\n").encode("utf-8")
                if current and (
                    len(current) >= max_records or current_bytes + len(line) > max_bytes
                ):
                    batches.append(current)
                    current = []
                    current_bytes = 0
                current.append((item, line))
                current_bytes += len(line)
            if current:
                batches.append(current)

            for batch in batches:
                chunk_meta = self._upload_chunk(account_id, batch)
                created.append(chunk_meta)
                cursor = chunk_meta["endSeq"]

            if not has_more:
                break

        # Save/update zero-knowledge account recovery metadata alongside chunks
        self._backup_account_meta(account_id)

        return {
            "createdChunks": created,
            "skipped": len(created) == 0,
        }

    def _backup_account_meta(self, account_id: str) -> None:
        if not self.store:
            return
        acct = self.db.get_account_by_id(account_id)
        if not acct:
            return
        meta = {
            "formatVersion": 1,
            "accountId": acct["account_id"],
            "username": acct["username"],
            "authHash": acct["auth_hash"],
            "authSalt": acct["auth_salt"],
            "kdfSalt": acct["kdf_salt"],
            "kdfParams": json.loads(acct["kdf_params_json"]),
            "wrappedAmk": json.loads(acct["wrapped_amk_json"]),
            "keyVersion": int(acct["key_version"]),
            "updatedAt": now_ms(),
        }
        key = f"accounts/{account_id}/account_meta.json"
        self.store.put_object(
            key,
            json.dumps(meta, indent=2, sort_keys=True).encode("utf-8"),
            "application/json",
        )

    def rebuild_index_from_store(self, account_id: str) -> dict[str, Any]:
        """Scan backup manifests directly from cloud storage and rebuild SQLite backup_chunks."""
        if not self.store:
            raise BackupError("Backup backend is disabled")
        manifest_prefix = f"accounts/{account_id}/manifests"
        keys = self.store.list_keys(manifest_prefix)
        indexed = 0
        for key in keys:
            if not key.endswith(".json"):
                continue
            raw = self.store.get_object(key)
            manifest = json.loads(raw.decode("utf-8"))
            if manifest.get("accountId") != account_id:
                continue
            chunk_row = {
                "chunkId": manifest["chunkId"],
                "accountId": account_id,
                "startSeq": int(manifest["startSeq"]),
                "endSeq": int(manifest["endSeq"]),
                "recordCount": int(manifest["recordCount"]),
                "rawBytes": int(manifest["rawBytes"]),
                "storedBytes": int(manifest["storedBytes"]),
                "sha256": manifest["sha256"],
                "encrypted": manifest.get("outerEncryption", "none") != "none",
                "backend": self.store.backend_name,
                "storageKey": manifest["storageKey"],
                "manifestKey": key,
                "status": "uploaded",
                "attempts": 1,
                "lastError": None,
                "createdAt": int(manifest["createdAt"]),
                "uploadedAt": int(manifest["createdAt"]),
            }
            self.db.upsert_backup_chunk(chunk_row)
            indexed += 1
        return {"manifestsFound": len(keys), "chunksIndexed": indexed}

    def restore_bare_metal_account(self, account_id: str) -> dict[str, Any]:
        """Restore account record + manifests + all E2EE sync items into a fresh SQLite DB."""
        if not self.store:
            raise BackupError("Backup backend is disabled")
        meta_key = f"accounts/{account_id}/account_meta.json"
        if not self.store.exists(meta_key):
            raise BackupError(f"Account recovery metadata not found: {meta_key}")
        meta = json.loads(self.store.get_object(meta_key).decode("utf-8"))
        self.db.upsert_account_raw(meta)
        rebuilt = self.rebuild_index_from_store(account_id)
        restored = self.restore_account(account_id)
        return {"accountId": account_id, "username": meta["username"], **rebuilt, **restored}

    def _upload_chunk(
        self, account_id: str, batch: list[tuple[dict[str, Any], bytes]]
    ) -> dict[str, Any]:
        assert self.store is not None
        records = [pair[0] for pair in batch]
        raw_jsonl = b"".join(pair[1] for pair in batch)
        start_seq = int(records[0]["syncSeq"])
        end_seq = int(records[-1]["syncSeq"])
        chunk_id = new_id("chk")

        compressed = gzip.compress(raw_jsonl, compresslevel=6, mtime=0)
        encrypted = self._backup_key is not None
        payload = (
            wrap_backup_payload(compressed, self._backup_key)
            if self._backup_key is not None
            else compressed
        )
        sha256_hex = hashlib.sha256(payload).hexdigest()
        ext = "ccbk" if encrypted else "jsonl.gz"
        storage_key = f"accounts/{account_id}/chunks/{start_seq:010d}-{end_seq:010d}-{chunk_id}.{ext}"
        manifest_key = f"accounts/{account_id}/manifests/{start_seq:010d}-{end_seq:010d}-{chunk_id}.json"

        created_at = now_ms()
        manifest = {
            "formatVersion": 1,
            "chunkId": chunk_id,
            "accountId": account_id,
            "startSeq": start_seq,
            "endSeq": end_seq,
            "recordCount": len(records),
            "rawBytes": len(raw_jsonl),
            "storedBytes": len(payload),
            "sha256": sha256_hex,
            "compression": "gzip",
            "outerEncryption": "CCBK-AES256CBC-HMACSHA256" if encrypted else "none",
            "innerEncryption": "client-e2ee-AES256GCM",
            "storageKey": storage_key,
            "createdAt": created_at,
        }
        manifest_bytes = json.dumps(manifest, indent=2, sort_keys=True).encode("utf-8")

        chunk_row: dict[str, Any] = {
            "chunkId": chunk_id,
            "accountId": account_id,
            "startSeq": start_seq,
            "endSeq": end_seq,
            "recordCount": len(records),
            "rawBytes": len(raw_jsonl),
            "storedBytes": len(payload),
            "sha256": sha256_hex,
            "encrypted": encrypted,
            "backend": self.store.backend_name,
            "storageKey": storage_key,
            "manifestKey": manifest_key,
            "status": "pending",
            "attempts": 0,
            "lastError": None,
            "createdAt": created_at,
            "uploadedAt": None,
        }

        last_err: str | None = None
        for attempt in range(1, max(1, self.config.backup_max_retries) + 1):
            chunk_row["attempts"] = attempt
            try:
                self.store.put_object(storage_key, payload, "application/octet-stream")
                self.store.put_object(manifest_key, manifest_bytes, "application/json")
                chunk_row["status"] = "uploaded"
                chunk_row["lastError"] = None
                chunk_row["uploadedAt"] = now_ms()
                self.db.upsert_backup_chunk(chunk_row)
                self.db.log_audit(
                    "backup_chunk_uploaded",
                    account_id=account_id,
                    detail=f"{chunk_id} seq={start_seq}-{end_seq} bytes={len(payload)}",
                )
                return chunk_row
            except Exception as exc:
                last_err = str(exc)
                chunk_row["status"] = "failed"
                chunk_row["lastError"] = last_err
                self.db.upsert_backup_chunk(chunk_row)
                if attempt < self.config.backup_max_retries:
                    time.sleep(min(0.2 * (2 ** (attempt - 1)), 2.0))

        raise BackupError(f"Failed to upload backup chunk {chunk_id}: {last_err}")

    def verify_account(self, account_id: str) -> dict[str, Any]:
        if not self.store:
            raise BackupError("Backup backend is disabled")
        chunks = self.db.list_backup_chunks(account_id)
        results: list[dict[str, Any]] = []
        ok_all = True
        for chunk in chunks:
            if chunk["status"] != "uploaded":
                continue
            try:
                blob = self.store.get_object(chunk["storageKey"])
                actual_hash = hashlib.sha256(blob).hexdigest()
                valid = actual_hash == chunk["sha256"] and len(blob) == chunk["storedBytes"]
                if not valid:
                    ok_all = False
                results.append(
                    {
                        "chunkId": chunk["chunkId"],
                        "ok": valid,
                        "expectedSha256": chunk["sha256"],
                        "actualSha256": actual_hash,
                        "storedBytes": len(blob),
                    }
                )
            except Exception as exc:
                ok_all = False
                results.append(
                    {
                        "chunkId": chunk["chunkId"],
                        "ok": False,
                        "error": str(exc),
                    }
                )
        return {"ok": ok_all, "checked": len(results), "chunks": results}

    def restore_account(
        self, account_id: str, chunk_ids: list[str] | None = None
    ) -> dict[str, Any]:
        if not self.store:
            raise BackupError("Backup backend is disabled")
        chunks = self.db.list_backup_chunks(account_id)
        if not chunks:
            self.rebuild_index_from_store(account_id)
            chunks = self.db.list_backup_chunks(account_id)
        selected = [
            c
            for c in chunks
            if c["status"] == "uploaded" and (not chunk_ids or c["chunkId"] in chunk_ids)
        ]
        restored_records = 0
        skipped_records = 0
        for chunk in selected:
            blob = self.store.get_object(chunk["storageKey"])
            actual_hash = hashlib.sha256(blob).hexdigest()
            if actual_hash != chunk["sha256"]:
                raise BackupError(
                    f"Checksum mismatch for chunk {chunk['chunkId']}: "
                    f"expected {chunk['sha256']}, got {actual_hash}"
                )
            if chunk["encrypted"]:
                if self._backup_key is None:
                    raise BackupError(
                        f"Chunk {chunk['chunkId']} requires CELLCON_BACKUP_KEY to restore"
                    )
                compressed = unwrap_backup_payload(blob, self._backup_key)
            else:
                compressed = blob
            raw_jsonl = gzip.decompress(compressed)
            for line in raw_jsonl.splitlines():
                if not line.strip():
                    continue
                record = json.loads(line.decode("utf-8"))
                if self.db.restore_sync_item_if_missing(account_id, record):
                    restored_records += 1
                else:
                    skipped_records += 1

        self.db.log_audit(
            "backup_restored",
            account_id=account_id,
            detail=f"chunks={len(selected)} restored={restored_records} skipped={skipped_records}",
        )
        return {
            "chunksProcessed": len(selected),
            "restoredRecords": restored_records,
            "skippedRecords": skipped_records,
            "latestSeq": self.db.get_latest_sync_seq(account_id),
        }

    def backup_all_accounts(self) -> list[dict[str, Any]]:
        if not self.store:
            return []
        reports = []
        for acct in self.db.list_accounts():
            acct_id = acct["account_id"]
            try:
                res = self.backup_account(acct_id)
                reports.append({"accountId": acct_id, **res})
            except Exception as exc:
                reports.append({"accountId": acct_id, "error": str(exc)})
        return reports
