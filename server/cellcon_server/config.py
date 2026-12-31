"""Environment-based configuration for CellCon server."""

from __future__ import annotations

import os
from dataclasses import dataclass, field


def _env_int(name: str, default: int) -> int:
    raw = os.environ.get(name)
    if raw is None or raw == "":
        return default
    return int(raw)


def _env_bool(name: str, default: bool) -> bool:
    raw = os.environ.get(name)
    if raw is None or raw == "":
        return default
    return raw.strip().lower() in ("1", "true", "yes", "on")


@dataclass(frozen=True)
class ServerConfig:
    host: str = "0.0.0.0"
    port: int = 8787
    db_path: str = "./data/cellcon.sqlite3"
    max_body_bytes: int = 4 * 1024 * 1024
    access_token_ttl_sec: int = 3600
    refresh_token_ttl_sec: int = 60 * 60 * 24 * 30
    auth_rate_limit_max: int = 20
    auth_rate_limit_window_sec: int = 60
    allow_registration: bool = True

    # Chunked cloud backup settings
    backup_backend: str = "local"  # local | s3 | http | disabled
    backup_local_dir: str = "./backups"
    backup_interval_sec: int = 300
    backup_chunk_max_records: int = 500
    backup_chunk_max_bytes: int = 1024 * 1024  # 1 MiB uncompressed JSONL per chunk
    backup_max_retries: int = 3
    backup_key_b64: str = ""  # optional extra server-side AES-256-CBC+HMAC-SHA256 envelope

    # S3-compatible object store (AWS S3, MinIO, R2, B2)
    s3_endpoint: str = ""
    s3_bucket: str = ""
    s3_region: str = "us-east-1"
    s3_access_key: str = ""
    s3_secret_key: str = ""
    s3_prefix: str = "cellcon"
    s3_force_path_style: bool = True

    # Generic HTTP backup store
    http_backup_url: str = ""
    http_backup_token: str = ""

    # Optional TLS for terminating HTTPS directly on the server
    tls_cert_file: str = ""
    tls_key_file: str = ""

    # Internal testing knob: disable background backup timer when desired
    enable_backup_scheduler: bool = True
    cors_allowed_origins: tuple[str, ...] = field(default_factory=tuple)

    @classmethod
    def from_env(cls) -> "ServerConfig":
        origins_raw = os.environ.get("CELLCON_CORS_ORIGINS", "").strip()
        origins = tuple(o.strip() for o in origins_raw.split(",") if o.strip())
        return cls(
            host=os.environ.get("CELLCON_HOST", "0.0.0.0"),
            port=_env_int("CELLCON_PORT", 8787),
            db_path=os.environ.get("CELLCON_DB_PATH", "./data/cellcon.sqlite3"),
            max_body_bytes=_env_int("CELLCON_MAX_BODY_BYTES", 4 * 1024 * 1024),
            access_token_ttl_sec=_env_int("CELLCON_ACCESS_TTL_SEC", 3600),
            refresh_token_ttl_sec=_env_int("CELLCON_REFRESH_TTL_SEC", 60 * 60 * 24 * 30),
            auth_rate_limit_max=_env_int("CELLCON_AUTH_RATE_MAX", 20),
            auth_rate_limit_window_sec=_env_int("CELLCON_AUTH_RATE_WINDOW_SEC", 60),
            allow_registration=_env_bool("CELLCON_ALLOW_REGISTRATION", True),
            backup_backend=os.environ.get("CELLCON_BACKUP_BACKEND", "local").strip().lower(),
            backup_local_dir=os.environ.get("CELLCON_BACKUP_LOCAL_DIR", "./backups"),
            backup_interval_sec=_env_int("CELLCON_BACKUP_INTERVAL_SEC", 300),
            backup_chunk_max_records=_env_int("CELLCON_BACKUP_CHUNK_MAX_RECORDS", 500),
            backup_chunk_max_bytes=_env_int("CELLCON_BACKUP_CHUNK_MAX_BYTES", 1024 * 1024),
            backup_max_retries=_env_int("CELLCON_BACKUP_MAX_RETRIES", 3),
            backup_key_b64=os.environ.get("CELLCON_BACKUP_KEY", "").strip(),
            s3_endpoint=os.environ.get("CELLCON_S3_ENDPOINT", "").strip(),
            s3_bucket=os.environ.get("CELLCON_S3_BUCKET", "").strip(),
            s3_region=os.environ.get("CELLCON_S3_REGION", "us-east-1").strip(),
            s3_access_key=os.environ.get("CELLCON_S3_ACCESS_KEY", "").strip(),
            s3_secret_key=os.environ.get("CELLCON_S3_SECRET_KEY", "").strip(),
            s3_prefix=os.environ.get("CELLCON_S3_PREFIX", "cellcon").strip().strip("/"),
            s3_force_path_style=_env_bool("CELLCON_S3_PATH_STYLE", True),
            http_backup_url=os.environ.get("CELLCON_HTTP_BACKUP_URL", "").strip().rstrip("/"),
            http_backup_token=os.environ.get("CELLCON_HTTP_BACKUP_TOKEN", "").strip(),
            tls_cert_file=os.environ.get("CELLCON_TLS_CERT", "").strip(),
            tls_key_file=os.environ.get("CELLCON_TLS_KEY", "").strip(),
            enable_backup_scheduler=_env_bool("CELLCON_ENABLE_BACKUP_SCHEDULER", True),
            cors_allowed_origins=origins,
        )
