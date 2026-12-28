const ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"; // 32 chars (no I, L, O, U), divides 256 evenly
const CODE_GENERATION_ATTEMPTS = 5;
const SESSION_ID_RE = /^[a-zA-Z0-9_-]{6,64}$/;
const CONTROL_CHAR_RE = /[\x00-\x1f\x7f]/;
const TOMBSTONE_GRACE_MS = 10 * 60_000; // keep expired marker briefly for 410 Gone responses
const CLEANUP_BATCH_MS = 6 * 60 * 60_000; // batch invite cleanup into ~6h alarm boundaries
const SECONDS_PER_DAY = 86_400;
const MAX_SAVED_TTL_SECONDS = 30 * SECONDS_PER_DAY;
const MAX_SESSION_TTL_SECONDS = SECONDS_PER_DAY;
const DEFAULT_LEASE_SECONDS = 180;
const MAX_ICON_BYTES = 256 * 1024;
const ICON_PNG_SIG = [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a];
const ICON_JPEG_SIG = [0xff, 0xd8, 0xff];

export function generateCode() {
  const bytes = new Uint8Array(8);
  crypto.getRandomValues(bytes);
  let out = "";
  for (let i = 0; i < 8; i++) {
    if (i === 4) out += "-";
    out += ALPHABET[bytes[i] & 31];
  }
  return out;
}

export function generateToken(byteLen = 24) {
  const bytes = new Uint8Array(byteLen);
  crypto.getRandomValues(bytes);
  let binary = "";
  for (const b of bytes) binary += String.fromCharCode(b);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export async function sha256Hex(value) {
  const data = typeof value === "string" ? new TextEncoder().encode(value) : value;
  const digest = await crypto.subtle.digest("SHA-256", data);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

export function timingSafeEqualHex(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) {
    return false;
  }
  let diff = 0;
  for (let i = 0; i < a.length; i++) {
    diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  }
  return diff === 0;
}

export function normalizeCode(raw) {
  if (!raw || typeof raw !== "string") return null;
  const cleaned = raw
    .trim()
    .replace(/[-\s]/g, "")
    .toUpperCase()
    .replace(/O/g, "0")
    .replace(/[IL]/g, "1");
  if (!/^[0-9A-TV-Z]{8}$/.test(cleaned)) return null;
  return `${cleaned.slice(0, 4)}-${cleaned.slice(4)}`;
}

export function shardNameForCode(code) {
  return `shard:${code[0]}`;
}

export function legacyShardNameForCode(code) {
  return `shard:${code.slice(0, 2)}`;
}

function corsHeaders(env) {
  return {
    "Access-Control-Allow-Origin": env.ALLOWED_ORIGINS || "*",
    "Access-Control-Allow-Methods": "GET, POST, PUT, DELETE, OPTIONS",
    "Access-Control-Allow-Headers": "Content-Type, Authorization, X-Request-Id",
    "Content-Type": "application/json; charset=utf-8",
    "X-Content-Type-Options": "nosniff",
    "X-E4all-Service": "invite-code-only",
    "Cache-Control": "no-store",
  };
}

function json(data, status, env, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { ...corsHeaders(env), ...extraHeaders },
  });
}

function validateInvitePayload(invite, maxLen) {
  if (typeof invite !== "string") return false;
  const trimmed = invite.trim();
  if (!trimmed.startsWith("v1_")) return false;
  if (trimmed.length < 10 || trimmed.length > maxLen) return false;
  if (CONTROL_CHAR_RE.test(trimmed)) return false;
  if (/\s/.test(trimmed)) return false;
  return true;
}

function validateSessionId(sessionId) {
  return typeof sessionId === "string" && SESSION_ID_RE.test(sessionId);
}

function clampInt(value, min, max, fallback) {
  const n = Number(value);
  if (!Number.isFinite(n)) return fallback;
  return Math.min(max, Math.max(min, Math.floor(n)));
}

export function sanitizeMetadata(input) {
  const src = input && typeof input === "object" ? input : {};
  let motd = typeof src.motd === "string" ? src.motd : "";
  motd = motd.replace(/\r\n?/g, "\n").replace(/[\x00-\x09\x0b-\x1f\x7f]/g, "").slice(0, 256);
  let protocolVersion = typeof src.protocolVersion === "string" ? src.protocolVersion : "";
  protocolVersion = protocolVersion.replace(new RegExp(CONTROL_CHAR_RE.source, "g"), "").trim().slice(0, 64);
  return {
    motd,
    protocolVersion,
    passwordRequired: Boolean(src.passwordRequired),
  };
}

function metadataJson(input) {
  return JSON.stringify(sanitizeMetadata(input));
}

function parseMetadata(raw) {
  let obj = {};
  if (typeof raw === "string" && raw.length > 0) {
    try {
      obj = JSON.parse(raw);
    } catch {
      obj = {};
    }
  }
  return sanitizeMetadata(obj);
}

function publicMetadata(row) {
  const meta = parseMetadata(row.metadata_json);
  return {
    ...meta,
    hasIcon: Boolean(row.icon_version),
    iconVersion: row.icon_version || null,
  };
}

function detectIconMime(bytes) {
  if (!bytes || bytes.length < 8) return null;
  let png = true;
  for (let i = 0; i < ICON_PNG_SIG.length; i++) {
    if (bytes[i] !== ICON_PNG_SIG[i]) {
      png = false;
      break;
    }
  }
  if (png) return "image/png";
  if (bytes.length >= 3 && bytes[0] === ICON_JPEG_SIG[0] && bytes[1] === ICON_JPEG_SIG[1] && bytes[2] === ICON_JPEG_SIG[2]) {
    return "image/jpeg";
  }
  return null;
}

