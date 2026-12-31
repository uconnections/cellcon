import { generateToken, hashAuthKey, newId, nowMs, sha256Hex, verifyAuthKey } from "./crypto";
import type { Env, SessionInfo } from "./types";
import { UserVault } from "./userVault";
import {
  ApiError,
  MAX_PUSH_BATCH,
  asRecord,
  requireB64,
  requireString,
  validateDevice,
  validateEnvelope,
  validateKdfParams,
  validateSyncItem,
  validateUsername,
} from "./validation";

export { UserVault };

const VERSION = "2.0.0";
const DEVICE_DELETE_RE = /^\/api\/v1\/devices\/([A-Za-z0-9:._-]+)$/;

function jsonResponse(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "X-Content-Type-Options": "nosniff",
      "Cache-Control": "no-store",
    },
  });
}

function getVaultStub(env: Env, accountId: string): DurableObjectStub {
  const id = env.USER_VAULT.idFromName(accountId);
  return env.USER_VAULT.get(id);
}

async function authenticate(request: Request, env: Env, allowQuery = false): Promise<SessionInfo> {
  const auth = request.headers.get("authorization") ?? "";
  let token = "";
  if (auth.toLowerCase().startsWith("bearer ")) {
    token = auth.slice(7).trim();
  } else if (allowQuery) {
    token = new URL(request.url).searchParams.get("token")?.trim() ?? "";
  }
  if (!token) {
    throw new ApiError(401, "unauthorized", "Missing Bearer access token");
  }
  const tokenHash = await sha256Hex(token);
  const ts = nowMs();

  const row = await env.DB.prepare(
    `SELECT s.session_id, s.account_id, s.device_id, s.expires_at,
            s.revoked_at AS session_revoked, d.revoked_at AS device_revoked,
            d.name AS device_name, a.username
     FROM sessions s
     JOIN devices d ON d.device_id = s.device_id
     JOIN accounts a ON a.account_id = s.account_id
     WHERE s.access_hash = ?`,
  )
    .bind(tokenHash)
    .first<Record<string, unknown>>();

  if (
    !row ||
    row.session_revoked !== null ||
    row.device_revoked !== null ||
    Number(row.expires_at) < ts
  ) {
    throw new ApiError(401, "unauthorized", "Invalid, expired, or revoked access token");
  }

  // Update last_seen_at opportunistically
  await env.DB.prepare("UPDATE devices SET last_seen_at = ? WHERE device_id = ?")
    .bind(ts, String(row.device_id))
    .run();

  return {
    sessionId: String(row.session_id),
    accountId: String(row.account_id),
    deviceId: String(row.device_id),
    username: String(row.username),
    deviceName: String(row.device_name),
  };
}

async function upsertDevice(
  env: Env,
  accountId: string,
  dev: { deviceId: string | null; name: string; platform: string },
): Promise<string> {
  const ts = nowMs();
  if (dev.deviceId) {
    const existing = await env.DB.prepare(
      "SELECT device_id FROM devices WHERE device_id = ? AND account_id = ?",
    )
      .bind(dev.deviceId, accountId)
      .first();
    if (existing) {
      await env.DB.prepare(
        "UPDATE devices SET name = ?, platform = ?, last_seen_at = ?, revoked_at = NULL WHERE device_id = ? AND account_id = ?",
      )
        .bind(dev.name, dev.platform, ts, dev.deviceId, accountId)
        .run();
      return dev.deviceId;
    }
  }
  const deviceId = dev.deviceId ?? newId("dev");
  await env.DB.prepare(
    "INSERT INTO devices (device_id, account_id, name, platform, created_at, last_seen_at) VALUES (?, ?, ?, ?, ?, ?)",
  )
    .bind(deviceId, accountId, dev.name, dev.platform, ts, ts)
    .run();
  return deviceId;
}

