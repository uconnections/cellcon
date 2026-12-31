import { fromBase64Strict } from "./crypto";
import type { EncryptedEnvelope, ItemKind, KdfParams, SyncPushItem } from "./types";

const USERNAME_RE = /^[a-z0-9][a-z0-9._-]{2,31}$/;
const ITEM_ID_RE = /^[A-Za-z0-9:._-]{4,160}$/;
const ALLOWED_KINDS = new Set<string>(["call", "sms", "contact"]);
const ALLOWED_PLATFORMS = new Set<string>(["android", "ios", "desktop", "web", "cli"]);

export const MAX_PUSH_BATCH = 500;
const MAX_CIPHERTEXT_BYTES = 256 * 1024;

export class ApiError extends Error {
  constructor(
    public status: number,
    public code: string,
    message: string,
  ) {
    super(message);
  }
}

export function asRecord(value: unknown, name: string): Record<string, unknown> {
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    throw new ApiError(400, "invalid_request", `${name} must be an object`);
  }
  return value as Record<string, unknown>;
}

export function requireString(obj: Record<string, unknown>, key: string, min = 1, max = 256): string {
  const v = obj[key];
  if (typeof v !== "string" || v.length < min || v.length > max) {
    throw new ApiError(400, "invalid_request", `${key} must be a string (${min}-${max} chars)`);
  }
  return v;
}

export function requireInt(obj: Record<string, unknown>, key: string, min = 0, max = 9_999_999_999_999): number {
  const v = obj[key];
  if (typeof v !== "number" || !Number.isInteger(v) || v < min || v > max) {
    throw new ApiError(400, "invalid_request", `${key} must be an integer between ${min} and ${max}`);
  }
  return v;
}

export function requireB64(
  value: unknown,
  name: string,
  opts: { exactLen?: number; minLen?: number; maxLen?: number } = {},
): Uint8Array {
  if (typeof value !== "string" || value.length === 0) {
    throw new ApiError(400, "invalid_request", `${name} must be a non-empty base64 string`);
  }
  const bytes = fromBase64Strict(value);
  if (!bytes) {
    throw new ApiError(400, "invalid_request", `${name} is not valid base64`);
  }
  if (opts.exactLen !== undefined && bytes.length !== opts.exactLen) {
    throw new ApiError(400, "invalid_request", `${name} must be exactly ${opts.exactLen} bytes`);
  }
  if (opts.minLen !== undefined && bytes.length < opts.minLen) {
    throw new ApiError(400, "invalid_request", `${name} must be at least ${opts.minLen} bytes`);
  }
  if (opts.maxLen !== undefined && bytes.length > opts.maxLen) {
    throw new ApiError(400, "invalid_request", `${name} exceeds max length ${opts.maxLen} bytes`);
  }
  return bytes;
}

export function validateUsername(raw: unknown): string {
  if (typeof raw !== "string") {
    throw new ApiError(400, "invalid_request", "username must be a string");
  }
  const uname = raw.trim().toLowerCase();
  if (!USERNAME_RE.test(uname)) {
    throw new ApiError(400, "invalid_request", "username must be 3-32 chars (a-z, 0-9, ., _, -)");
  }
  return uname;
}

export function validateKdfParams(raw: unknown): KdfParams {
  const obj = asRecord(raw, "kdfParams");
  if (obj.alg !== "PBKDF2-HMAC-SHA256") {
    throw new ApiError(400, "invalid_request", "kdfParams.alg must be PBKDF2-HMAC-SHA256");
  }
  const iterations = requireInt(obj, "iterations", 10_000, 2_000_000);
  const hashLen = requireInt(obj, "hashLen", 32, 64);
  return { alg: "PBKDF2-HMAC-SHA256", iterations, hashLen };
}

export function validateEnvelope(raw: unknown, name = "envelope"): EncryptedEnvelope {
  const obj = asRecord(raw, name);
  requireB64(obj.ciphertext, `${name}.ciphertext`, { minLen: 0, maxLen: MAX_CIPHERTEXT_BYTES });
  requireB64(obj.nonce, `${name}.nonce`, { exactLen: 12 });
  requireB64(obj.tag, `${name}.tag`, { exactLen: 16 });
  const keyVersion = obj.keyVersion === undefined ? 1 : requireInt(obj, "keyVersion", 1, 1000);
  return {
    ciphertext: obj.ciphertext as string,
    nonce: obj.nonce as string,
    tag: obj.tag as string,
    keyVersion,
  };
}

export function validateDevice(raw: unknown): { deviceId: string | null; name: string; platform: string } {
  const obj = asRecord(raw, "device");
  const name = requireString(obj, "name", 1, 80).trim();
  const platform = typeof obj.platform === "string" ? obj.platform.trim().toLowerCase() : "android";
  if (!ALLOWED_PLATFORMS.has(platform)) {
    throw new ApiError(400, "invalid_request", `Unsupported platform: ${platform}`);
  }
  let deviceId: string | null = null;
  if (obj.deviceId !== undefined && obj.deviceId !== null && obj.deviceId !== "") {
    if (typeof obj.deviceId !== "string" || !ITEM_ID_RE.test(obj.deviceId)) {
      throw new ApiError(400, "invalid_request", "device.deviceId is invalid");
    }
    deviceId = obj.deviceId;
  }
  return { deviceId, name, platform };
}

export function validateSyncItem(raw: unknown): SyncPushItem {
  const obj = asRecord(raw, "item");
  const itemId = requireString(obj, "itemId", 4, 160);
  if (!ITEM_ID_RE.test(itemId)) {
    throw new ApiError(400, "invalid_request", "item.itemId has invalid characters");
  }
  const kind = requireString(obj, "kind", 2, 16);
  if (!ALLOWED_KINDS.has(kind)) {
    throw new ApiError(400, "invalid_request", "item.kind must be call, sms, or contact");
  }
  const clientTimestamp = requireInt(obj, "clientTimestamp", 0, 9_999_999_999_999);
  const deleted = Boolean(obj.deleted ?? false);
  const envelope = validateEnvelope(obj.envelope, "item.envelope");
  const keyVersion = obj.keyVersion === undefined ? envelope.keyVersion : requireInt(obj, "keyVersion", 1, 1000);
  return {
    itemId,
    kind: kind as ItemKind,
    clientTimestamp,
    deleted,
    keyVersion,
    envelope,
  };
}
