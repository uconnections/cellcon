# CellCon Privacy Policy

**Effective date:** December 31, 2026  
**Package:** `com.uconnection.cellcon`  
**Contact:** `anuniversalconnection@gmail.com`  
**Source code:** https://github.com/uconnections/cellcon

## 1. What CellCon Does

CellCon is an open-source, **strictly read-only** Android backup application that backs up your **Call Logs**, **SMS Logs**, and **Contacts** to your private, end-to-end encrypted vault database so you can keep and sync them across your own devices.

CellCon **cannot** send SMS, receive live SMS broadcasts, make phone calls, read phone state, or modify your contacts.

## 2. Permissions Used

| Permission | Purpose |
|---|---|
| `READ_CALL_LOG` | Read-only access to copy call log entries into your encrypted backup |
| `READ_SMS` | Read-only access to copy SMS message logs into your encrypted backup |
| `READ_CONTACTS` | Read-only access to copy contact names, numbers, emails, organization, and notes into your encrypted backup |
| `INTERNET` / `ACCESS_NETWORK_STATE` | Upload encrypted backup batches and sync across your paired devices over HTTPS/WSS only |

## 3. End-to-End Encryption & Data Handling

- All call logs, SMS logs, and contacts are encrypted **on your device** with **AES-256-GCM** using a key derived from your passphrase before leaving your phone.
- Your passphrase never leaves your device.
- The backend (`cellcon-api.uconnections.workers.dev`) stores each account's encrypted records in a physically isolated per-user SQLite database (Cloudflare Durable Object).
- CellCon does **not** display ads, use third-party analytics/trackers, or sell/share any user data.

## 4. Data Deletion

You can revoke paired devices, sign out and wipe local device data, or delete all encrypted records inside your cloud vault at any time (`DELETE /api/v1/vault`).
