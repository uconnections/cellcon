# CellCon v2 — Real-Time Read-Only E2EE Backup for Call Logs, SMS & Contacts

**CellCon** is a strictly **read-only, real-time, end-to-end encrypted (E2EE) backup app** for Android that backs up the 3 things standard phone backups usually miss:

1. **Call Logs**
2. **SMS Logs**
3. **Contacts** (names, numbers, emails, organization, notes)

CellCon is **not** a messaging client — it never requests `SEND_SMS`, `CALL_PHONE`, `RECEIVE_SMS`, or `WRITE_CONTACTS`.

## Live Backend (Cloudflare)

- **Endpoint (hardcoded into the Android APK via `BuildConfig.API_BASE_URL`):** `https://cellcon-api.uconnections.workers.dev`
- **Architecture (`cloudflare-backend/`):**
  - **Cloudflare Workers** (TypeScript, zero runtime npm dependencies)
  - **Cloudflare D1 (`cellcon-auth`)**: holds *only* accounts (WebCrypto PBKDF2-rehashed `authKey`, wrapped AMK), paired devices, and SHA-256-hashed rotating session tokens.
  - **Per-User SQLite Durable Object (`UserVault`)**: every account gets its own **physically isolated private SQLite database** keyed by `accountId` storing only AES-256-GCM ciphertext envelopes (`call`, `sms`, `contact`), plus Hibernatable WebSockets for instant multi-device sync notifications.
  - **Batched metadata write efficiency**: `next_sync_seq` is updated **once per push batch** instead of once per record.

## How Real-Time Backup Works on Android

1. **First launch:** Asks for strictly read-only permissions (**Call Logs**, **SMS Logs**, **Contacts**, **Phone State** for call-end detection).
2. **Account setup:** Set your **username + passphrase** (zero server URL prompt — connects straight to the hardcoded HTTPS Cloudflare backend).
3. **Done — continuous incremental backup:**
   - Android `ContentObserver`s watch Call Logs, SMS Logs, and Contacts, and `CallStateReceiver` triggers on `PHONE_STATE -> IDLE` (call end).
   - Changes within a short **12-second debounce window (30-second max wait)** are coalesced together (calls + SMS + contacts), encrypted client-side with **AES-256-GCM** (per-user AMK, AAD-bound to `accountId|kind|itemId|keyVersion`), and uploaded in **one single HTTPS batch** to minimize mobile radio wake-ups, data usage, and Worker requests.
   - Sign in on a second device with the same username & passphrase to unlock and sync the same private vault.
4. **Export / Import:**
   - **Contacts:** standard vCard 3.0 **`.vcf`**
   - **Calls, SMS & Contacts:** structured **`.json`**

## Repository Layout

```text
cellcon/
├── cloudflare-backend/   # Primary Cloudflare Worker + D1 auth + per-user SQLite UserVault DO
│   ├── schema.sql
│   ├── wrangler.toml
│   └── src/
├── android/              # Read-only Kotlin / Jetpack Compose Android app (v2.0.0)
├── docs/E2EE_PROTOCOL.md # Key hierarchy, AAD bindings, and E2EE wire format
└── server/               # Optional legacy self-hosted Python sync server (SQLite WAL)
```

## Deploy Cloudflare Backend

```bash
cd cloudflare-backend
wrangler d1 execute cellcon-auth --remote --file=schema.sql
wrangler deploy
```

## Security Notes

- Permissions requested by v2.1 APK: `INTERNET`, `ACCESS_NETWORK_STATE`, `READ_CALL_LOG`, `READ_SMS`, `READ_CONTACTS` (zero exported receivers, zero `READ_PHONE_STATE`, zero `SEND_SMS`, zero `CALL_PHONE`).
- `network_security_config.xml` enforces HTTPS/WSS only (system CAs only).
- See [PRIVACY_POLICY.md](PRIVACY_POLICY.md) for full data-handling and deletion details.
- Passphrase never leaves your device. Because encryption is zero-knowledge, a lost passphrase cannot be reset by the server.
- Release APKs are built and signed with `uconnectorigins` via GitHub Actions Secrets (`CELLCON_KEYSTORE_B64`, `CELLCON_KEYSTORE_PASSWORD`, `CELLCON_KEY_ALIAS`, `CELLCON_KEY_PASSWORD`) on every `v*` tag push.
