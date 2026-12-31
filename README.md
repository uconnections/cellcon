# CellCon — E2EE Multi-Device SMS & Call Log Manager

CellCon is an **end-to-end encrypted (E2EE)** Android SMS & Call Log manager backed by a **self-hosted zero-knowledge sync server** with **encrypted chunked cloud backup**.

## Features

- **Unified searchable timeline**: SMS threads and call logs merged per contact with filters (`All`, `SMS`, `Calls`, `Unread`, `Follow-up`) and full-text local search.
- **Multi-device real-time sync**: Instant push over WebSocket (`RFC 6455`) + REST delta pull with Last-Write-Wins (LWW) conflict resolution and monotonic `syncSeq`.
- **Remote SMS & call trigger**: Send SMS messages or trigger calls from one paired device through another via E2EE remote commands, with live status updates and an optional confirmation dialog on the executing phone.
- **Shared annotations**: Labels, notes, read/unread state, follow-up flag, and pinned state synced across all devices.
- **Zero-knowledge accounts & device sessions**:
  - Client generates a random 256-bit Account Master Key (AMK).
  - Password derives separate `authKey` and `encKek` via PBKDF2-HMAC-SHA256 (210,000 iterations).
  - Server hashes `authKey` with `scrypt` and only ever stores AES-256-GCM ciphertext envelopes.
  - Per-device rotating refresh tokens and instant device revocation (closes live WebSocket immediately).
- **Secure chunked cloud backup**:
  - Server partitions already-E2EE records into bounded, gzip-compressed chunks (`CELLCON_BACKUP_CHUNK_MAX_RECORDS` / `CELLCON_BACKUP_CHUNK_MAX_BYTES`).
  - Optional outer `CCBK` authenticated encryption envelope (AES-256-CBC + HMAC-SHA256) via `CELLCON_BACKUP_KEY`.
  - SHA-256 checksum manifests, retry with exponential backoff, remote integrity verification, and idempotent restore.
  - Supports **Local directory**, **S3-compatible object storage** (AWS S3, MinIO, Cloudflare R2, Backblaze B2 via AWS SigV4), and **generic HTTP** backends.
- **Local import/export**: Android **SMS Backup & Restore XML**, **CSV**, and **JSON** (with shared labels/notes/follow-up metadata) via Android Storage Access Framework (SAF).

## Repository Layout

```text
cellcon/
├── docs/E2EE_PROTOCOL.md     # Key hierarchy, envelope format, AAD bindings, chunked backup spec
├── server/                   # Zero-dependency Python 3.11+ sync & cloud backup server (SQLite WAL)
│   ├── cellcon_server/
│   ├── tests/test_server.py
│   ├── run_server.py
│   ├── Dockerfile
│   └── docker-compose.yml
└── android/                  # Native Kotlin / Jetpack Compose Android app (Material 3, Room, WorkManager, OkHttp)
    ├── gradle/libs.versions.toml
    └── app/src/main/java/com/cellcon/app/
```

## 1. Run the Self-Hosted Server

### Option A: Direct Python (zero third-party dependencies)

Requires Python 3.11+ (tested on Python 3.13.5) and `openssl` (only needed when `CELLCON_BACKUP_KEY` is set):

```bash
cd server
export CELLCON_HOST=0.0.0.0
export CELLCON_PORT=8787
export CELLCON_DB_PATH=./data/cellcon.sqlite3
export CELLCON_BACKUP_BACKEND=local
export CELLCON_BACKUP_LOCAL_DIR=./backups
# Optional extra outer encryption on backup chunks:
# export CELLCON_BACKUP_KEY="$(openssl rand -base64 32)"
python3 run_server.py
```

### Option B: Docker Compose

```bash
cd server
docker compose up -d --build
```

### Run Server Tests

```bash
python3 -m unittest discover -s server/tests -v
```

### Cloud Backup Configuration (S3 / MinIO / R2 / B2)

```bash
export CELLCON_BACKUP_BACKEND=s3
export CELLCON_S3_ENDPOINT=https://s3.amazonaws.com   # or your MinIO/R2/B2 endpoint
export CELLCON_S3_BUCKET=my-cellcon-backups
export CELLCON_S3_REGION=us-east-1
export CELLCON_S3_ACCESS_KEY=...
export CELLCON_S3_SECRET_KEY=...
export CELLCON_S3_PREFIX=cellcon
export CELLCON_BACKUP_CHUNK_MAX_RECORDS=500
export CELLCON_BACKUP_CHUNK_MAX_BYTES=1048576
```

### Backup Admin CLI

```bash
cd server
python3 -m cellcon_server.cli backup-all
python3 -m cellcon_server.cli list-chunks alice
python3 -m cellcon_server.cli verify alice
python3 -m cellcon_server.cli restore alice
python3 -m cellcon_server.cli rebuild-index alice
# Full bare-metal recovery into a brand-new empty SQLite DB:
python3 -m cellcon_server.cli restore-account-id <account_id>
```

