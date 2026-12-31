"""Asyncio HTTP/1.1 + WebSocket application server for CellCon."""

from __future__ import annotations

import asyncio
import json
import logging
import re
import sqlite3
import ssl
from typing import Any

from . import __version__
from .backup import BackupError, BackupStore, ChunkBackupManager
from .config import ServerConfig
from .db import CellConDB
from .hub import WebSocketHub
from .protocol import (
    HttpProtocolError,
    HttpRequest,
    WebSocketConnection,
    build_json_response,
    build_ws_handshake_response,
    read_http_request,
)
from .security import (
    SlidingWindowRateLimiter,
    generate_token,
    hash_auth_key,
    new_id,
    now_ms,
    verify_auth_key,
)
from .validation import (
    ALLOWED_COMMAND_STATUSES,
    ALLOWED_COMMAND_TYPES,
    ITEM_ID_RE,
    MAX_PUSH_BATCH,
    ValidationError,
    decode_b64,
    require_dict,
    require_int,
    require_str,
    validate_device_info,
    validate_envelope,
    validate_kdf_params,
    validate_sync_item,
    validate_username,
)

logger = logging.getLogger("cellcon")

DEVICE_PATH_RE = re.compile(r"^/api/v1/devices/([A-Za-z0-9:._-]+)$")
COMMAND_ACK_PATH_RE = re.compile(r"^/api/v1/commands/([A-Za-z0-9:._-]+)/ack$")


class ApiError(Exception):
    def __init__(self, status: int, code: str, message: str) -> None:
        super().__init__(message)
        self.status = status
        self.code = code
        self.message = message


