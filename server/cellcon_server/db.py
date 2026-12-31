"""SQLite storage layer for CellCon server (WAL mode, atomic sync_seq assignment)."""

from __future__ import annotations

import json
import os
import sqlite3
import threading
from typing import Any

from .security import hash_token, new_id, now_ms

SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS accounts (
    account_id TEXT PRIMARY KEY,
    username TEXT NOT NULL UNIQUE,
    auth_hash TEXT NOT NULL,
    auth_salt TEXT NOT NULL,
    kdf_salt TEXT NOT NULL,
    kdf_params_json TEXT NOT NULL,
    wrapped_amk_json TEXT NOT NULL,
    key_version INTEGER NOT NULL DEFAULT 1,
    next_sync_seq INTEGER NOT NULL DEFAULT 1,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS devices (
    device_id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL,
    name TEXT NOT NULL,
    platform TEXT NOT NULL,
    public_key TEXT,
    created_at INTEGER NOT NULL,
    last_seen_at INTEGER NOT NULL,
    revoked_at INTEGER,
    FOREIGN KEY (account_id) REFERENCES accounts(account_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_devices_account ON devices(account_id);

CREATE TABLE IF NOT EXISTS sessions (
    session_id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL,
    device_id TEXT NOT NULL,
    access_hash TEXT NOT NULL UNIQUE,
    refresh_hash TEXT NOT NULL UNIQUE,
    expires_at INTEGER NOT NULL,
    refresh_expires_at INTEGER NOT NULL,
    created_at INTEGER NOT NULL,
    revoked_at INTEGER,
    FOREIGN KEY (account_id) REFERENCES accounts(account_id) ON DELETE CASCADE,
    FOREIGN KEY (device_id) REFERENCES devices(device_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_sessions_device ON sessions(device_id);

CREATE TABLE IF NOT EXISTS sync_items (
    account_id TEXT NOT NULL,
    item_id TEXT NOT NULL,
    kind TEXT NOT NULL,
    sync_seq INTEGER NOT NULL,
    origin_device_id TEXT NOT NULL,
    client_timestamp INTEGER NOT NULL,
    server_timestamp INTEGER NOT NULL,
    deleted INTEGER NOT NULL DEFAULT 0,
    key_version INTEGER NOT NULL DEFAULT 1,
    envelope_json TEXT NOT NULL,
    PRIMARY KEY (account_id, item_id),
    FOREIGN KEY (account_id) REFERENCES accounts(account_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_sync_items_seq ON sync_items(account_id, sync_seq);
CREATE INDEX IF NOT EXISTS idx_sync_items_kind_seq ON sync_items(account_id, kind, sync_seq);

CREATE TABLE IF NOT EXISTS remote_commands (
    command_id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL,
    source_device_id TEXT NOT NULL,
    target_device_id TEXT NOT NULL,
    command_type TEXT NOT NULL,
    status TEXT NOT NULL,
    envelope_json TEXT NOT NULL,
    result_envelope_json TEXT,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    FOREIGN KEY (account_id) REFERENCES accounts(account_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_commands_account_target ON remote_commands(account_id, target_device_id, status);
CREATE INDEX IF NOT EXISTS idx_commands_account_updated ON remote_commands(account_id, updated_at);

CREATE TABLE IF NOT EXISTS backup_chunks (
    chunk_id TEXT PRIMARY KEY,
    account_id TEXT NOT NULL,
    start_seq INTEGER NOT NULL,
    end_seq INTEGER NOT NULL,
    record_count INTEGER NOT NULL,
    raw_bytes INTEGER NOT NULL,
    stored_bytes INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    encrypted INTEGER NOT NULL DEFAULT 0,
    backend TEXT NOT NULL,
    storage_key TEXT NOT NULL,
    manifest_key TEXT NOT NULL,
    status TEXT NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    created_at INTEGER NOT NULL,
    uploaded_at INTEGER,
    FOREIGN KEY (account_id) REFERENCES accounts(account_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS idx_backup_chunks_account_seq ON backup_chunks(account_id, end_seq);

CREATE TABLE IF NOT EXISTS audit_log (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    account_id TEXT,
    device_id TEXT,
    event TEXT NOT NULL,
    detail TEXT,
    created_at INTEGER NOT NULL
);
"""


class CellConDB:
    """Thread-safe SQLite database wrapper for CellCon."""

    def __init__(self, db_path: str) -> None:
        self.db_path = db_path
        if db_path != ":memory:":
            parent = os.path.dirname(os.path.abspath(db_path))
            os.makedirs(parent, exist_ok=True)
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(db_path, check_same_thread=False, isolation_level=None)
        self._conn.row_factory = sqlite3.Row
        with self._lock:
            self._conn.execute("PRAGMA journal_mode=WAL")
            self._conn.execute("PRAGMA synchronous=NORMAL")
            self._conn.execute("PRAGMA foreign_keys=ON")
            self._conn.execute("PRAGMA busy_timeout=5000")
            self._conn.executescript(SCHEMA_SQL)

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    def _begin_immediate(self) -> None:
        self._conn.execute("BEGIN IMMEDIATE")

    def log_audit(
        self,
        event: str,
        *,
        account_id: str | None = None,
        device_id: str | None = None,
        detail: str | None = None,
    ) -> None:
        with self._lock:
            self._conn.execute(
                "INSERT INTO audit_log (account_id, device_id, event, detail, created_at) VALUES (?, ?, ?, ?, ?)",
                (account_id, device_id, event, detail, now_ms()),
            )

    # ---- Accounts ----

    def get_account_by_username(self, username: str) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM accounts WHERE username = ?", (username,)
            ).fetchone()
            return dict(row) if row else None

    def get_account_by_id(self, account_id: str) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM accounts WHERE account_id = ?", (account_id,)
            ).fetchone()
            return dict(row) if row else None

    def list_accounts(self) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                "SELECT account_id, username, next_sync_seq, created_at FROM accounts ORDER BY created_at ASC"
            ).fetchall()
            return [dict(r) for r in rows]

    def create_account(
        self,
        *,
        username: str,
        auth_hash: str,
        auth_salt: str,
        kdf_salt: str,
        kdf_params: dict[str, Any],
        wrapped_amk: dict[str, Any],
    ) -> dict[str, Any]:
        account_id = new_id("acc")
        ts = now_ms()
        key_version = int(wrapped_amk.get("keyVersion", 1))
        with self._lock:
            self._begin_immediate()
            try:
                self._conn.execute(
                    """
                    INSERT INTO accounts (
                        account_id, username, auth_hash, auth_salt, kdf_salt,
                        kdf_params_json, wrapped_amk_json, key_version, next_sync_seq, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                    """,
                    (
                        account_id,
                        username,
                        auth_hash,
                        auth_salt,
                        kdf_salt,
                        json.dumps(kdf_params, separators=(",", ":")),
                        json.dumps(wrapped_amk, separators=(",", ":")),
                        key_version,
                        ts,
                    ),
                )
                self._conn.execute("COMMIT")
            except Exception:
                self._conn.execute("ROLLBACK")
                raise
        return self.get_account_by_id(account_id)  # type: ignore[return-value]

    def upsert_account_raw(self, meta: dict[str, Any]) -> None:
        """Restore an account record from cloud account_meta.json during bare-metal recovery."""
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO accounts (
                    account_id, username, auth_hash, auth_salt, kdf_salt,
                    kdf_params_json, wrapped_amk_json, key_version, next_sync_seq, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                ON CONFLICT(account_id) DO UPDATE SET
                    auth_hash = excluded.auth_hash,
                    auth_salt = excluded.auth_salt,
                    kdf_salt = excluded.kdf_salt,
                    kdf_params_json = excluded.kdf_params_json,
                    wrapped_amk_json = excluded.wrapped_amk_json,
                    key_version = excluded.key_version
                """,
                (
                    meta["accountId"],
                    meta["username"],
                    meta["authHash"],
                    meta["authSalt"],
                    meta["kdfSalt"],
                    json.dumps(meta["kdfParams"], separators=(",", ":")),
                    json.dumps(meta["wrappedAmk"], separators=(",", ":")),
                    int(meta.get("keyVersion", 1)),
                    int(meta.get("updatedAt", now_ms())),
                ),
            )

    # ---- Devices & Sessions ----

    def upsert_device(
        self,
        *,
        account_id: str,
        name: str,
        platform: str,
        public_key: str | None = None,
        device_id: str | None = None,
    ) -> dict[str, Any]:
        ts = now_ms()
        with self._lock:
            if device_id:
                existing = self._conn.execute(
                    "SELECT * FROM devices WHERE device_id = ? AND account_id = ?",
                    (device_id, account_id),
                ).fetchone()
                if existing:
                    self._conn.execute(
                        """
                        UPDATE devices
                        SET name = ?, platform = ?, public_key = COALESCE(?, public_key),
                            last_seen_at = ?, revoked_at = NULL
                        WHERE device_id = ? AND account_id = ?
                        """,
                        (name, platform, public_key, ts, device_id, account_id),
                    )
                    row = self._conn.execute(
                        "SELECT * FROM devices WHERE device_id = ?", (device_id,)
                    ).fetchone()
                    return dict(row)
            new_dev_id = device_id or new_id("dev")
            self._conn.execute(
                """
                INSERT INTO devices (device_id, account_id, name, platform, public_key, created_at, last_seen_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """,
                (new_dev_id, account_id, name, platform, public_key, ts, ts),
            )
            row = self._conn.execute(
                "SELECT * FROM devices WHERE device_id = ?", (new_dev_id,)
            ).fetchone()
            return dict(row)

    def create_session(
        self,
        *,
        account_id: str,
        device_id: str,
        access_token: str,
        refresh_token: str,
        access_ttl_sec: int,
        refresh_ttl_sec: int,
    ) -> dict[str, Any]:
        ts = now_ms()
        expires_at = ts + access_ttl_sec * 1000
        refresh_expires_at = ts + refresh_ttl_sec * 1000
        session_id = new_id("ses")
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO sessions (
                    session_id, account_id, device_id, access_hash, refresh_hash,
                    expires_at, refresh_expires_at, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    session_id,
                    account_id,
                    device_id,
                    hash_token(access_token),
                    hash_token(refresh_token),
                    expires_at,
                    refresh_expires_at,
                    ts,
                ),
            )
        return {
            "sessionId": session_id,
            "expiresAt": expires_at,
            "refreshExpiresAt": refresh_expires_at,
        }

    def authenticate_access_token(self, token: str) -> dict[str, Any] | None:
        token_hash = hash_token(token)
        ts = now_ms()
        with self._lock:
            row = self._conn.execute(
                """
                SELECT s.session_id, s.account_id, s.device_id, s.expires_at, s.revoked_at AS session_revoked,
                       d.revoked_at AS device_revoked, d.name AS device_name, a.username
                FROM sessions s
                JOIN devices d ON d.device_id = s.device_id
                JOIN accounts a ON a.account_id = s.account_id
                WHERE s.access_hash = ?
                """,
                (token_hash,),
            ).fetchone()
            if not row:
                return None
            if row["session_revoked"] is not None or row["device_revoked"] is not None:
                return None
            if row["expires_at"] < ts:
                return None
            self._conn.execute(
                "UPDATE devices SET last_seen_at = ? WHERE device_id = ?",
                (ts, row["device_id"]),
            )
            return dict(row)

    def rotate_refresh_token(
        self,
        *,
        old_refresh_token: str,
        new_access_token: str,
        new_refresh_token: str,
        access_ttl_sec: int,
        refresh_ttl_sec: int,
    ) -> dict[str, Any] | None:
        old_hash = hash_token(old_refresh_token)
        ts = now_ms()
        new_exp = ts + access_ttl_sec * 1000
        new_ref_exp = ts + refresh_ttl_sec * 1000
        with self._lock:
            self._begin_immediate()
            try:
                row = self._conn.execute(
                    """
                    SELECT s.session_id, s.account_id, s.device_id, s.refresh_expires_at,
                           s.revoked_at AS session_revoked, d.revoked_at AS device_revoked
                    FROM sessions s
                    JOIN devices d ON d.device_id = s.device_id
                    WHERE s.refresh_hash = ?
                    """,
                    (old_hash,),
                ).fetchone()
                if (
                    not row
                    or row["session_revoked"] is not None
                    or row["device_revoked"] is not None
                    or row["refresh_expires_at"] < ts
                ):
                    self._conn.execute("ROLLBACK")
                    return None
                self._conn.execute(
                    """
                    UPDATE sessions
                    SET access_hash = ?, refresh_hash = ?, expires_at = ?, refresh_expires_at = ?
                    WHERE session_id = ?
                    """,
                    (
                        hash_token(new_access_token),
                        hash_token(new_refresh_token),
                        new_exp,
                        new_ref_exp,
                        row["session_id"],
                    ),
                )
                self._conn.execute(
                    "UPDATE devices SET last_seen_at = ? WHERE device_id = ?",
                    (ts, row["device_id"]),
                )
                self._conn.execute("COMMIT")
                return {
                    "accountId": row["account_id"],
                    "deviceId": row["device_id"],
                    "expiresAt": new_exp,
                }
            except Exception:
                self._conn.execute("ROLLBACK")
                raise

    def revoke_session(self, session_id: str) -> None:
        ts = now_ms()
        with self._lock:
            self._conn.execute(
                "UPDATE sessions SET revoked_at = ? WHERE session_id = ? AND revoked_at IS NULL",
                (ts, session_id),
            )

    def list_devices(self, account_id: str) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                """
                SELECT device_id, name, platform, public_key, created_at, last_seen_at, revoked_at
                FROM devices
                WHERE account_id = ?
                ORDER BY created_at ASC
                """,
                (account_id,),
            ).fetchall()
            return [dict(r) for r in rows]

    def get_device(self, account_id: str, device_id: str) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM devices WHERE account_id = ? AND device_id = ?",
                (account_id, device_id),
            ).fetchone()
            return dict(row) if row else None

    def revoke_device(self, account_id: str, device_id: str) -> bool:
        ts = now_ms()
        with self._lock:
            self._begin_immediate()
            try:
                cur = self._conn.execute(
                    "UPDATE devices SET revoked_at = ? WHERE account_id = ? AND device_id = ?",
                    (ts, account_id, device_id),
                )
                self._conn.execute(
                    "UPDATE sessions SET revoked_at = ? WHERE account_id = ? AND device_id = ? AND revoked_at IS NULL",
                    (ts, account_id, device_id),
                )
                self._conn.execute("COMMIT")
                return cur.rowcount > 0
            except Exception:
                self._conn.execute("ROLLBACK")
                raise

    # ---- Encrypted Sync Items ----

    def get_latest_sync_seq(self, account_id: str) -> int:
        with self._lock:
            row = self._conn.execute(
                "SELECT next_sync_seq FROM accounts WHERE account_id = ?", (account_id,)
            ).fetchone()
            if not row:
                return 0
            return max(0, int(row["next_sync_seq"]) - 1)

    def push_sync_items(
        self,
        *,
        account_id: str,
        origin_device_id: str,
        items: list[dict[str, Any]],
    ) -> tuple[list[dict[str, Any]], list[dict[str, Any]], list[dict[str, Any]], int]:
        """Atomically apply LWW encrypted items.

        Returns (accepted_summary, skipped_summary, accepted_records_for_ws, latest_seq).
        """
        ts = now_ms()
        accepted: list[dict[str, Any]] = []
        skipped: list[dict[str, Any]] = []
        broadcast_records: list[dict[str, Any]] = []

        with self._lock:
            self._begin_immediate()
            try:
                seq_row = self._conn.execute(
                    "SELECT next_sync_seq FROM accounts WHERE account_id = ?", (account_id,)
                ).fetchone()
                if not seq_row:
                    raise RuntimeError("Account not found")
                next_seq = int(seq_row["next_sync_seq"])

                for item in items:
                    item_id = item["itemId"]
                    client_ts = item["clientTimestamp"]
                    existing = self._conn.execute(
                        """
                        SELECT client_timestamp, origin_device_id, server_timestamp
                        FROM sync_items WHERE account_id = ? AND item_id = ?
                        """,
                        (account_id, item_id),
                    ).fetchone()

                    if existing is not None:
                        inc_key = (client_ts, origin_device_id)
                        cur_key = (int(existing["client_timestamp"]), str(existing["origin_device_id"]))
                        if inc_key <= cur_key:
                            skipped.append(
                                {
                                    "itemId": item_id,
                                    "reason": "stale_write",
                                    "serverTimestamp": int(existing["server_timestamp"]),
                                }
                            )
                            continue

                    sync_seq = next_seq
                    next_seq += 1
                    env_json = json.dumps(item["envelope"], separators=(",", ":"))
                    deleted_int = 1 if item["deleted"] else 0

                    self._conn.execute(
                        """
                        INSERT INTO sync_items (
                            account_id, item_id, kind, sync_seq, origin_device_id,
                            client_timestamp, server_timestamp, deleted, key_version, envelope_json
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT(account_id, item_id) DO UPDATE SET
                            kind = excluded.kind,
                            sync_seq = excluded.sync_seq,
                            origin_device_id = excluded.origin_device_id,
                            client_timestamp = excluded.client_timestamp,
                            server_timestamp = excluded.server_timestamp,
                            deleted = excluded.deleted,
                            key_version = excluded.key_version,
                            envelope_json = excluded.envelope_json
                        """,
                        (
                            account_id,
                            item_id,
                            item["kind"],
                            sync_seq,
                            origin_device_id,
                            client_ts,
                            ts,
                            deleted_int,
                            item["keyVersion"],
                            env_json,
                        ),
                    )
                    accepted.append({"itemId": item_id, "syncSeq": sync_seq})
                    broadcast_records.append(
                        {
                            "itemId": item_id,
                            "kind": item["kind"],
                            "syncSeq": sync_seq,
                            "originDeviceId": origin_device_id,
                            "clientTimestamp": client_ts,
                            "serverTimestamp": ts,
                            "deleted": bool(item["deleted"]),
                            "keyVersion": item["keyVersion"],
                            "envelope": item["envelope"],
                        }
                    )

                self._conn.execute(
                    "UPDATE accounts SET next_sync_seq = ? WHERE account_id = ?",
                    (next_seq, account_id),
                )
                self._conn.execute("COMMIT")
            except Exception:
                self._conn.execute("ROLLBACK")
                raise

        return accepted, skipped, broadcast_records, next_seq - 1

    def pull_sync_items(
        self,
        *,
        account_id: str,
        since_seq: int = 0,
        limit: int = 200,
        kind: str | None = None,
    ) -> tuple[list[dict[str, Any]], int, bool]:
        limit = max(1, min(limit, 500))
        with self._lock:
            if kind:
                rows = self._conn.execute(
                    """
                    SELECT item_id, kind, sync_seq, origin_device_id, client_timestamp,
                           server_timestamp, deleted, key_version, envelope_json
                    FROM sync_items
                    WHERE account_id = ? AND sync_seq > ? AND kind = ?
                    ORDER BY sync_seq ASC
                    LIMIT ?
                    """,
                    (account_id, since_seq, kind, limit + 1),
                ).fetchall()
            else:
                rows = self._conn.execute(
                    """
                    SELECT item_id, kind, sync_seq, origin_device_id, client_timestamp,
                           server_timestamp, deleted, key_version, envelope_json
                    FROM sync_items
                    WHERE account_id = ? AND sync_seq > ?
                    ORDER BY sync_seq ASC
                    LIMIT ?
                    """,
                    (account_id, since_seq, limit + 1),
                ).fetchall()

        has_more = len(rows) > limit
        rows = rows[:limit]
        items = [self._row_to_sync_item(r) for r in rows]
        next_seq = items[-1]["syncSeq"] if items else since_seq
        return items, next_seq, has_more

    def restore_sync_item_if_missing(self, account_id: str, record: dict[str, Any]) -> bool:
        """Idempotently restore a sync record from a backup chunk."""
        item_id = record["itemId"]
        with self._lock:
            self._begin_immediate()
            try:
                existing = self._conn.execute(
                    "SELECT client_timestamp, origin_device_id FROM sync_items WHERE account_id = ? AND item_id = ?",
                    (account_id, item_id),
                ).fetchone()
                if existing is not None:
                    cur_key = (int(existing["client_timestamp"]), str(existing["origin_device_id"]))
                    inc_key = (int(record["clientTimestamp"]), str(record["originDeviceId"]))
                    if inc_key <= cur_key:
                        self._conn.execute("ROLLBACK")
                        return False

                sync_seq = int(record["syncSeq"])
                self._conn.execute(
                    """
                    INSERT INTO sync_items (
                        account_id, item_id, kind, sync_seq, origin_device_id,
                        client_timestamp, server_timestamp, deleted, key_version, envelope_json
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT(account_id, item_id) DO UPDATE SET
                        kind = excluded.kind,
                        sync_seq = excluded.sync_seq,
                        origin_device_id = excluded.origin_device_id,
                        client_timestamp = excluded.client_timestamp,
                        server_timestamp = excluded.server_timestamp,
                        deleted = excluded.deleted,
                        key_version = excluded.key_version,
                        envelope_json = excluded.envelope_json
                    """,
                    (
                        account_id,
                        item_id,
                        record["kind"],
                        sync_seq,
                        record["originDeviceId"],
                        int(record["clientTimestamp"]),
                        int(record["serverTimestamp"]),
                        1 if record.get("deleted") else 0,
                        int(record.get("keyVersion", 1)),
                        json.dumps(record["envelope"], separators=(",", ":")),
                    ),
                )
                self._conn.execute(
                    "UPDATE accounts SET next_sync_seq = MAX(next_sync_seq, ?) WHERE account_id = ?",
                    (sync_seq + 1, account_id),
                )
                self._conn.execute("COMMIT")
                return True
            except Exception:
                self._conn.execute("ROLLBACK")
                raise

    def count_pending_backup_items(self, account_id: str, last_backed_seq: int) -> int:
        with self._lock:
            row = self._conn.execute(
                "SELECT COUNT(*) AS cnt FROM sync_items WHERE account_id = ? AND sync_seq > ?",
                (account_id, last_backed_seq),
            ).fetchone()
            return int(row["cnt"]) if row else 0

    @staticmethod
    def _row_to_sync_item(row: sqlite3.Row) -> dict[str, Any]:
        return {
            "itemId": row["item_id"],
            "kind": row["kind"],
            "syncSeq": int(row["sync_seq"]),
            "originDeviceId": row["origin_device_id"],
            "clientTimestamp": int(row["client_timestamp"]),
            "serverTimestamp": int(row["server_timestamp"]),
            "deleted": bool(row["deleted"]),
            "keyVersion": int(row["key_version"]),
            "envelope": json.loads(row["envelope_json"]),
        }

    # ---- Remote Commands ----

    def create_command(
        self,
        *,
        command_id: str,
        account_id: str,
        source_device_id: str,
        target_device_id: str,
        command_type: str,
        envelope: dict[str, Any],
        expires_at: int,
    ) -> dict[str, Any]:
        ts = now_ms()
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO remote_commands (
                    command_id, account_id, source_device_id, target_device_id,
                    command_type, status, envelope_json, created_at, updated_at, expires_at
                ) VALUES (?, ?, ?, ?, ?, 'pending', ?, ?, ?, ?)
                """,
                (
                    command_id,
                    account_id,
                    source_device_id,
                    target_device_id,
                    command_type,
                    json.dumps(envelope, separators=(",", ":")),
                    ts,
                    ts,
                    expires_at,
                ),
            )
            row = self._conn.execute(
                "SELECT * FROM remote_commands WHERE command_id = ?", (command_id,)
            ).fetchone()
            return self._row_to_command(row)

    def get_command(self, account_id: str, command_id: str) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM remote_commands WHERE account_id = ? AND command_id = ?",
                (account_id, command_id),
            ).fetchone()
            return self._row_to_command(row) if row else None

    def list_commands(
        self,
        *,
        account_id: str,
        device_id: str,
        scope: str = "all",
        status: str | None = None,
        since_ms: int = 0,
    ) -> list[dict[str, Any]]:
        clauses = ["account_id = ?", "updated_at >= ?"]
        params: list[Any] = [account_id, since_ms]
        if scope == "inbox":
            clauses.append("target_device_id = ?")
            params.append(device_id)
        elif scope == "outbox":
            clauses.append("source_device_id = ?")
            params.append(device_id)
        if status:
            clauses.append("status = ?")
            params.append(status)
        sql = f"SELECT * FROM remote_commands WHERE {' AND '.join(clauses)} ORDER BY created_at DESC LIMIT 200"
        with self._lock:
            rows = self._conn.execute(sql, params).fetchall()
            return [self._row_to_command(r) for r in rows]

    def update_command_status(
        self,
        *,
        account_id: str,
        command_id: str,
        status: str,
        result_envelope: dict[str, Any] | None = None,
    ) -> dict[str, Any] | None:
        ts = now_ms()
        res_json = (
            json.dumps(result_envelope, separators=(",", ":"))
            if result_envelope is not None
            else None
        )
        with self._lock:
            self._conn.execute(
                """
                UPDATE remote_commands
                SET status = ?, result_envelope_json = COALESCE(?, result_envelope_json), updated_at = ?
                WHERE account_id = ? AND command_id = ?
                """,
                (status, res_json, ts, account_id, command_id),
            )
            row = self._conn.execute(
                "SELECT * FROM remote_commands WHERE account_id = ? AND command_id = ?",
                (account_id, command_id),
            ).fetchone()
            return self._row_to_command(row) if row else None

    @staticmethod
    def _row_to_command(row: sqlite3.Row) -> dict[str, Any]:
        return {
            "commandId": row["command_id"],
            "sourceDeviceId": row["source_device_id"],
            "targetDeviceId": row["target_device_id"],
            "commandType": row["command_type"],
            "status": row["status"],
            "envelope": json.loads(row["envelope_json"]),
            "resultEnvelope": json.loads(row["result_envelope_json"])
            if row["result_envelope_json"]
            else None,
            "createdAt": int(row["created_at"]),
            "updatedAt": int(row["updated_at"]),
            "expiresAt": int(row["expires_at"]),
        }

    # ---- Backup Chunks ----

    def get_last_backed_up_seq(self, account_id: str) -> int:
        with self._lock:
            row = self._conn.execute(
                "SELECT MAX(end_seq) AS max_seq FROM backup_chunks WHERE account_id = ? AND status = 'uploaded'",
                (account_id,),
            ).fetchone()
            return int(row["max_seq"]) if row and row["max_seq"] is not None else 0

    def upsert_backup_chunk(self, chunk: dict[str, Any]) -> None:
        with self._lock:
            self._conn.execute(
                """
                INSERT INTO backup_chunks (
                    chunk_id, account_id, start_seq, end_seq, record_count,
                    raw_bytes, stored_bytes, sha256, encrypted, backend,
                    storage_key, manifest_key, status, attempts, last_error,
                    created_at, uploaded_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(chunk_id) DO UPDATE SET
                    status = excluded.status,
                    attempts = excluded.attempts,
                    last_error = excluded.last_error,
                    uploaded_at = excluded.uploaded_at
                """,
                (
                    chunk["chunkId"],
                    chunk["accountId"],
                    int(chunk["startSeq"]),
                    int(chunk["endSeq"]),
                    int(chunk["recordCount"]),
                    int(chunk["rawBytes"]),
                    int(chunk["storedBytes"]),
                    chunk["sha256"],
                    1 if chunk["encrypted"] else 0,
                    chunk["backend"],
                    chunk["storageKey"],
                    chunk["manifestKey"],
                    chunk["status"],
                    int(chunk["attempts"]),
                    chunk.get("lastError"),
                    int(chunk["createdAt"]),
                    chunk.get("uploadedAt"),
                ),
            )

    def list_backup_chunks(self, account_id: str) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute(
                """
                SELECT * FROM backup_chunks
                WHERE account_id = ?
                ORDER BY start_seq ASC, created_at ASC
                """,
                (account_id,),
            ).fetchall()
            return [self._row_to_chunk(r) for r in rows]

    def get_backup_chunk(self, account_id: str, chunk_id: str) -> dict[str, Any] | None:
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM backup_chunks WHERE account_id = ? AND chunk_id = ?",
                (account_id, chunk_id),
            ).fetchone()
            return self._row_to_chunk(row) if row else None

    @staticmethod
    def _row_to_chunk(row: sqlite3.Row) -> dict[str, Any]:
        return {
            "chunkId": row["chunk_id"],
            "accountId": row["account_id"],
            "startSeq": int(row["start_seq"]),
            "endSeq": int(row["end_seq"]),
            "recordCount": int(row["record_count"]),
            "rawBytes": int(row["raw_bytes"]),
            "storedBytes": int(row["stored_bytes"]),
            "sha256": row["sha256"],
            "encrypted": bool(row["encrypted"]),
            "backend": row["backend"],
            "storageKey": row["storage_key"],
            "manifestKey": row["manifest_key"],
            "status": row["status"],
            "attempts": int(row["attempts"]),
            "lastError": row["last_error"],
            "createdAt": int(row["created_at"]),
            "uploadedAt": int(row["uploaded_at"]) if row["uploaded_at"] is not None else None,
        }
