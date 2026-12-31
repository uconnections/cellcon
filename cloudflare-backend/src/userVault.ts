import { nowMs } from "./crypto";
import type { EncryptedEnvelope, ItemKind, SyncPushItem } from "./types";

interface StoredRow {
  item_id: string;
  kind: ItemKind;
  sync_seq: number;
  origin_device_id: string;
  client_timestamp: number;
  server_timestamp: number;
  deleted: number;
  key_version: number;
  envelope_json: string;
}

/**
 * Per-user physically isolated SQLite database hosted inside a Cloudflare Durable Object.
 *
 * Each account gets its own Durable Object instance keyed by `accountId`:
 * - Stores ONLY that user's E2EE ciphertext envelopes (`call`, `sms`, `contact`).
 * - Updates `next_sync_seq` ONCE per push batch to minimize metadata writes.
 * - Supports Hibernatable WebSockets for live multi-device sync notifications.
 */
export class UserVault implements DurableObject {
  private sql: SqlStorage;

  constructor(
    private ctx: DurableObjectState,
    _env: unknown,
  ) {
    this.sql = ctx.storage.sql;
    this.ensureSchema();
  }

  private ensureSchema(): void {
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS meta (
        key TEXT PRIMARY KEY,
        value INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS sync_items (
        item_id TEXT PRIMARY KEY,
        kind TEXT NOT NULL,
        sync_seq INTEGER NOT NULL,
        origin_device_id TEXT NOT NULL,
        client_timestamp INTEGER NOT NULL,
        server_timestamp INTEGER NOT NULL,
        deleted INTEGER NOT NULL DEFAULT 0,
        key_version INTEGER NOT NULL DEFAULT 1,
        envelope_json TEXT NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_sync_items_seq ON sync_items(sync_seq);
      CREATE INDEX IF NOT EXISTS idx_sync_items_kind_seq ON sync_items(kind, sync_seq);
    `);
  }

  private getNextSyncSeq(): number {
    const rows = this.sql.exec("SELECT value FROM meta WHERE key = 'next_sync_seq'").toArray();
    if (rows.length === 0) return 1;
    return Number(rows[0].value);
  }

  private setNextSyncSeq(value: number): void {
    this.sql.exec(
      "INSERT INTO meta (key, value) VALUES ('next_sync_seq', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
      value,
    );
  }

  private toApiItem(row: StoredRow) {
    return {
      itemId: row.item_id,
      kind: row.kind,
      syncSeq: Number(row.sync_seq),
      originDeviceId: row.origin_device_id,
      clientTimestamp: Number(row.client_timestamp),
      serverTimestamp: Number(row.server_timestamp),
      deleted: row.deleted === 1,
      keyVersion: Number(row.key_version),
      envelope: JSON.parse(row.envelope_json) as EncryptedEnvelope,
    };
  }

  async fetch(request: Request): Promise<Response> {
    const url = new URL(request.url);
    const path = url.pathname;
    const deviceId = request.headers.get("x-cellcon-device-id") ?? "";

    // WebSocket upgrade (Hibernation API — zero idle billing)
    if (path === "/ws" && request.headers.get("upgrade")?.toLowerCase() === "websocket") {
      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      this.ctx.acceptWebSocket(server, [deviceId]);
      const latestSeq = Math.max(0, this.getNextSyncSeq() - 1);
      server.send(JSON.stringify({ type: "connected", deviceId, latestSeq, time: nowMs() }));
      this.broadcastExcept(deviceId, { type: "device.presence", deviceId, online: true });
      return new Response(null, { status: 101, webSocket: client });
    }

    if (request.method === "POST" && path === "/push") {
      const body = (await request.json()) as { originDeviceId: string; items: SyncPushItem[] };
      const res = this.handleBatchPush(body.originDeviceId, body.items);
      return json(200, res);
    }

    if (request.method === "GET" && path === "/pull") {
      const since = Math.max(0, Number.parseInt(url.searchParams.get("since") ?? "0", 10) || 0);
      const limit = Math.min(500, Math.max(1, Number.parseInt(url.searchParams.get("limit") ?? "200", 10) || 200));
      const kind = url.searchParams.get("kind");
      return json(200, this.handlePull(since, limit, kind));
    }

    if (request.method === "GET" && path === "/stats") {
      return json(200, this.handleStats());
    }

    if (request.method === "GET" && path === "/online") {
      const online = new Set<string>();
      for (const ws of this.ctx.getWebSockets()) {
        for (const tag of this.ctx.getTags(ws)) {
          if (tag) online.add(tag);
        }
      }
      return json(200, { onlineDeviceIds: [...online] });
    }

    if (request.method === "POST" && path === "/kick") {
      const body = (await request.json()) as { deviceId: string };
      for (const ws of this.ctx.getWebSockets(body.deviceId)) {
        try {
          ws.send(JSON.stringify({ type: "device.revoked", deviceId: body.deviceId }));
          ws.close(4001, "Device revoked");
        } catch {
          // ignore already-closed socket
        }
      }
      this.broadcastExcept(body.deviceId, { type: "device.revoked", deviceId: body.deviceId });
      return json(200, { ok: true });
    }

    if (request.method === "DELETE" && path === "/wipe") {
      this.sql.exec("DELETE FROM sync_items");
      this.setNextSyncSeq(1);
      return json(200, { ok: true });
    }

    return json(404, { error: { code: "not_found", message: "Unknown vault route" } });
  }

  private handleBatchPush(originDeviceId: string, items: SyncPushItem[]) {
    const serverTs = nowMs();
    const accepted: Array<{ itemId: string; syncSeq: number }> = [];
    const skipped: Array<{ itemId: string; reason: string; serverTimestamp: number }> = [];
    const broadcastRecords: ReturnType<UserVault["toApiItem"]>[] = [];

    let nextSeq = this.getNextSyncSeq();
    const startSeq = nextSeq;

    for (const item of items) {
      const existingRows = this.sql
        .exec(
          "SELECT client_timestamp, origin_device_id, server_timestamp FROM sync_items WHERE item_id = ?",
          item.itemId,
        )
        .toArray();

      if (existingRows.length > 0) {
        const curTs = Number(existingRows[0].client_timestamp);
        const curDev = String(existingRows[0].origin_device_id);
        const isNewer =
          item.clientTimestamp > curTs ||
          (item.clientTimestamp === curTs && originDeviceId > curDev);
        if (!isNewer) {
          skipped.push({
            itemId: item.itemId,
            reason: "stale_write",
            serverTimestamp: Number(existingRows[0].server_timestamp),
          });
          continue;
        }
      }

      const seq = nextSeq++;
      const envJson = JSON.stringify(item.envelope);
      const deletedInt = item.deleted ? 1 : 0;

      this.sql.exec(
        `INSERT INTO sync_items (
          item_id, kind, sync_seq, origin_device_id, client_timestamp,
          server_timestamp, deleted, key_version, envelope_json
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(item_id) DO UPDATE SET
          kind = excluded.kind,
          sync_seq = excluded.sync_seq,
          origin_device_id = excluded.origin_device_id,
          client_timestamp = excluded.client_timestamp,
          server_timestamp = excluded.server_timestamp,
          deleted = excluded.deleted,
          key_version = excluded.key_version,
          envelope_json = excluded.envelope_json`,
        item.itemId,
        item.kind,
        seq,
        originDeviceId,
        item.clientTimestamp,
        serverTs,
        deletedInt,
        item.keyVersion,
        envJson,
      );

      accepted.push({ itemId: item.itemId, syncSeq: seq });
      broadcastRecords.push({
        itemId: item.itemId,
        kind: item.kind,
        syncSeq: seq,
        originDeviceId,
        clientTimestamp: item.clientTimestamp,
        serverTimestamp: serverTs,
        deleted: item.deleted,
        keyVersion: item.keyVersion,
        envelope: item.envelope,
      });
    }

    // Update sequence counter ONCE per batch instead of once per record!
    if (nextSeq !== startSeq) {
      this.setNextSyncSeq(nextSeq);
    }

    const latestSeq = Math.max(0, nextSeq - 1);
    if (broadcastRecords.length > 0) {
      this.broadcastExcept(originDeviceId, {
        type: "sync.items",
        items: broadcastRecords,
        latestSeq,
      });
    }

    return { accepted, skipped, latestSeq };
  }

  private handlePull(since: number, limit: number, kind: string | null) {
    const queryLimit = limit + 1;
    let rows: StoredRow[];
    if (kind === "call" || kind === "sms" || kind === "contact") {
      rows = this.sql
        .exec(
          `SELECT item_id, kind, sync_seq, origin_device_id, client_timestamp,
                  server_timestamp, deleted, key_version, envelope_json
           FROM sync_items WHERE sync_seq > ? AND kind = ? ORDER BY sync_seq ASC LIMIT ?`,
          since,
          kind,
          queryLimit,
        )
        .toArray() as unknown as StoredRow[];
    } else {
      rows = this.sql
        .exec(
          `SELECT item_id, kind, sync_seq, origin_device_id, client_timestamp,
                  server_timestamp, deleted, key_version, envelope_json
           FROM sync_items WHERE sync_seq > ? ORDER BY sync_seq ASC LIMIT ?`,
          since,
          queryLimit,
        )
        .toArray() as unknown as StoredRow[];
    }

    const hasMore = rows.length > limit;
    const sliced = rows.slice(0, limit).map((r) => this.toApiItem(r));
    const nextSeq = sliced.length > 0 ? sliced[sliced.length - 1].syncSeq : since;
    const latestSeq = Math.max(0, this.getNextSyncSeq() - 1);
    return { items: sliced, nextSeq, hasMore, latestSeq };
  }

  private handleStats() {
    const rows = this.sql
      .exec("SELECT kind, COUNT(*) AS cnt FROM sync_items WHERE deleted = 0 GROUP BY kind")
      .toArray();
    const counts: Record<string, number> = { call: 0, sms: 0, contact: 0 };
    for (const r of rows) {
      counts[String(r.kind)] = Number(r.cnt);
    }
    const lastTsRows = this.sql.exec("SELECT MAX(server_timestamp) AS last_ts FROM sync_items").toArray();
    const lastBackupAt =
      lastTsRows.length > 0 && lastTsRows[0].last_ts !== null ? Number(lastTsRows[0].last_ts) : null;
    return {
      calls: counts.call ?? 0,
      sms: counts.sms ?? 0,
      contacts: counts.contact ?? 0,
      total: (counts.call ?? 0) + (counts.sms ?? 0) + (counts.contact ?? 0),
      latestSeq: Math.max(0, this.getNextSyncSeq() - 1),
      lastBackupAt,
    };
  }

  private broadcastExcept(excludeDeviceId: string, payload: unknown): void {
    const text = JSON.stringify(payload);
    for (const ws of this.ctx.getWebSockets()) {
      const tags = this.ctx.getTags(ws);
      if (excludeDeviceId && tags.includes(excludeDeviceId)) continue;
      try {
        ws.send(text);
      } catch {
        // socket will be cleaned up on close
      }
    }
  }

  async webSocketMessage(ws: WebSocket, message: string | ArrayBuffer): Promise<void> {
    if (typeof message !== "string") return;
    try {
      const msg = JSON.parse(message) as { type?: string; since?: number };
      if (msg.type === "ping") {
        ws.send(JSON.stringify({ type: "pong", time: nowMs() }));
      } else if (msg.type === "sync.request" && typeof msg.since === "number" && msg.since >= 0) {
        const pull = this.handlePull(Math.floor(msg.since), 200, null);
        ws.send(JSON.stringify({ type: "sync.items", ...pull }));
      }
    } catch {
      ws.send(JSON.stringify({ type: "error", message: "Invalid JSON frame" }));
    }
  }

  async webSocketClose(ws: WebSocket): Promise<void> {
    const tags = this.ctx.getTags(ws);
    const devId = tags[0] ?? "";
    if (devId && this.ctx.getWebSockets(devId).length <= 1) {
      this.broadcastExcept(devId, { type: "device.presence", deviceId: devId, online: false });
    }
  }
}

function json(status: number, data: unknown): Response {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "Content-Type": "application/json; charset=utf-8" },
  });
}