class CellConApp:
    def __init__(
        self,
        config: ServerConfig,
        *,
        db: CellConDB | None = None,
        backup_store: BackupStore | None = None,
    ) -> None:
        self.config = config
        self.db = db if db is not None else CellConDB(config.db_path)
        self.hub = WebSocketHub()
        self.backup = ChunkBackupManager(self.db, config, store=backup_store)
        self.auth_limiter = SlidingWindowRateLimiter(
            config.auth_rate_limit_max, config.auth_rate_limit_window_sec
        )
        self._server: asyncio.AbstractServer | None = None
        self._backup_task: asyncio.Task[None] | None = None
        self._stop_event = asyncio.Event()
        self.bound_port: int = config.port

    # ---- Lifecycle ----

    async def start(self) -> None:
        ssl_ctx: ssl.SSLContext | None = None
        if self.config.tls_cert_file and self.config.tls_key_file:
            ssl_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            ssl_ctx.minimum_version = ssl.TLSVersion.TLSv1_2
            ssl_ctx.load_cert_chain(self.config.tls_cert_file, self.config.tls_key_file)

        self._stop_event.clear()
        self._server = await asyncio.start_server(
            self._handle_client,
            host=self.config.host,
            port=self.config.port,
            ssl=ssl_ctx,
            limit=128 * 1024,
        )
        sock = self._server.sockets[0]
        self.bound_port = int(sock.getsockname()[1])
        logger.info(
            "CellCon server v%s listening on %s:%s (tls=%s, backup=%s)",
            __version__,
            self.config.host,
            self.bound_port,
            bool(ssl_ctx),
            self.config.backup_backend,
        )
        if self.config.enable_backup_scheduler and self.backup.enabled:
            self._backup_task = asyncio.create_task(self._backup_loop())

    async def serve_forever(self) -> None:
        if not self._server:
            await self.start()
        assert self._server is not None
        async with self._server:
            await self._stop_event.wait()

    async def stop(self) -> None:
        self._stop_event.set()
        if self._backup_task:
            self._backup_task.cancel()
            try:
                await self._backup_task
            except asyncio.CancelledError:
                pass
            self._backup_task = None
        await self.hub.close_all()
        if self._server:
            self._server.close()
            await self._server.wait_closed()
            self._server = None
        self.db.close()

    async def _backup_loop(self) -> None:
        interval = max(10, self.config.backup_interval_sec)
        while not self._stop_event.is_set():
            try:
                await asyncio.wait_for(self._stop_event.wait(), timeout=interval)
                return
            except asyncio.TimeoutError:
                pass
            try:
                reports = await asyncio.to_thread(self.backup.backup_all_accounts)
                for rep in reports:
                    created = rep.get("createdChunks") or []
                    if created:
                        await self.hub.broadcast_account(
                            rep["accountId"],
                            {"type": "backup.completed", "chunkCount": len(created)},
                        )
            except Exception:
                logger.exception("Scheduled chunked backup failed")

    # ---- Connection handling ----

    async def _handle_client(
        self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter
    ) -> None:
        peer = writer.get_extra_info("peername")
        client_ip = str(peer[0]) if peer else "unknown"
        is_ws = False
        try:
            req = await read_http_request(
                reader,
                client_ip,
                max_body_bytes=self.config.max_body_bytes,
            )
            if req is None:
                return

            if (
                req.path == "/api/v1/ws"
                and req.header("upgrade").lower() == "websocket"
            ):
                is_ws = True
                await self._handle_websocket(req, reader, writer)
                return

            extra_headers = self._cors_headers(req)
            if req.method == "OPTIONS":
                writer.write(build_json_response(204, None, extra_headers=extra_headers))
                await writer.drain()
                return

            status, payload = await self._dispatch(req)
            writer.write(build_json_response(status, payload, extra_headers=extra_headers))
            await writer.drain()
        except HttpProtocolError as exc:
            await self._safe_send_error(writer, exc.status, "protocol_error", exc.message)
        except ApiError as exc:
            await self._safe_send_error(writer, exc.status, exc.code, exc.message)
        except ValidationError as exc:
            await self._safe_send_error(writer, 400, exc.code, exc.message)
        except json.JSONDecodeError:
            await self._safe_send_error(writer, 400, "invalid_json", "Request body must be valid JSON")
        except BackupError as exc:
            await self._safe_send_error(writer, 502, "backup_error", str(exc))
        except Exception:
            logger.exception("Unhandled error while handling %s request", client_ip)
            await self._safe_send_error(writer, 500, "internal_error", "Internal server error")
        finally:
            if not is_ws:
                try:
                    writer.close()
                    await writer.wait_closed()
                except Exception:
                    pass

    async def _safe_send_error(
        self, writer: asyncio.StreamWriter, status: int, code: str, message: str
    ) -> None:
        try:
            writer.write(build_json_response(status, {"error": {"code": code, "message": message}}))
            await writer.drain()
        except Exception:
            pass

    def _cors_headers(self, req: HttpRequest) -> dict[str, str]:
        origin = req.header("origin")
        if not origin or not self.config.cors_allowed_origins:
            return {}
        if "*" in self.config.cors_allowed_origins or origin in self.config.cors_allowed_origins:
            return {
                "Access-Control-Allow-Origin": origin,
                "Access-Control-Allow-Headers": "Authorization, Content-Type",
                "Access-Control-Allow-Methods": "GET, POST, PUT, DELETE, OPTIONS",
                "Vary": "Origin",
            }
        return {}

    # ---- Auth helpers ----

    def _extract_bearer(self, req: HttpRequest, *, allow_query: bool = False) -> str | None:
        auth = req.header("authorization")
        if auth.lower().startswith("bearer "):
            tok = auth[7:].strip()
            if tok:
                return tok
        if allow_query:
            tok = req.query_param("token")
            if tok:
                return tok.strip()
        return None

    def _require_session(self, req: HttpRequest, *, allow_query: bool = False) -> dict[str, Any]:
        token = self._extract_bearer(req, allow_query=allow_query)
        if not token:
            raise ApiError(401, "unauthorized", "Missing Bearer access token")
        session = self.db.authenticate_access_token(token)
        if not session:
            raise ApiError(401, "unauthorized", "Invalid, expired, or revoked access token")
        return session

    def _check_auth_rate_limit(self, req: HttpRequest, scope: str) -> None:
        if not self.auth_limiter.allow(f"{scope}:{req.client_ip}"):
            raise ApiError(429, "rate_limited", "Too many authentication attempts; try again later")

    # ---- REST routing ----

    async def _dispatch(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        m = req.method
        p = req.path

        if m == "GET" and p == "/api/v1/health":
            return 200, {"ok": True, "version": __version__, "time": now_ms()}

        # Auth endpoints
        if m == "POST" and p == "/api/v1/auth/prelogin":
            return await self._auth_prelogin(req)
        if m == "POST" and p == "/api/v1/auth/register":
            return await self._auth_register(req)
        if m == "POST" and p == "/api/v1/auth/login":
            return await self._auth_login(req)
        if m == "POST" and p == "/api/v1/auth/refresh":
            return await self._auth_refresh(req)
        if m == "POST" and p == "/api/v1/auth/logout":
            return await self._auth_logout(req)

        # Devices
        if m == "GET" and p == "/api/v1/devices":
            return await self._devices_list(req)
        dev_match = DEVICE_PATH_RE.match(p)
        if m == "DELETE" and dev_match:
            return await self._devices_revoke(req, dev_match.group(1))

        # Encrypted Sync
        if m == "POST" and p == "/api/v1/sync/push":
            return await self._sync_push(req)
        if m == "GET" and p == "/api/v1/sync/pull":
            return await self._sync_pull(req)

        # Remote Commands
        if m == "POST" and p == "/api/v1/commands":
            return await self._commands_create(req)
        if m == "GET" and p == "/api/v1/commands":
            return await self._commands_list(req)
        ack_match = COMMAND_ACK_PATH_RE.match(p)
        if m == "POST" and ack_match:
            return await self._commands_ack(req, ack_match.group(1))

        # Chunked Cloud Backup
        if m == "GET" and p == "/api/v1/backup/status":
            return await self._backup_status(req)
        if m == "POST" and p == "/api/v1/backup/trigger":
            return await self._backup_trigger(req)
        if m == "GET" and p == "/api/v1/backup/chunks":
            return await self._backup_chunks(req)
        if m == "POST" and p == "/api/v1/backup/verify":
            return await self._backup_verify(req)
        if m == "POST" and p == "/api/v1/backup/restore":
            return await self._backup_restore(req)
        if m == "POST" and p == "/api/v1/backup/rebuild-index":
            return await self._backup_rebuild_index(req)

        raise ApiError(404, "not_found", f"No route for {m} {p}")

    # ---- Auth handlers ----

    async def _auth_prelogin(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        self._check_auth_rate_limit(req, "prelogin")
        body = require_dict(req.json_body(), "body")
        username = validate_username(body.get("username"))
        acct = self.db.get_account_by_username(username)
        if not acct:
            raise ApiError(404, "account_not_found", "Account not found")
        return 200, {
            "username": acct["username"],
            "authSalt": acct["auth_salt"],
            "kdfSalt": acct["kdf_salt"],
            "kdfParams": json.loads(acct["kdf_params_json"]),
            "keyVersion": int(acct["key_version"]),
        }

    async def _auth_register(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        if not self.config.allow_registration:
            raise ApiError(403, "registration_disabled", "Registration is disabled on this server")
        self._check_auth_rate_limit(req, "register")
        body = require_dict(req.json_body(), "body")
        username = validate_username(body.get("username"))
        auth_key = decode_b64(body.get("authKey"), "authKey", exact_len=32)
        auth_salt = body.get("authSalt")
        decode_b64(auth_salt, "authSalt", min_len=16, max_len=64)
        kdf_salt = body.get("kdfSalt")
        decode_b64(kdf_salt, "kdfSalt", min_len=16, max_len=64)
        kdf_params = validate_kdf_params(body.get("kdfParams"))
        wrapped_amk = validate_envelope(body.get("wrappedAmk"), "wrappedAmk")
        device_info = validate_device_info(body.get("device"))

        auth_hash = await asyncio.to_thread(hash_auth_key, auth_key)
        try:
            acct = self.db.create_account(
                username=username,
                auth_hash=auth_hash,
                auth_salt=auth_salt,
                kdf_salt=kdf_salt,
                kdf_params=kdf_params,
                wrapped_amk=wrapped_amk,
            )
        except sqlite3.IntegrityError as exc:
            raise ApiError(409, "username_taken", "Username is already registered") from exc

        device = self.db.upsert_device(
            account_id=acct["account_id"],
            name=device_info["name"],
            platform=device_info["platform"],
            public_key=device_info["publicKey"],
            device_id=device_info["deviceId"],
        )
        access_token = generate_token(32)
        refresh_token = generate_token(40)
        session = self.db.create_session(
            account_id=acct["account_id"],
            device_id=device["device_id"],
            access_token=access_token,
            refresh_token=refresh_token,
            access_ttl_sec=self.config.access_token_ttl_sec,
            refresh_ttl_sec=self.config.refresh_token_ttl_sec,
        )
        self.db.log_audit(
            "account_registered",
            account_id=acct["account_id"],
            device_id=device["device_id"],
        )
        return 201, {
            "accountId": acct["account_id"],
            "username": acct["username"],
            "deviceId": device["device_id"],
            "accessToken": access_token,
            "refreshToken": refresh_token,
            "expiresAt": session["expiresAt"],
            "authSalt": acct["auth_salt"],
            "kdfSalt": acct["kdf_salt"],
            "kdfParams": json.loads(acct["kdf_params_json"]),
            "wrappedAmk": json.loads(acct["wrapped_amk_json"]),
            "keyVersion": int(acct["key_version"]),
        }

    async def _auth_login(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        self._check_auth_rate_limit(req, "login")
        body = require_dict(req.json_body(), "body")
        username = validate_username(body.get("username"))
        auth_key = decode_b64(body.get("authKey"), "authKey", exact_len=32)
        device_info = validate_device_info(body.get("device"))

        acct = self.db.get_account_by_username(username)
        if not acct:
            raise ApiError(401, "invalid_credentials", "Invalid username or credentials")
        valid = await asyncio.to_thread(verify_auth_key, auth_key, acct["auth_hash"])
        if not valid:
            self.db.log_audit("login_failed", account_id=acct["account_id"], detail=req.client_ip)
            raise ApiError(401, "invalid_credentials", "Invalid username or credentials")

        device = self.db.upsert_device(
            account_id=acct["account_id"],
            name=device_info["name"],
            platform=device_info["platform"],
            public_key=device_info["publicKey"],
            device_id=device_info["deviceId"],
        )
        access_token = generate_token(32)
        refresh_token = generate_token(40)
        session = self.db.create_session(
            account_id=acct["account_id"],
            device_id=device["device_id"],
            access_token=access_token,
            refresh_token=refresh_token,
            access_ttl_sec=self.config.access_token_ttl_sec,
            refresh_ttl_sec=self.config.refresh_token_ttl_sec,
        )
        self.db.log_audit(
            "login_success",
            account_id=acct["account_id"],
            device_id=device["device_id"],
        )
        return 200, {
            "accountId": acct["account_id"],
            "username": acct["username"],
            "deviceId": device["device_id"],
            "accessToken": access_token,
            "refreshToken": refresh_token,
            "expiresAt": session["expiresAt"],
            "authSalt": acct["auth_salt"],
            "kdfSalt": acct["kdf_salt"],
            "kdfParams": json.loads(acct["kdf_params_json"]),
            "wrappedAmk": json.loads(acct["wrapped_amk_json"]),
            "keyVersion": int(acct["key_version"]),
        }

    async def _auth_refresh(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        self._check_auth_rate_limit(req, "refresh")
        body = require_dict(req.json_body(), "body")
        old_refresh = require_str(body, "refreshToken", min_len=20, max_len=256)
        new_access = generate_token(32)
        new_refresh = generate_token(40)
        rotated = self.db.rotate_refresh_token(
            old_refresh_token=old_refresh,
            new_access_token=new_access,
            new_refresh_token=new_refresh,
            access_ttl_sec=self.config.access_token_ttl_sec,
            refresh_ttl_sec=self.config.refresh_token_ttl_sec,
        )
        if not rotated:
            raise ApiError(401, "invalid_refresh_token", "Refresh token is invalid or revoked")
        return 200, {
            "accessToken": new_access,
            "refreshToken": new_refresh,
            "expiresAt": rotated["expiresAt"],
            "deviceId": rotated["deviceId"],
        }

    async def _auth_logout(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        session = self._require_session(req)
        self.db.revoke_session(session["session_id"])
        return 200, {"ok": True}

    # ---- Device handlers ----

    async def _devices_list(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        session = self._require_session(req)
        online = await self.hub.online_device_ids(session["account_id"])
        devices = []
        for d in self.db.list_devices(session["account_id"]):
            devices.append(
                {
                    "deviceId": d["device_id"],
                    "name": d["name"],
                    "platform": d["platform"],
                    "publicKey": d["public_key"],
                    "createdAt": int(d["created_at"]),
                    "lastSeenAt": int(d["last_seen_at"]),
                    "revokedAt": int(d["revoked_at"]) if d["revoked_at"] is not None else None,
                    "online": d["device_id"] in online,
                    "isCurrent": d["device_id"] == session["device_id"],
                }
            )
        return 200, {"devices": devices}

    async def _devices_revoke(
        self, req: HttpRequest, target_device_id: str
    ) -> tuple[int, dict[str, Any]]:
        session = self._require_session(req)
        ok = self.db.revoke_device(session["account_id"], target_device_id)
        if not ok:
            raise ApiError(404, "device_not_found", "Device not found")
        await self.hub.close_device(session["account_id"], target_device_id)
        await self.hub.broadcast_account(
            session["account_id"],
            {"type": "device.revoked", "deviceId": target_device_id},
        )
        self.db.log_audit(
            "device_revoked",
            account_id=session["account_id"],
            device_id=session["device_id"],
            detail=f"revoked={target_device_id}",
        )
        return 200, {"ok": True, "deviceId": target_device_id}

    # ---- Sync handlers ----

    async def _sync_push(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        session = self._require_session(req)
        body = require_dict(req.json_body(), "body")
        raw_items = body.get("items")
        if not isinstance(raw_items, list):
            raise ValidationError("items must be a list")
        if len(raw_items) > MAX_PUSH_BATCH:
            raise ValidationError(f"Batch size exceeds max {MAX_PUSH_BATCH}")
        validated = [validate_sync_item(item) for item in raw_items]
        accepted, skipped, broadcast_items, latest_seq = self.db.push_sync_items(
            account_id=session["account_id"],
            origin_device_id=session["device_id"],
            items=validated,
        )
        if broadcast_items:
            await self.hub.broadcast_account(
                session["account_id"],
                {
                    "type": "sync.items",
                    "items": broadcast_items,
                    "latestSeq": latest_seq,
                },
                exclude_device_id=session["device_id"],
            )
        return 200, {
            "accepted": accepted,
            "skipped": skipped,
            "latestSeq": latest_seq,
        }

    async def _sync_pull(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        session = self._require_session(req)
        since_raw = req.query_param("since", "0") or "0"
        limit_raw = req.query_param("limit", "200") or "200"
        kind = req.query_param("kind")
        try:
            since = max(0, int(since_raw))
            limit = max(1, min(500, int(limit_raw)))
        except ValueError as exc:
            raise ValidationError("since and limit must be integers") from exc
        if kind and kind not in ("sms", "call", "annotation", "thread_meta"):
            raise ValidationError("Invalid kind filter")
        items, next_seq, has_more = self.db.pull_sync_items(
            account_id=session["account_id"],
            since_seq=since,
            limit=limit,
            kind=kind,
        )
        return 200, {
            "items": items,
            "nextSeq": next_seq,
            "hasMore": has_more,
            "latestSeq": self.db.get_latest_sync_seq(session["account_id"]),
        }

    # ---- Remote Commands handlers ----

    async def _commands_create(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        session = self._require_session(req)
        body = require_dict(req.json_body(), "body")
        cmd_id = body.get("commandId") or new_id("cmd")
        if not isinstance(cmd_id, str) or not ITEM_ID_RE.match(cmd_id):
            raise ValidationError("commandId is invalid")
        target_device_id = require_str(body, "targetDeviceId", min_len=4, max_len=160)
        command_type = require_str(body, "commandType", min_len=3, max_len=32)
        if command_type not in ALLOWED_COMMAND_TYPES:
            raise ValidationError(f"commandType must be one of {sorted(ALLOWED_COMMAND_TYPES)}")
        envelope = validate_envelope(body.get("envelope"), "envelope")
        default_exp = now_ms() + 5 * 60 * 1000
        expires_at = body.get("expiresAt", default_exp)
        if isinstance(expires_at, bool) or not isinstance(expires_at, int):
            raise ValidationError("expiresAt must be an integer")

        target = self.db.get_device(session["account_id"], target_device_id)
        if not target or target["revoked_at"] is not None:
            raise ApiError(404, "target_device_not_found", "Target device does not exist or is revoked")

        try:
            cmd = self.db.create_command(
                command_id=cmd_id,
                account_id=session["account_id"],
                source_device_id=session["device_id"],
                target_device_id=target_device_id,
                command_type=command_type,
                envelope=envelope,
                expires_at=expires_at,
            )
        except sqlite3.IntegrityError as exc:
            raise ApiError(409, "duplicate_command", "commandId already exists") from exc

        await self.hub.send_to_device(
            session["account_id"],
            target_device_id,
            {"type": "command.created", "command": cmd},
        )
        return 201, cmd

    async def _commands_list(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        session = self._require_session(req)
        scope = (req.query_param("scope", "all") or "all").lower()
        if scope not in ("inbox", "outbox", "all"):
            raise ValidationError("scope must be inbox, outbox, or all")
        status = req.query_param("status")
        if status and status not in ALLOWED_COMMAND_STATUSES:
            raise ValidationError("Invalid status filter")
        since_raw = req.query_param("since", "0") or "0"
        try:
            since_ms = max(0, int(since_raw))
        except ValueError as exc:
            raise ValidationError("since must be an integer") from exc
        commands = self.db.list_commands(
            account_id=session["account_id"],
            device_id=session["device_id"],
            scope=scope,
            status=status,
            since_ms=since_ms,
        )
        return 200, {"commands": commands}

    async def _commands_ack(self, req: HttpRequest, command_id: str) -> tuple[int, dict[str, Any]]:
        session = self._require_session(req)
        cmd = self.db.get_command(session["account_id"], command_id)
        if not cmd:
            raise ApiError(404, "command_not_found", "Command not found")

        body = require_dict(req.json_body(), "body")
        status = require_str(body, "status", min_len=3, max_len=32)
        if status not in ALLOWED_COMMAND_STATUSES:
            raise ValidationError("Invalid command status")

        caller = session["device_id"]
        if status == "cancelled":
            if caller != cmd["sourceDeviceId"]:
                raise ApiError(403, "forbidden", "Only the source device can cancel a command")
        else:
            if caller != cmd["targetDeviceId"]:
                raise ApiError(403, "forbidden", "Only the target device can acknowledge a command")

        result_env = None
        if body.get("resultEnvelope") is not None:
            result_env = validate_envelope(body.get("resultEnvelope"), "resultEnvelope")

        updated = self.db.update_command_status(
            account_id=session["account_id"],
            command_id=command_id,
            status=status,
            result_envelope=result_env,
        )
        assert updated is not None
        await self.hub.broadcast_account(
            session["account_id"],
            {"type": "command.updated", "command": updated},
        )
        return 200, updated

    # ---- Backup handlers ----

    async def _backup_status(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        session = self._require_session(req)
        return 200, self.backup.status_for_account(session["account_id"])

    async def _backup_trigger(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        session = self._require_session(req)
        result = await asyncio.to_thread(self.backup.backup_account, session["account_id"])
        created = result.get("createdChunks") or []
        if created:
            await self.hub.broadcast_account(
                session["account_id"],
                {"type": "backup.completed", "chunkCount": len(created)},
            )
        return 200, result

    async def _backup_chunks(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        session = self._require_session(req)
        return 200, {"chunks": self.db.list_backup_chunks(session["account_id"])}

    async def _backup_verify(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        session = self._require_session(req)
        result = await asyncio.to_thread(self.backup.verify_account, session["account_id"])
        return 200, result

    async def _backup_restore(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        session = self._require_session(req)
        body = require_dict(req.json_body(), "body") if req.body else {}
        chunk_ids = body.get("chunkIds")
        if chunk_ids is not None:
            if not isinstance(chunk_ids, list) or not all(isinstance(c, str) for c in chunk_ids):
                raise ValidationError("chunkIds must be a list of strings")
        result = await asyncio.to_thread(
            self.backup.restore_account, session["account_id"], chunk_ids
        )
        if result.get("restoredRecords", 0) > 0:
            await self.hub.broadcast_account(
                session["account_id"],
                {"type": "backup.restored", "restoredRecords": result["restoredRecords"]},
            )
        return 200, result

    async def _backup_rebuild_index(self, req: HttpRequest) -> tuple[int, dict[str, Any]]:
        session = self._require_session(req)
        result = await asyncio.to_thread(
            self.backup.rebuild_index_from_store, session["account_id"]
        )
        return 200, result

    # ---- WebSocket handler ----

    async def _handle_websocket(
        self,
        req: HttpRequest,
        reader: asyncio.StreamReader,
        writer: asyncio.StreamWriter,
    ) -> None:
        ws_key = req.header("sec-websocket-key")
        if not ws_key:
            await self._safe_send_error(writer, 400, "bad_ws_handshake", "Missing Sec-WebSocket-Key")
            return
        try:
            session = self._require_session(req, allow_query=True)
        except ApiError as exc:
            await self._safe_send_error(writer, exc.status, exc.code, exc.message)
            return

        writer.write(build_ws_handshake_response(ws_key))
        await writer.drain()

        ws = WebSocketConnection(reader, writer)
        account_id = session["account_id"]
        device_id = session["device_id"]

        became_online = await self.hub.register(account_id, device_id, ws)
        try:
            await ws.send_json(
                {
                    "type": "connected",
                    "deviceId": device_id,
                    "latestSeq": self.db.get_latest_sync_seq(account_id),
                    "time": now_ms(),
                }
            )
            if became_online:
                await self.hub.broadcast_account(
                    account_id,
                    {"type": "device.presence", "deviceId": device_id, "online": True},
                    exclude_device_id=device_id,
                )

            while not ws.closed:
                msg_text = await ws.recv_message()
                if msg_text is None:
                    break
                try:
                    msg = json.loads(msg_text)
                except json.JSONDecodeError:
                    await ws.send_json({"type": "error", "message": "Invalid JSON message"})
                    continue
                if not isinstance(msg, dict):
                    continue
                mtype = msg.get("type")
                if mtype == "ping":
                    await ws.send_json({"type": "pong", "time": now_ms()})
                elif mtype == "sync.request":
                    since = msg.get("since", 0)
                    if isinstance(since, int) and since >= 0:
                        items, next_seq, has_more = self.db.pull_sync_items(
                            account_id=account_id, since_seq=since, limit=200
                        )
                        await ws.send_json(
                            {
                                "type": "sync.items",
                                "items": items,
                                "nextSeq": next_seq,
                                "hasMore": has_more,
                                "latestSeq": self.db.get_latest_sync_seq(account_id),
                            }
                        )
        finally:
            went_offline = await self.hub.unregister(account_id, device_id, ws)
            if went_offline:
                await self.hub.broadcast_account(
                    account_id,
                    {"type": "device.presence", "deviceId": device_id, "online": False},
                    exclude_device_id=device_id,
                )
            await ws.close()