### Optional Local S3 (MinIO) for Cloud Backup Testing

```bash
cd server
docker compose --profile minio up -d
# MinIO S3 API: http://localhost:9000   Console: http://localhost:9001
```

## How the Backup, Backend, and Sync Processes Work

### Backend Request & Sync Lifecycle
1. **Zero-knowledge account auth**: Client derives `authKey` (sent to server, hashed with `scrypt`) and `encKek` (never leaves device, wraps random 256-bit `AMK`).
2. **Per-device sessions**: Each device receives rotating access + refresh tokens hashed with SHA-256 in SQLite; revoking a device invalidates its tokens and kicks its WebSocket immediately.
3. **Encrypted sync items**: Android reads SMS/Call Logs and shared annotations, encrypts each payload with AES-256-GCM (AAD bound to `accountId|kind|itemId|keyVersion`), and pushes to `POST /api/v1/sync/push`.
4. **Atomic ordering & real-time fanout**: SQLite assigns a monotonic `syncSeq` using `BEGIN IMMEDIATE` and LWW (`(clientTimestamp, originDeviceId)`), then the WebSocket hub pushes `sync.items` live to all other online devices.
5. **Remote commands**: `send_sms`, `place_call`, and `sync_now` payloads are encrypted end-to-end, delivered over WebSocket (or polled via REST), executed with permission/confirmation guards on the target phone, and acknowledged with an E2EE `resultEnvelope`.

### Chunked Cloud Backup & Disaster Recovery Lifecycle
1. **Chunking**: Server selects `sync_items` with `sync_seq > last_backed_up_seq` and partitions them by both `CELLCON_BACKUP_CHUNK_MAX_RECORDS` and `CELLCON_BACKUP_CHUNK_MAX_BYTES`.
2. **Compression & optional outer encryption**: Canonical JSONL is gzip-compressed (`mtime=0`). If `CELLCON_BACKUP_KEY` is configured, it is wrapped in `CCBK` v1 (`AES-256-CBC` + Encrypt-then-MAC `HMAC-SHA256`).
3. **Upload & manifests**: Each chunk and its SHA-256 manifest JSON are uploaded with exponential-backoff retries to `local`, `s3` (AWS SigV4), or `http`. Zero-knowledge `account_meta.json` is saved alongside for bare-metal recovery.
4. **Verify**: Re-downloads chunks and validates exact byte size + SHA-256 checksum.
5. **Restore / Rebuild Index**: `rebuild-index` scans manifests directly from cloud storage (`os.walk` / S3 `ListObjectsV2` / HTTP `_list`); `restore` verifies checksums, unwraps `CCBK`, decompresses gzip, and idempotently restores records into SQLite; `restore-account-id` recovers an entire account into a brand-new empty DB.

## 2. Build the Android App

Open `/android` in **Android Studio (Ladybug / 2024.2+)** with **JDK 17** and **Android SDK 35**, sync Gradle, and build/run on Android 8.0+ (API 26+) devices:

- Or from the command line once a Gradle wrapper/installation is available:
  - `gradle assembleDebug`
  - `gradle testDebugUnitTest`

### First-Run Setup on Two Devices

1. Launch CellCon on Device A.
2. Enter your self-hosted server URL (e.g., `https://cellcon.example.com` or `http://192.168.1.100:8787` on LAN), tap **Test Server**.
3. Open **Create Account**, pick a username & strong passphrase, and tap **Register**.
4. Grant SMS, Call Log, Phone State, Contacts, and (optional) Call Phone / Notifications permissions under **Backup -> Permissions**.
5. Install CellCon on Device B, sign in with the **same username & passphrase** on **Sign In** — Device B unwraps the same E2EE master key locally and pulls all synced threads & call logs in real time.

## Security Notes

- Always terminate **TLS (`https://` / `wss://`)** via a reverse proxy (Caddy, Nginx, Traefik) or `CELLCON_TLS_CERT` + `CELLCON_TLS_KEY` outside a trusted LAN.
- `android:usesCleartextTraffic="true"` is enabled so LAN testing over `http://` works; set it to `false` for release builds targeting HTTPS-only servers.
- Set `CELLCON_ALLOW_REGISTRATION=false` after creating your personal account(s).
- Keep the **Confirm remote SMS/calls** switch enabled on phones where you want explicit user approval before executing remote requests.
- Keep a safe backup of your **passphrase** — because the server is zero-knowledge, a forgotten passphrase cannot be reset or recovered by the server.
- See [docs/E2EE_PROTOCOL.md](docs/E2EE_PROTOCOL.md) for the full cryptographic specification.