async function issueSession(env: Env, accountId: string, deviceId: string) {
  const accessToken = generateToken(32);
  const refreshToken = generateToken(40);
  const accessTtl = Number.parseInt(env.ACCESS_TTL_SEC ?? "3600", 10) || 3600;
  const refreshTtl = Number.parseInt(env.REFRESH_TTL_SEC ?? String(60 * 60 * 24 * 30), 10) || 2_592_000;
  const ts = nowMs();
  const expiresAt = ts + accessTtl * 1000;
  const refreshExpiresAt = ts + refreshTtl * 1000;
  const sessionId = newId("ses");

  await env.DB.prepare(
    `INSERT INTO sessions (
      session_id, account_id, device_id, access_hash, refresh_hash,
      expires_at, refresh_expires_at, created_at
    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)`,
  )
    .bind(
      sessionId,
      accountId,
      deviceId,
      await sha256Hex(accessToken),
      await sha256Hex(refreshToken),
      expiresAt,
      refreshExpiresAt,
      ts,
    )
    .run();

  return { accessToken, refreshToken, expiresAt };
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    const path = url.pathname;
    const method = request.method.toUpperCase();

    try {
      // WebSocket upgrade -> user's private UserVault Durable Object
      if (path === "/api/v1/ws" && request.headers.get("upgrade")?.toLowerCase() === "websocket") {
        const session = await authenticate(request, env, true);
        const stub = getVaultStub(env, session.accountId);
        const headers = new Headers(request.headers);
        headers.set("x-cellcon-device-id", session.deviceId);
        return stub.fetch(new Request("https://vault/ws", { headers }));
      }

      if (method === "GET" && (path === "/" || path === "/api/v1/health")) {
        return jsonResponse(200, {
          ok: true,
          service: "cellcon-cloudflare",
          architecture: "d1-auth+per-user-sqlite-do",
          version: VERSION,
          time: nowMs(),
        });
      }

      // ---- Auth ----
      if (method === "POST" && path === "/api/v1/auth/prelogin") {
        const body = asRecord(await request.json(), "body");
        const username = validateUsername(body.username);
        const acct = await env.DB.prepare(
          "SELECT username, auth_salt, kdf_salt, kdf_params_json, key_version FROM accounts WHERE username = ?",
        )
          .bind(username)
          .first<Record<string, unknown>>();
        if (!acct) {
          throw new ApiError(404, "account_not_found", "Account not found");
        }
        return jsonResponse(200, {
          username: String(acct.username),
          authSalt: String(acct.auth_salt),
          kdfSalt: String(acct.kdf_salt),
          kdfParams: JSON.parse(String(acct.kdf_params_json)),
          keyVersion: Number(acct.key_version),
        });
      }

      if (method === "POST" && path === "/api/v1/auth/register") {
        if ((env.ALLOW_REGISTRATION ?? "true").toLowerCase() === "false") {
          throw new ApiError(403, "registration_disabled", "Registration is disabled");
        }
        const body = asRecord(await request.json(), "body");
        const username = validateUsername(body.username);
        const authKey = requireB64(body.authKey, "authKey", { exactLen: 32 });
        requireB64(body.authSalt, "authSalt", { minLen: 16, maxLen: 64 });
        requireB64(body.kdfSalt, "kdfSalt", { minLen: 16, maxLen: 64 });
        const kdfParams = validateKdfParams(body.kdfParams);
        const wrappedAmk = validateEnvelope(body.wrappedAmk, "wrappedAmk");
        const dev = validateDevice(body.device);

        const existing = await env.DB.prepare("SELECT account_id FROM accounts WHERE username = ?")
          .bind(username)
          .first();
        if (existing) {
          throw new ApiError(409, "username_taken", "Username is already registered");
        }

        const accountId = newId("acc");
        const authHash = await hashAuthKey(authKey);
        const ts = nowMs();

        await env.DB.prepare(
          `INSERT INTO accounts (
            account_id, username, auth_hash, auth_salt, kdf_salt,
            kdf_params_json, wrapped_amk_json, key_version, created_at
          ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`,
        )
          .bind(
            accountId,
            username,
            authHash,
            body.authSalt,
            body.kdfSalt,
            JSON.stringify(kdfParams),
            JSON.stringify(wrappedAmk),
            wrappedAmk.keyVersion,
            ts,
          )
          .run();

        const deviceId = await upsertDevice(env, accountId, dev);
        const session = await issueSession(env, accountId, deviceId);

        return jsonResponse(201, {
          accountId,
          username,
          deviceId,
          ...session,
          authSalt: body.authSalt,
          kdfSalt: body.kdfSalt,
          kdfParams,
          wrappedAmk,
          keyVersion: wrappedAmk.keyVersion,
        });
      }

      if (method === "POST" && path === "/api/v1/auth/login") {
        const body = asRecord(await request.json(), "body");
        const username = validateUsername(body.username);
        const authKey = requireB64(body.authKey, "authKey", { exactLen: 32 });
        const dev = validateDevice(body.device);

        const acct = await env.DB.prepare("SELECT * FROM accounts WHERE username = ?")
          .bind(username)
          .first<Record<string, unknown>>();
        if (!acct) {
          throw new ApiError(401, "invalid_credentials", "Invalid username or passphrase");
        }
        const ok = await verifyAuthKey(authKey, String(acct.auth_hash));
        if (!ok) {
          throw new ApiError(401, "invalid_credentials", "Invalid username or passphrase");
        }

        const accountId = String(acct.account_id);
        const deviceId = await upsertDevice(env, accountId, dev);
        const session = await issueSession(env, accountId, deviceId);

        return jsonResponse(200, {
          accountId,
          username: String(acct.username),
          deviceId,
          ...session,
          authSalt: String(acct.auth_salt),
          kdfSalt: String(acct.kdf_salt),
          kdfParams: JSON.parse(String(acct.kdf_params_json)),
          wrappedAmk: JSON.parse(String(acct.wrapped_amk_json)),
          keyVersion: Number(acct.key_version),
        });
      }

      if (method === "POST" && path === "/api/v1/auth/refresh") {
        const body = asRecord(await request.json(), "body");
        const oldRefresh = requireString(body, "refreshToken", 20, 256);
        const oldHash = await sha256Hex(oldRefresh);
        const ts = nowMs();

        const row = await env.DB.prepare(
          `SELECT s.session_id, s.account_id, s.device_id, s.refresh_expires_at,
                  s.revoked_at AS session_revoked, d.revoked_at AS device_revoked
           FROM sessions s
           JOIN devices d ON d.device_id = s.device_id
           WHERE s.refresh_hash = ?`,
        )
          .bind(oldHash)
          .first<Record<string, unknown>>();

        if (
          !row ||
          row.session_revoked !== null ||
          row.device_revoked !== null ||
          Number(row.refresh_expires_at) < ts
        ) {
          throw new ApiError(401, "invalid_refresh_token", "Refresh token is invalid or revoked");
        }

        const newAccess = generateToken(32);
        const newRefresh = generateToken(40);
        const accessTtl = Number.parseInt(env.ACCESS_TTL_SEC ?? "3600", 10) || 3600;
        const refreshTtl = Number.parseInt(env.REFRESH_TTL_SEC ?? String(60 * 60 * 24 * 30), 10) || 2_592_000;
        const expiresAt = ts + accessTtl * 1000;
        const refreshExpiresAt = ts + refreshTtl * 1000;

        await env.DB.prepare(
          "UPDATE sessions SET access_hash = ?, refresh_hash = ?, expires_at = ?, refresh_expires_at = ? WHERE session_id = ?",
        )
          .bind(
            await sha256Hex(newAccess),
            await sha256Hex(newRefresh),
            expiresAt,
            refreshExpiresAt,
            String(row.session_id),
          )
          .run();

        return jsonResponse(200, {
          accessToken: newAccess,
          refreshToken: newRefresh,
          expiresAt,
          deviceId: String(row.device_id),
        });
      }

      if (method === "POST" && path === "/api/v1/auth/logout") {
        const session = await authenticate(request, env);
        await env.DB.prepare("UPDATE sessions SET revoked_at = ? WHERE session_id = ?")
          .bind(nowMs(), session.sessionId)
          .run();
        return jsonResponse(200, { ok: true });
      }

      // ---- Devices ----
      if (method === "GET" && path === "/api/v1/devices") {
        const session = await authenticate(request, env);
        const { results } = await env.DB.prepare(
          "SELECT device_id, name, platform, created_at, last_seen_at, revoked_at FROM devices WHERE account_id = ? ORDER BY created_at ASC",
        )
          .bind(session.accountId)
          .all<Record<string, unknown>>();

        const stub = getVaultStub(env, session.accountId);
        const onlineRes = await stub.fetch("https://vault/online");
        const { onlineDeviceIds } = (await onlineRes.json()) as { onlineDeviceIds: string[] };
        const onlineSet = new Set(onlineDeviceIds);

        const devices = (results ?? []).map((d) => ({
          deviceId: String(d.device_id),
          name: String(d.name),
          platform: String(d.platform),
          createdAt: Number(d.created_at),
          lastSeenAt: Number(d.last_seen_at),
          revokedAt: d.revoked_at !== null ? Number(d.revoked_at) : null,
          online: onlineSet.has(String(d.device_id)),
          isCurrent: String(d.device_id) === session.deviceId,
        }));
        return jsonResponse(200, { devices });
      }

      const devMatch = DEVICE_DELETE_RE.exec(path);
      if (method === "DELETE" && devMatch) {
        const session = await authenticate(request, env);
        const targetId = devMatch[1];
        const ts = nowMs();
        const upd = await env.DB.prepare(
          "UPDATE devices SET revoked_at = ? WHERE account_id = ? AND device_id = ?",
        )
          .bind(ts, session.accountId, targetId)
          .run();
        if ((upd.meta?.changes ?? 0) === 0) {
          throw new ApiError(404, "device_not_found", "Device not found");
        }
        await env.DB.prepare(
          "UPDATE sessions SET revoked_at = ? WHERE account_id = ? AND device_id = ? AND revoked_at IS NULL",
        )
          .bind(ts, session.accountId, targetId)
          .run();
        const stub = getVaultStub(env, session.accountId);
        await stub.fetch("https://vault/kick", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ deviceId: targetId }),
        });
        return jsonResponse(200, { ok: true, deviceId: targetId });
      }

      // ---- Per-User Private SQLite Vault (Sync Push / Pull / Stats / Wipe) ----
      if (method === "POST" && path === "/api/v1/sync/push") {
        const session = await authenticate(request, env);
        const body = asRecord(await request.json(), "body");
        if (!Array.isArray(body.items)) {
          throw new ApiError(400, "invalid_request", "items must be an array");
        }
        if (body.items.length > MAX_PUSH_BATCH) {
          throw new ApiError(400, "invalid_request", `Batch exceeds max ${MAX_PUSH_BATCH} items`);
        }
        const validated = body.items.map(validateSyncItem);
        const stub = getVaultStub(env, session.accountId);
        return stub.fetch("https://vault/push", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ originDeviceId: session.deviceId, items: validated }),
        });
      }

      if (method === "GET" && path === "/api/v1/sync/pull") {
        const session = await authenticate(request, env);
        const since = url.searchParams.get("since") ?? "0";
        const limit = url.searchParams.get("limit") ?? "200";
        const kind = url.searchParams.get("kind");
        const q = new URLSearchParams({ since, limit });
        if (kind) q.set("kind", kind);
        const stub = getVaultStub(env, session.accountId);
        return stub.fetch(`https://vault/pull?${q.toString()}`);
      }

      if (method === "GET" && path === "/api/v1/vault/stats") {
        const session = await authenticate(request, env);
        const stub = getVaultStub(env, session.accountId);
        return stub.fetch("https://vault/stats");
      }

      if (method === "DELETE" && path === "/api/v1/vault") {
        const session = await authenticate(request, env);
        const stub = getVaultStub(env, session.accountId);
        return stub.fetch("https://vault/wipe", { method: "DELETE" });
      }

      throw new ApiError(404, "not_found", `No route for ${method} ${path}`);
    } catch (err) {
      if (err instanceof ApiError) {
        return jsonResponse(err.status, { error: { code: err.code, message: err.message } });
      }
      if (err instanceof SyntaxError) {
        return jsonResponse(400, { error: { code: "invalid_json", message: "Request body must be valid JSON" } });
      }
      console.error("Unhandled worker error:", err);
      return jsonResponse(500, { error: { code: "internal_error", message: "Internal server error" } });
    }
  },
};
