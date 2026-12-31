"""Strict request & E2EE envelope validation."""

from __future__ import annotations

import base64
import binascii
import re
from typing import Any

USERNAME_RE = re.compile(r"^[a-z0-9][a-z0-9._-]{2,31}$")
ITEM_ID_RE = re.compile(r"^[A-Za-z0-9:._-]{4,160}$")
ALLOWED_KINDS = frozenset({"sms", "call", "annotation", "thread_meta"})
ALLOWED_COMMAND_TYPES = frozenset({"send_sms", "place_call", "sync_now"})
ALLOWED_COMMAND_STATUSES = frozenset(
    {"pending", "delivered", "executing", "completed", "failed", "rejected", "cancelled"}
)
ALLOWED_PLATFORMS = frozenset({"android", "ios", "desktop", "web", "cli"})

MAX_CIPHERTEXT_BYTES = 256 * 1024  # 256 KiB per item envelope
NONCE_BYTES = 12
TAG_BYTES = 16
MAX_PUSH_BATCH = 500


class ValidationError(Exception):
    def __init__(self, message: str, code: str = "invalid_request") -> None:
        super().__init__(message)
        self.message = message
        self.code = code


def require_dict(value: Any, name: str) -> dict[str, Any]:
    if not isinstance(value, dict):
        raise ValidationError(f"{name} must be an object")
    return value


def require_str(obj: dict[str, Any], key: str, *, min_len: int = 1, max_len: int = 256) -> str:
    val = obj.get(key)
    if not isinstance(val, str):
        raise ValidationError(f"{key} must be a string")
    if len(val) < min_len or len(val) > max_len:
        raise ValidationError(f"{key} length must be between {min_len} and {max_len}")
    return val


def require_int(obj: dict[str, Any], key: str, *, min_val: int | None = None, max_val: int | None = None) -> int:
    val = obj.get(key)
    if isinstance(val, bool) or not isinstance(val, int):
        raise ValidationError(f"{key} must be an integer")
    if min_val is not None and val < min_val:
        raise ValidationError(f"{key} must be >= {min_val}")
    if max_val is not None and val > max_val:
        raise ValidationError(f"{key} must be <= {max_val}")
    return val


def decode_b64(
    value: Any,
    name: str,
    *,
    exact_len: int | None = None,
    min_len: int = 0,
    max_len: int = MAX_CIPHERTEXT_BYTES,
) -> bytes:
    if not isinstance(value, str) or not value:
        raise ValidationError(f"{name} must be a non-empty base64 string")
    try:
        raw = base64.b64decode(value, validate=True)
    except (binascii.Error, ValueError) as exc:
        raise ValidationError(f"{name} is not valid base64") from exc
    if exact_len is not None and len(raw) != exact_len:
        raise ValidationError(f"{name} must decode to exactly {exact_len} bytes")
    if len(raw) < min_len or len(raw) > max_len:
        raise ValidationError(f"{name} decoded length must be between {min_len} and {max_len}")
    return raw


def validate_username(raw: Any) -> str:
    if not isinstance(raw, str):
        raise ValidationError("username must be a string")
    uname = raw.strip().lower()
    if not USERNAME_RE.match(uname):
        raise ValidationError(
            "username must be 3-32 chars using lowercase letters, digits, ., _, or -"
        )
    return uname


def validate_envelope(raw: Any, name: str = "envelope") -> dict[str, Any]:
    env = require_dict(raw, name)
    decode_b64(env.get("ciphertext"), f"{name}.ciphertext", min_len=0, max_len=MAX_CIPHERTEXT_BYTES)
    decode_b64(env.get("nonce"), f"{name}.nonce", exact_len=NONCE_BYTES)
    decode_b64(env.get("tag"), f"{name}.tag", exact_len=TAG_BYTES)
    key_version = env.get("keyVersion", 1)
    if isinstance(key_version, bool) or not isinstance(key_version, int) or key_version < 1:
        raise ValidationError(f"{name}.keyVersion must be a positive integer")
    return {
        "ciphertext": env["ciphertext"],
        "nonce": env["nonce"],
        "tag": env["tag"],
        "keyVersion": key_version,
    }


def validate_kdf_params(raw: Any) -> dict[str, Any]:
    kp = require_dict(raw, "kdfParams")
    alg = kp.get("alg")
    if alg != "PBKDF2-HMAC-SHA256":
        raise ValidationError("kdfParams.alg must be PBKDF2-HMAC-SHA256")
    iterations = require_int(kp, "iterations", min_val=10000, max_val=2_000_000)
    hash_len = require_int(kp, "hashLen", min_val=32, max_val=64)
    return {"alg": alg, "iterations": iterations, "hashLen": hash_len}


def validate_device_info(raw: Any) -> dict[str, Any]:
    dev = require_dict(raw, "device")
    name = require_str(dev, "name", min_len=1, max_len=80).strip()
    platform = str(dev.get("platform", "android")).strip().lower()
    if platform not in ALLOWED_PLATFORMS:
        raise ValidationError(f"device.platform must be one of {sorted(ALLOWED_PLATFORMS)}")
    device_id = dev.get("deviceId")
    if device_id is not None:
        if not isinstance(device_id, str) or not ITEM_ID_RE.match(device_id):
            raise ValidationError("device.deviceId is invalid")
    public_key = dev.get("publicKey")
    if public_key is not None and public_key != "":
        decode_b64(public_key, "device.publicKey", min_len=16, max_len=256)
    else:
        public_key = None
    return {
        "deviceId": device_id,
        "name": name,
        "platform": platform,
        "publicKey": public_key,
    }


def validate_sync_item(raw: Any) -> dict[str, Any]:
    item = require_dict(raw, "item")
    item_id = require_str(item, "itemId", min_len=4, max_len=160)
    if not ITEM_ID_RE.match(item_id):
        raise ValidationError("item.itemId contains invalid characters")
    kind = require_str(item, "kind", min_len=2, max_len=32)
    if kind not in ALLOWED_KINDS:
        raise ValidationError(f"item.kind must be one of {sorted(ALLOWED_KINDS)}")
    client_ts = require_int(item, "clientTimestamp", min_val=0, max_val=9_999_999_999_999)
    deleted = bool(item.get("deleted", False))
    envelope = validate_envelope(item.get("envelope"), "item.envelope")
    key_version = item.get("keyVersion", envelope["keyVersion"])
    if isinstance(key_version, bool) or not isinstance(key_version, int) or key_version < 1:
        raise ValidationError("item.keyVersion must be a positive integer")
    return {
        "itemId": item_id,
        "kind": kind,
        "clientTimestamp": client_ts,
        "deleted": deleted,
        "keyVersion": key_version,
        "envelope": envelope,
    }