function isActiveRow(row, now) {
  if (!row || typeof row.invite !== "string" || row.invite.length === 0) return false;
  if (row.lease_expires_at != null && Number(row.lease_expires_at) <= now) return false;
  return true;
}

function bearerToken(request) {
  const auth = request.headers.get("Authorization") || "";
  return auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
}

function iconResponse(bytes, mime, env) {
  return new Response(bytes, {
    status: 200,
    headers: {
      "Content-Type": mime,
      "Content-Length": String(bytes.byteLength),
      "Access-Control-Allow-Origin": env.ALLOWED_ORIGINS || "*",
      "X-Content-Type-Options": "nosniff",
      "Cache-Control": "public, max-age=300",
    },
  });
}

export class InviteStore {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
    this.sql = ctx.storage.sql;
    this.rateLimits = new Map();
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS invites (
        code TEXT PRIMARY KEY,
        invite TEXT NOT NULL DEFAULT '',
        session_id TEXT,
        delete_token_hash TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        expires_at INTEGER NOT NULL,
        mode TEXT NOT NULL DEFAULT 'session',
        metadata_json TEXT NOT NULL DEFAULT '{}',
        lease_expires_at INTEGER,
        icon_version TEXT,
        icon_mime TEXT,
        request_id TEXT
      );
      CREATE TABLE IF NOT EXISTS invite_icons (
        code TEXT PRIMARY KEY,
        mime TEXT NOT NULL,
        data BLOB NOT NULL,
        sha256 TEXT NOT NULL,
        updated_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS saved_code_quota (
        code TEXT PRIMARY KEY,
        expires_at INTEGER NOT NULL
      );
    `);
    // Additive migration for databases created by the original service.
    for (const stmt of [
      "ALTER TABLE invites ADD COLUMN mode TEXT NOT NULL DEFAULT 'session'",
      "ALTER TABLE invites ADD COLUMN metadata_json TEXT NOT NULL DEFAULT '{}'",
      "ALTER TABLE invites ADD COLUMN lease_expires_at INTEGER",
      "ALTER TABLE invites ADD COLUMN icon_version TEXT",
      "ALTER TABLE invites ADD COLUMN icon_mime TEXT",
      "ALTER TABLE invites ADD COLUMN request_id TEXT",
    ]) {
      try {
        this.sql.exec(stmt);
      } catch {
      }
    }
  }

  async scheduleCleanupAlarm(targetMs) {
    if (!this.ctx?.storage?.setAlarm) return;
    try {
      const existing = await this.ctx.storage.getAlarm();
      if (existing == null || existing > targetMs) {
        await this.ctx.storage.setAlarm(targetMs);
      }
    } catch {
    }
  }

  async scheduleInviteCleanupAlarm(targetMs) {
    const boundary = Math.ceil(targetMs / CLEANUP_BATCH_MS) * CLEANUP_BATCH_MS;
    await this.scheduleCleanupAlarm(boundary);
  }

  cleanup(now) {
    this.sql.exec("DELETE FROM invites WHERE expires_at <= ?", now - TOMBSTONE_GRACE_MS);
    this.sql.exec("DELETE FROM invite_icons WHERE code NOT IN (SELECT code FROM invites)");
    this.sql.exec("DELETE FROM saved_code_quota WHERE expires_at <= ?", now);
  }

  async alarm() {
    const now = Date.now();
    this.cleanup(now);
    let nextAlarm = null;

    const inviteRows = this.sql
      .exec("SELECT MIN(expires_at) AS next_exp FROM invites")
      .toArray();
    const nextInviteExp = inviteRows[0]?.next_exp;
    if (nextInviteExp != null) {
      const boundary = Math.ceil((Number(nextInviteExp) + TOMBSTONE_GRACE_MS + 1000) / CLEANUP_BATCH_MS) * CLEANUP_BATCH_MS;
      nextAlarm = boundary;
    }

    const quotaRows = this.sql
      .exec("SELECT MIN(expires_at) AS next_exp FROM saved_code_quota")
      .toArray();
    const nextQuotaExp = quotaRows[0]?.next_exp;
    if (nextQuotaExp != null) {
      const quotaAlarm = Number(nextQuotaExp);
      if (nextAlarm == null || quotaAlarm < nextAlarm) {
        nextAlarm = quotaAlarm;
      }
    }

    if (nextAlarm != null && this.ctx?.storage?.setAlarm) {
      try {
        await this.ctx.storage.setAlarm(nextAlarm);
      } catch {
      }
    }
  }

  checkRateLimit(bucket, limit, now) {
    const windowMs = 60_000;
    if (this.rateLimits.size > 1000) {
      for (const [key, entry] of this.rateLimits) {
        if (entry.resetAt <= now) this.rateLimits.delete(key);
      }
    }
    const entry = this.rateLimits.get(bucket);
    if (!entry || entry.resetAt <= now) {
      this.rateLimits.set(bucket, { count: 1, resetAt: now + windowMs });
      return { allowed: true, retryAfterSec: 0 };
    }
    if (entry.count >= limit) {
      const retryAfterSec = Math.max(1, Math.ceil((entry.resetAt - now) / 1000));
      return { allowed: false, retryAfterSec };
    }
    entry.count += 1;
    return { allowed: true, retryAfterSec: 0 };
  }

  async authorize(request, row) {
    const token = bearerToken(request);
    if (!token) return { ok: false, status: 401, error: "unauthorized", message: "Bearer owner token is required." };
    const providedHash = await sha256Hex(token);
    if (!timingSafeEqualHex(providedHash, row.delete_token_hash)) {
      return { ok: false, status: 403, error: "forbidden", message: "Invalid owner token." };
    }
    return { ok: true };
  }

  readRow(code) {
    return this.sql
      .exec(
        `SELECT invite, session_id, created_at, expires_at, mode, metadata_json, lease_expires_at,
                delete_token_hash, icon_version, icon_mime, request_id
         FROM invites WHERE code = ?`,
        code
      )
      .toArray()[0] || null;
  }

  activeResponse(code, row, now) {
    const active = isActiveRow(row, now);
    return {
      code,
      active,
      offline: !active,
      status: active ? "active" : "offline",
      invite: active ? row.invite : null,
      sessionId: active ? (row.session_id || null) : null,
      createdAt: Number(row.created_at),
      expiresAt: Number(row.expires_at),
      mode: row.mode || "session",
      metadata: publicMetadata(row),
      ...(active && row.lease_expires_at != null ? { leaseExpiresAt: Number(row.lease_expires_at) } : {}),
    };
  }

  async fetch(request) {
    const url = new URL(request.url);
    const now = Date.now();

    if (request.method === "POST" && url.pathname === "/internal/ratelimit") {
      let body;
      try {
        body = await request.json();
      } catch {
        return json({ allowed: false, retryAfterSec: 60 }, 400, this.env);
      }
      const bucket = typeof body?.bucket === "string" ? body.bucket : "default";
      const limit = Math.max(1, Number(body?.limit || 30));
      const result = this.checkRateLimit(bucket, limit, now);
      return json(result, result.allowed ? 200 : 429, this.env);
    }

    if (request.method === "POST" && url.pathname === "/internal/guard/create") {
      let body;
      try {
        body = await request.json();
      } catch {
        return json({ allowed: false, error: "invalid_json" }, 400, this.env);
      }
      const ipHash = typeof body?.clientIpHash === "string" ? body.clientIpHash : "";
      const bucket = typeof body?.bucket === "string" && body.bucket
        ? body.bucket
        : `create:${ipHash}`;
      const limit = Math.max(1, Number(body?.limit || 30));
      const rl = this.checkRateLimit(bucket, limit, now);
      if (!rl.allowed) {
        const retryAfterSec = rl.retryAfterSec;
        return json({
          error: "rate_limited",
          message: "Too many requests. Please wait before retrying.",
          retryAfterSec,
        }, 429, this.env, { "Retry-After": String(retryAfterSec) });
      }
      if (body?.mode === "saved") {
        const code = normalizeCode(body?.code);
        const expiresAt = Number(body?.expiresAt || 0);
        const max = Math.max(1, Number(body?.maxSaved || 3));
        if (!code || !Number.isFinite(expiresAt) || expiresAt <= now) {
          return json({ error: "invalid_saved_quota_payload" }, 400, this.env);
        }
        const rows = this.sql
          .exec(
            "SELECT COUNT(*) AS cnt FROM saved_code_quota WHERE expires_at > ? AND code != ?",
            now, code
          )
          .toArray();
        const active = Number(rows[0]?.cnt || 0);
        if (active >= max) {
          return json({
            error: "saved_code_limit_reached",
            message: `Maximum of ${max} saved codes reached. Reuse an existing code or use a session code.`,
            active,
            max,
            maxSavedCodes: max,
          }, 429, this.env);
        }
        const existingRows = this.sql
          .exec("SELECT expires_at FROM saved_code_quota WHERE code = ?", code)
          .toArray();
        const existingExpiresAt = existingRows[0]?.expires_at;
        if (existingExpiresAt != null && Number(existingExpiresAt) > now) {
          return json({ allowed: true, quotaRecorded: false, active: active + 1, max }, 200, this.env);
        }
        this.sql.exec(
          "INSERT OR REPLACE INTO saved_code_quota (code, expires_at) VALUES (?, ?)",
          code, expiresAt
        );
        await this.scheduleCleanupAlarm(expiresAt);
        return json({ allowed: true, quotaRecorded: true, active: active + 1, max }, 200, this.env);
      }
      return json({ allowed: true, quotaRecorded: false }, 200, this.env);
    }

    if (request.method === "POST" && url.pathname === "/internal/quota/saved/release") {
      let body;
      try {
        body = await request.json();
      } catch {
        return json({ released: false }, 400, this.env);
      }
      const code = normalizeCode(body?.code);
      if (code) {
        this.sql.exec("DELETE FROM saved_code_quota WHERE code = ?", code);
      }
      return json({ released: Boolean(code) }, 200, this.env);
    }

    if (request.method === "POST" && url.pathname === "/internal/quota/saved/check") {
      let body;
      try {
        body = await request.json();
      } catch {
        return json({ allowed: false, active: 0, max: 3 }, 400, this.env);
      }
      const max = Math.max(1, Number(body?.max || 3));
      const rows = this.sql
        .exec("SELECT COUNT(*) AS cnt FROM saved_code_quota WHERE expires_at > ?", now)
        .toArray();
      const active = Number(rows[0]?.cnt || 0);
      return json({ allowed: active < max, active, max }, active < max ? 200 : 429, this.env);
    }

    if (request.method === "POST" && url.pathname === "/internal/quota/saved/record") {
      let body;
      try {
        body = await request.json();
      } catch {
        return json({ error: "invalid_json" }, 400, this.env);
      }
      const code = normalizeCode(body?.code);
      const expiresAt = Number(body?.expiresAt || 0);
      if (code && expiresAt > now) {
        this.sql.exec(
          "INSERT OR REPLACE INTO saved_code_quota (code, expires_at) VALUES (?, ?)",
          code, expiresAt
        );
        await this.scheduleCleanupAlarm(expiresAt);
      }
      return json({ recorded: Boolean(code) }, 200, this.env);
    }

    if (request.method === "POST" && url.pathname === "/internal/codes") {
      let body;
      try {
        body = await request.json();
      } catch {
        return json({ error: "invalid_json" }, 400, this.env);
      }
      const code = normalizeCode(body?.code);
      if (!code) return json({ error: "invalid_code_format" }, 400, this.env);

      const invite = typeof body.invite === "string" ? body.invite.trim() : "";
      const maxInviteLen = Number(this.env.MAX_INVITE_LENGTH || 8192);
      if (!validateInvitePayload(invite, maxInviteLen)) {
        return json({ error: "invalid_invite_payload" }, 400, this.env);
      }
      let sessionId = null;
      if (body.sessionId != null && body.sessionId !== "") {
        if (!validateSessionId(body.sessionId)) return json({ error: "invalid_session_id" }, 400, this.env);
        sessionId = body.sessionId;
      }
      const deleteTokenHash = body.deleteTokenHash;
      if (typeof deleteTokenHash !== "string" || !/^[0-9a-f]{64}$/.test(deleteTokenHash)) {
        return json({ error: "invalid_delete_token_hash" }, 400, this.env);
      }
      let requestId = null;
      if (body.requestId != null) {
        if (
          typeof body.requestId !== "string" ||
          !body.requestId.trim() ||
          body.requestId.trim().length > 128 ||
          CONTROL_CHAR_RE.test(body.requestId)
        ) {
          return json({ error: "invalid_request_id" }, 400, this.env);
        }
        requestId = body.requestId.trim();
      }
      const ttlInput = Number(body.ttlSeconds);
      const defaultTtl = Number(this.env.DEFAULT_TTL_SECONDS || 3600);
      const maxSessionTtl = Number(this.env.MAX_TTL_SECONDS || MAX_SESSION_TTL_SECONDS);
      const maxSavedTtl = Number(this.env.MAX_SAVED_TTL_SECONDS || MAX_SAVED_TTL_SECONDS);
      const mode = body.mode === "saved" ? "saved" : "session";
      const maxTtl = mode === "saved" ? maxSavedTtl : maxSessionTtl;
      const ttlSeconds = clampInt(Number.isFinite(ttlInput) ? ttlInput : defaultTtl, 60, Math.max(60, maxTtl), Math.max(60, maxTtl));
      const expiresAt = now + ttlSeconds * 1000;
      let mjson;
      if (typeof body.metadataJson === "string") {
        if (body.metadataJson.length > 2048) return json({ error: "metadata_too_large" }, 400, this.env);
        mjson = body.metadataJson;
      } else {
        mjson = metadataJson(body.metadata);
      }
      let leaseExpiresAt = now + DEFAULT_LEASE_SECONDS * 1000;
      if (body.leaseExpiresAt != null) {
        const parsedLease = Number(body.leaseExpiresAt);
        if (!Number.isFinite(parsedLease)) return json({ error: "invalid_lease" }, 400, this.env);
        leaseExpiresAt = Math.min(now + 43_200_000, Math.max(now, parsedLease));
      }

      const existing = this.readRow(code);
      if (existing && Number(existing.expires_at) > now) {
        const ownRetry = Boolean(requestId) && existing.request_id === requestId && existing.delete_token_hash === deleteTokenHash;
        if (ownRetry) {
          return json({
            code,
            sessionId: existing.session_id || null,
            createdAt: Number(existing.created_at),
            expiresAt: Number(existing.expires_at),
            ttlSeconds: Math.max(60, Math.round((Number(existing.expires_at) - Number(existing.created_at)) / 1000)),
            mode: existing.mode || "session",
            leaseExpiresAt: existing.lease_expires_at == null ? null : Number(existing.lease_expires_at),
            requestId,
            idempotent: true,
          }, 200, this.env);
        }
        return json({ error: "code_collision" }, 409, this.env);
      }

      let quotaReserved = false;
      const clientIpHash = typeof body.clientIpHash === "string" && /^[0-9a-f]{16,64}$/.test(body.clientIpHash)
        ? body.clientIpHash
        : null;
      if (clientIpHash) {
        const guardStub = this.env.INVITE_STORE.get(this.env.INVITE_STORE.idFromName(`rl:${clientIpHash}`));
        const guardResp = await guardStub.fetch(new Request("https://internal/internal/guard/create", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            clientIpHash,
            bucket: `create:${clientIpHash}`,
            limit: Number(this.env.CREATE_RATE_LIMIT_PER_MINUTE || this.env.RATE_LIMIT_PER_MINUTE || 30),
            mode,
            code,
            expiresAt,
            maxSaved: Number(this.env.MAX_SAVED_CODES_PER_IP || 3),
          }),
        }));
        const guardData = await guardResp.json().catch(() => ({}));
        if (!guardResp.ok) {
          const error = guardData?.error || "create_guard_failed";
          const extra = guardData?.retryAfterSec != null
            ? { "Retry-After": String(guardData.retryAfterSec) }
            : {};
          return json(guardData && typeof guardData === "object" ? guardData : { error }, guardResp.status, this.env, extra);
        }
        quotaReserved = mode === "saved" && Boolean(guardData?.quotaRecorded);
      } else if (mode === "saved") {
        const max = Number(this.env.MAX_SAVED_CODES_PER_IP || 3);
        const rows = this.sql
          .exec("SELECT COUNT(*) AS cnt FROM saved_code_quota WHERE expires_at > ? AND code != ?", now, code)
          .toArray();
        const active = Number(rows[0]?.cnt || 0);
        if (active >= max) {
          return json({
            error: "saved_code_limit_reached",
            message: `Maximum of ${max} saved codes reached. Reuse an existing code or use a session code.`,
            active,
            max,
            maxSavedCodes: max,
          }, 429, this.env);
        }
      }

      const raced = this.readRow(code);
      if (raced && Number(raced.expires_at) > now) {
        const ownRetry = Boolean(requestId) && raced.request_id === requestId && raced.delete_token_hash === deleteTokenHash;
        if (!ownRetry && quotaReserved && clientIpHash) {
          const guardStub = this.env.INVITE_STORE.get(this.env.INVITE_STORE.idFromName(`rl:${clientIpHash}`));
          await guardStub.fetch(new Request("https://internal/internal/quota/saved/release", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({ code }),
          }));
          quotaReserved = false;
        }
        if (ownRetry) {
          return json({
            code,
            sessionId: raced.session_id || null,
            createdAt: Number(raced.created_at),
            expiresAt: Number(raced.expires_at),
            ttlSeconds: Math.max(60, Math.round((Number(raced.expires_at) - Number(raced.created_at)) / 1000)),
            mode: raced.mode || "session",
            leaseExpiresAt: raced.lease_expires_at == null ? null : Number(raced.lease_expires_at),
            requestId,
            idempotent: true,
          }, 200, this.env);
        }
        return json({ error: "code_collision" }, 409, this.env);
      }

      this.sql.exec(
        `INSERT OR REPLACE INTO invites
         (code, invite, session_id, delete_token_hash, created_at, expires_at, mode, metadata_json, lease_expires_at, icon_version, icon_mime, request_id)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
        code, invite, sessionId, deleteTokenHash, now, expiresAt, mode, mjson, leaseExpiresAt, null, null, requestId
      );
      this.sql.exec("DELETE FROM invite_icons WHERE code = ?", code);
      await this.scheduleInviteCleanupAlarm(expiresAt + TOMBSTONE_GRACE_MS + 1000);

