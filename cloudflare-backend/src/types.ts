export interface Env {
  DB: D1Database;
  USER_VAULT: DurableObjectNamespace;
  ALLOW_REGISTRATION?: string;
  ACCESS_TTL_SEC?: string;
  REFRESH_TTL_SEC?: string;
}

export interface EncryptedEnvelope {
  ciphertext: string;
  nonce: string;
  tag: string;
  keyVersion: number;
}

export type ItemKind = "call" | "sms" | "contact";

export interface SyncPushItem {
  itemId: string;
  kind: ItemKind;
  clientTimestamp: number;
  deleted: boolean;
  keyVersion: number;
  envelope: EncryptedEnvelope;
}

export interface SessionInfo {
  sessionId: string;
  accountId: string;
  deviceId: string;
  username: string;
  deviceName: string;
}

export interface KdfParams {
  alg: "PBKDF2-HMAC-SHA256";
  iterations: number;
  hashLen: number;
}