      return json({ code, sessionId, createdAt: now, expiresAt, ttlSeconds, mode, leaseExpiresAt, requestId }, 201, this.env);
    }

    const iconMatch = url.pathname.match(/^\/api\/v1\/codes\/([^/]+)\/icon$/);
    if (iconMatch) {
      const code = normalizeCode(decodeURIComponent(iconMatch[1]));
      if (!code) return json({ error: "invalid_code_format" }, 400, this.env);

      if (request.method === "GET") {
        const row = this.readRow(code);
        if (!row) return json({ error: "not_found" }, 404, this.env);
        if (Number(row.expires_at) <= now) {
          return json({ error: "code_expired", expiredAt: Number(row.expires_at) }, 410, this.env);
        }
        const icons = this.sql.exec("SELECT mime, data, sha256 FROM invite_icons WHERE code = ?", code).toArray();
        if (icons.length === 0) return json({ error: "icon_not_found" }, 404, this.env);
        return iconResponse(icons[0].data, icons[0].mime, this.env);
      }

      const row = this.readRow(code);
      if (!row) return json({ error: "not_found" }, 404, this.env);
      const auth = await this.authorize(request, row);
      if (!auth.ok) return json({ error: auth.error, message: auth.message }, auth.status, this.env);

      if (request.method === "POST" || request.method === "PUT") {
        let bytes;
        try {
          bytes = new Uint8Array(await request.arrayBuffer());
        } catch {
          return json({ error: "invalid_icon" }, 400, this.env);
        }
        const maxBytes = Number(this.env.MAX_ICON_BYTES || MAX_ICON_BYTES);
        if (bytes.length === 0 || bytes.length > maxBytes) {
          return json({ error: "icon_too_large", message: `Icon must be between 1 and ${maxBytes} bytes.` }, 400, this.env);
        }
        const mime = detectIconMime(bytes);
        if (!mime) {
          return json({ error: "invalid_icon_type", message: "Icon must be a PNG or JPEG image." }, 400, this.env);
        }
        if (Number(row.expires_at) <= now) return json({ error: "code_expired" }, 410, this.env);
        const version = (await sha256Hex(bytes)).slice(0, 16);
        this.sql.exec(
          `INSERT OR REPLACE INTO invite_icons (code, mime, data, sha256, updated_at) VALUES (?, ?, ?, ?, ?)`,
          code, mime, bytes, version, now
        );
        this.sql.exec("UPDATE invites SET icon_version = ?, icon_mime = ? WHERE code = ?", version, mime, code);
        return json({ code, iconVersion: version, mime, bytes: bytes.length }, 200, this.env);
      }

      if (request.method === "DELETE") {
        this.sql.exec("DELETE FROM invite_icons WHERE code = ?", code);
        this.sql.exec("UPDATE invites SET icon_version = NULL, icon_mime = NULL WHERE code = ?", code);
        return json({ code, iconDeleted: true }, 200, this.env);
      }
      return json({ error: "method_not_allowed" }, 405, this.env);
    }

    const actionMatch = url.pathname.match(/^\/api\/v1\/codes\/([^/]+)\/(session|deactivate|heartbeat|metadata|settings)$/);
    if (actionMatch) {
      const code = normalizeCode(decodeURIComponent(actionMatch[1]));
      const action = actionMatch[2];
      if (!code) return json({ error: "invalid_code_format" }, 400, this.env);
      const row = this.readRow(code);
      if (!row) return json({ error: "not_found", message: `Invite code '${code}' was not found.` }, 404, this.env);
      const auth = await this.authorize(request, row);
      if (!auth.ok) return json({ error: auth.error, message: auth.message }, auth.status, this.env);
      if (Number(row.expires_at) <= now) {
        return json({ error: "code_expired", expiredAt: Number(row.expires_at) }, 410, this.env);
      }

      if (action === "session" && (request.method === "POST" || request.method === "PUT")) {
        let body;
        try {
          body = await request.json();
        } catch {
          return json({ error: "invalid_json" }, 400, this.env);
        }
        const maxLen = Number(this.env.MAX_INVITE_LENGTH || 8192);
        const invite = typeof body?.invite === "string" ? body.invite.trim() : "";
        if (!validateInvitePayload(invite, maxLen)) {
          return json({ error: "invalid_invite_payload" }, 400, this.env);
        }
        let sessionId = null;
        if (body?.sessionId != null && body.sessionId !== "") {
          if (!validateSessionId(body.sessionId)) return json({ error: "invalid_session_id" }, 400, this.env);
          sessionId = body.sessionId;
        }
        const leaseSeconds = clampInt(body?.leaseSeconds, 30, 43200, Number(this.env.DEFAULT_LEASE_SECONDS || DEFAULT_LEASE_SECONDS));
        const leaseExpiresAt = now + leaseSeconds * 1000;
        const mjson = body?.metadata === undefined ? row.metadata_json : metadataJson(body.metadata);
        // Rebind only the active session. created_at/expires_at stay untouched on purpose.
        this.sql.exec(
          `UPDATE invites SET invite = ?, session_id = ?, lease_expires_at = ?, metadata_json = ? WHERE code = ?`,
          invite, sessionId, leaseExpiresAt, mjson, code
        );
        const updated = this.readRow(code);
        return json({ ...this.activeResponse(code, updated, now), leaseSeconds, expiresAt: Number(row.expires_at) }, 200, this.env);
      }

      if (action === "deactivate" && request.method === "POST") {
        let body = {};
        try {
          body = await request.json();
        } catch {
          body = {};
        }
        const expected = typeof body?.expectedSessionId === "string" && body.expectedSessionId.trim()
          ? body.expectedSessionId.trim()
          : null;
        if (expected && row.session_id && expected !== row.session_id) {
          return json({
            error: "session_mismatch",
            message: "The code is already bound to a different active session.",
            activeSession: true,
          }, 409, this.env);
        }
        this.sql.exec(
          "UPDATE invites SET invite = '', session_id = NULL, lease_expires_at = NULL WHERE code = ?",
          code
        );
        const updated = this.readRow(code);
        return json({ ...this.activeResponse(code, updated, now), deactivated: true }, 200, this.env);
      }

      if (action === "heartbeat" && request.method === "POST") {
        let body = {};
        try {
          body = await request.json();
        } catch {
          body = {};
        }
        const expected = typeof body?.sessionId === "string" && body.sessionId.trim() ? body.sessionId.trim() : null;
        if (!row.invite || !row.session_id) {
          return json({ error: "no_active_session", message: "This code is not currently hosting a session." }, 409, this.env);
        }
        if (expected && expected !== row.session_id) {
          return json({ error: "session_mismatch" }, 409, this.env);
        }
        const leaseSeconds = clampInt(body?.leaseSeconds, 30, 43200, Number(this.env.DEFAULT_LEASE_SECONDS || DEFAULT_LEASE_SECONDS));
        const leaseExpiresAt = now + leaseSeconds * 1000;
        this.sql.exec("UPDATE invites SET lease_expires_at = ? WHERE code = ?", leaseExpiresAt, code);
        return json({ code, active: true, leaseExpiresAt }, 200, this.env);
      }

      if ((action === "metadata" || action === "settings") && (request.method === "POST" || request.method === "PUT")) {
        let body;
        try {
          body = await request.json();
        } catch {
          return json({ error: "invalid_json" }, 400, this.env);
        }
        const mjson = metadataJson(body?.metadata && typeof body.metadata === "object" ? body.metadata : body);
        this.sql.exec("UPDATE invites SET metadata_json = ? WHERE code = ?", mjson, code);
        const updated = this.readRow(code);
        return json({ code, metadata: publicMetadata(updated), expiresAt: Number(updated.expires_at) }, 200, this.env);
      }
      return json({ error: "method_not_allowed" }, 405, this.env);
    }

    const match = url.pathname.match(/^\/api\/v1\/codes\/([^/]+)$/);
    if (match) {
      const code = normalizeCode(decodeURIComponent(match[1]));
      if (!code) {
        return json({
          error: "invalid_code_format",
          message: "Short Invite Code must match format XXXX-XXXX.",
        }, 400, this.env);
      }

      if (request.method === "GET") {
        const row = this.readRow(code);
        if (!row) {
          return json({
            error: "not_found",
            message: `Invite code '${code}' was not found.`,
          }, 404, this.env);
        }
        if (Number(row.expires_at) <= now) {
          return json({
            error: "code_expired",
            message: `Invite code '${code}' has expired. Ask the host for a fresh code.`,
            expiredAt: Number(row.expires_at),
          }, 410, this.env);
        }
        return json(this.activeResponse(code, row, now), 200, this.env);
      }

      if (request.method === "DELETE") {
        const row = this.readRow(code);
        if (!row) {
          return json({ error: "not_found", message: `Invite code '${code}' was not found.` }, 404, this.env);
        }
        const auth = await this.authorize(request, row);
        if (!auth.ok) return json({ error: auth.error, message: auth.message }, auth.status, this.env);
        this.sql.exec("DELETE FROM invites WHERE code = ?", code);
        this.sql.exec("DELETE FROM invite_icons WHERE code = ?", code);
        return json({ deleted: true, code }, 200, this.env);
      }
    }

    return json({ error: "not_found" }, 404, this.env);
  }
}

async function checkIpRateLimit(env, action, clientIp, limit) {
  const ipHash = (await sha256Hex(`ip:${clientIp}`)).slice(0, 24);
  const id = env.INVITE_STORE.idFromName(`rl:${ipHash}`);
  const stub = env.INVITE_STORE.get(id);
  const resp = await stub.fetch(new Request("https://internal/internal/ratelimit", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ bucket: `${action}:${ipHash}`, limit }),
  }));
  const data = await resp.json();
  return { allowed: Boolean(data.allowed), retryAfterSec: Number(data.retryAfterSec || 60) };
}

async function enforceRateLimit(env, action, clientIp, limit) {
  const rl = await checkIpRateLimit(env, action, clientIp, limit);
  if (rl.allowed) return null;
  return json(
    { error: "rate_limited", message: "Too many requests. Please wait before retrying.", retryAfterSec: rl.retryAfterSec },
    429,
    env,
    { "Retry-After": String(rl.retryAfterSec) }
  );
}

async function handleRequest(request, env) {
    const url = new URL(request.url);
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: corsHeaders(env) });
    }
    if (url.pathname === "/health" || url.pathname === "/") {
      return json({
        service: "e4all-invite-code-worker",
        version: "1.3.0",
        status: "ok",
        relaysGameData: false,
        sharding: "code-prefix-1char",
        reusableCodes: true,
        maxSavedTtlSeconds: MAX_SAVED_TTL_SECONDS,
        passwordStorage: "none",
      }, 200, env);
    }

    const clientIp = request.headers.get("CF-Connecting-IP") || "unknown";

    if (request.method === "POST" && url.pathname === "/api/v1/codes") {
      let body;
      try {
        body = await request.json();
      } catch {
        return json({ error: "invalid_json", message: "Request body must be valid JSON." }, 400, env);
      }

      const maxLen = Number(env.MAX_INVITE_LENGTH || 8192);
      const rawInvite = typeof body?.invite === "string" ? body.invite.trim() : "";
      if (!validateInvitePayload(rawInvite, maxLen)) {
        return json({
          error: "invalid_invite_payload",
          message: `Invite must start with 'v1_', contain no whitespace/control chars, and be 10-${maxLen} chars long.`,
        }, 400, env);
      }

      let sessionId = null;
      if (body?.sessionId != null && body.sessionId !== "") {
        if (!validateSessionId(body.sessionId)) {
          return json({
            error: "invalid_session_id",
            message: "sessionId must be 6-64 characters matching [a-zA-Z0-9_-].",
          }, 400, env);
        }
        sessionId = body.sessionId;
      }

      let requestedCode = null;
      if (body?.code != null && body.code !== "") {
        requestedCode = normalizeCode(String(body.code));
        if (!requestedCode) {
          return json({ error: "invalid_code_format", message: "Short Invite Code must match format XXXX-XXXX." }, 400, env);
        }
      }

      let deleteToken;
      if (body?.deleteToken != null && body.deleteToken !== "") {
        if (typeof body.deleteToken !== "string" || !/^[A-Za-z0-9_-]{16,128}$/.test(body.deleteToken)) {
          return json({ error: "invalid_delete_token" }, 400, env);
        }
        deleteToken = body.deleteToken;
      } else {
        deleteToken = generateToken(24);
      }

      let requestId = null;
      if (body?.requestId != null && body.requestId !== "") {
        if (
          typeof body.requestId !== "string" ||
          !body.requestId.trim() ||
          body.requestId.trim().length > 128 ||
          CONTROL_CHAR_RE.test(body.requestId)
        ) {
          return json({ error: "invalid_request_id" }, 400, env);
        }
        requestId = body.requestId.trim();
      }

      const mode = body?.mode === "saved" ? "saved" : "session";
      const maxSavedCodes = Math.max(1, Number(env.MAX_SAVED_CODES_PER_IP || 3));
      const defaultTtl = Number(env.DEFAULT_TTL_SECONDS || 3600);
      const sessionMaxTtl = Number(env.MAX_TTL_SECONDS || MAX_SESSION_TTL_SECONDS);
      const savedMaxTtl = Number(env.MAX_SAVED_TTL_SECONDS || MAX_SAVED_TTL_SECONDS);
      const maxTtl = mode === "saved" ? savedMaxTtl : sessionMaxTtl;
      const requestedTtl = body?.ttlSeconds == null ? defaultTtl : Number(body.ttlSeconds);
      if (!Number.isFinite(requestedTtl)) {
        return json({ error: "invalid_ttl", message: "ttlSeconds must be a finite number." }, 400, env);
      }
      const ttlSeconds = clampInt(requestedTtl, 60, Math.max(60, maxTtl), Math.max(60, maxTtl));
      const leaseSeconds = clampInt(body?.leaseSeconds, 30, 43200, Number(env.DEFAULT_LEASE_SECONDS || DEFAULT_LEASE_SECONDS));
      const leaseExpiresAt = Date.now() + leaseSeconds * 1000;
      const mjson = metadataJson(body?.metadata || {});

      const clientIpHash = (await sha256Hex(`ip:${clientIp}`)).slice(0, 24);
      const deleteTokenHash = await sha256Hex(deleteToken);

      const attempts = requestedCode ? 1 : CODE_GENERATION_ATTEMPTS;
      for (let attempt = 0; attempt < attempts; attempt++) {
        const code = requestedCode || generateCode();
        let targetShard = shardNameForCode(code);
        if (requestedCode) {
          const legacyShard = legacyShardNameForCode(code);
          const legacyStub = env.INVITE_STORE.get(env.INVITE_STORE.idFromName(legacyShard));
          const check = await legacyStub.fetch(new Request(
            `https://internal/api/v1/codes/${encodeURIComponent(code)}`,
            { method: "GET" }
          ));
          const checkText = await check.text().catch(() => "");
          if (check.status === 200 || check.status === 410) {
            targetShard = legacyShard;
          } else if (check.status !== 404) {
            let data = {};
            try {
              data = checkText ? JSON.parse(checkText) : {};
            } catch {
            }
            return json(
              data && typeof data === "object" && data.error
                ? data
                : { error: "service_unavailable", message: "Invite service is temporarily unavailable. Please try again shortly." },
              check.status >= 400 ? check.status : 503,
              env
            );
          }
        }
        const shardId = env.INVITE_STORE.idFromName(targetShard);
        const stub = env.INVITE_STORE.get(shardId);
        const resp = await stub.fetch(new Request("https://internal/internal/codes", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            code,
            invite: rawInvite,
            sessionId,
            deleteTokenHash,
            ttlSeconds,
            mode,
            metadataJson: mjson,
            leaseExpiresAt,
            clientIpHash,
            requestId,
          }),
        }));
        if (resp.status === 409) {
          if (requestedCode) {
            return json({
              error: "code_collision",
              message: "That invite code is already in use. Generate a new code and try again.",
            }, 409, env);
          }
          continue; // collision, try another code
        }
        if (!resp.ok) {
          const data = await resp.json().catch(() => ({}));
          const err = data?.error;
          if (err === "rate_limited") {
            const sec = Math.max(1, Number(data.retryAfterSec || 60));
            return json({
              error: "rate_limited",
              message: "Too many requests. Please wait before retrying.",
              retryAfterSec: sec,
            }, 429, env, { "Retry-After": String(sec) });
          }
          if (err === "saved_code_limit_reached") {
            const max = Number(data.maxSavedCodes || data.max || maxSavedCodes);
            return json({
              error: "saved_code_limit_reached",
              message: `Maximum of ${max} saved codes reached. Reuse an existing code or use a session code.`,
              maxSavedCodes: max,
            }, 429, env);
          }
          return json(data && typeof data === "object" ? data : { error: "create_failed" }, resp.status, env);
        }
        const data = await resp.json();
        const status = data?.idempotent ? 200 : 201;
        return json({
          ...data,
          deleteToken,
          leaseExpiresAt: data?.leaseExpiresAt ?? leaseExpiresAt,
        }, status, env);
      }

      return json({ error: "code_generation_exhausted", message: "Could not allocate a unique invite code." }, 503, env);
    }

    const routeMatch = url.pathname.match(/^\/api\/v1\/codes\/([^/]+)(?:\/([^/]+))?$/);
    if (routeMatch) {
      let decoded;
      try {
        decoded = decodeURIComponent(routeMatch[1]);
      } catch {
        return json({ error: "invalid_code_format", message: "Malformed URL encoding." }, 400, env);
      }
      const code = normalizeCode(decoded);
      if (!code) {
        return json({
          error: "invalid_code_format",
          message: "Short Invite Code must match format XXXX-XXXX.",
        }, 400, env);
      }
      const action = routeMatch[2] || null;

      const isRead = (request.method === "GET" && (!action || action === "icon"));
      const isIcon = action === "icon";
      if (isIcon) {
        const limit = Number(env.ICON_RATE_LIMIT_PER_MINUTE || 10);
        const limited = await enforceRateLimit(env, "icon", clientIp, limit);
        if (limited) return limited;
      } else if (isRead) {
        const limit = Number(env.READ_RATE_LIMIT_PER_MINUTE || 30);
        const limited = await enforceRateLimit(env, "read", clientIp, limit);
        if (limited) return limited;
      } else {
        const limit = Number(env.UPDATE_RATE_LIMIT_PER_MINUTE || 40);
        const limited = await enforceRateLimit(env, "update", clientIp, limit);
        if (limited) return limited;
      }

      const shardId = env.INVITE_STORE.idFromName(shardNameForCode(code));
      const stub = env.INVITE_STORE.get(shardId);
      const fallbackRequest = request.clone();
      const resp = await stub.fetch(request);
      if (resp.status === 404) {
        let error = null;
        try {
          error = (await resp.clone().json())?.error;
        } catch {
        }
        if (error === "not_found") {
          const legacyId = env.INVITE_STORE.idFromName(legacyShardNameForCode(code));
          const legacyStub = env.INVITE_STORE.get(legacyId);
          return legacyStub.fetch(fallbackRequest);
        }
      }
      return resp;
    }

    return json({ error: "not_found" }, 404, env);
}

export default {
  async fetch(request, env) {
    try {
      return await handleRequest(request, env);
    } catch {
      return json({
        error: "service_unavailable",
        message: "Invite service is temporarily unavailable. Please try again shortly.",
      }, 503, env);
    }
  },
};
