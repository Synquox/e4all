
const ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"; // 32 chars (no I, L, O, U), divides 256 evenly
const CODE_GENERATION_ATTEMPTS = 5;
const SESSION_ID_RE = /^[a-zA-Z0-9_-]{6,64}$/;
const CONTROL_CHAR_RE = /[\x00-\x1f\x7f]/;
const TOMBSTONE_GRACE_MS = 10 * 60_000; // keep expired marker briefly for 410 Gone responses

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
  const data = new TextEncoder().encode(value);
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
  return `shard:${code.slice(0, 2)}`;
}

function corsHeaders(env) {
  return {
    "Access-Control-Allow-Origin": env.ALLOWED_ORIGINS || "*",
    "Access-Control-Allow-Methods": "GET, POST, DELETE, OPTIONS",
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

export class InviteStore {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
    this.sql = ctx.storage.sql;
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS invites (
        code TEXT PRIMARY KEY,
        invite TEXT NOT NULL,
        session_id TEXT,
        delete_token_hash TEXT NOT NULL,
        created_at INTEGER NOT NULL,
        expires_at INTEGER NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_invites_expires_at ON invites(expires_at);
      CREATE TABLE IF NOT EXISTS rate_limits (
        bucket TEXT PRIMARY KEY,
        count INTEGER NOT NULL,
        reset_at INTEGER NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_rate_limits_reset_at ON rate_limits(reset_at);
    `);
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

  cleanup(now) {
    this.sql.exec("DELETE FROM invites WHERE expires_at <= ?", now - TOMBSTONE_GRACE_MS);
    this.sql.exec("DELETE FROM rate_limits WHERE reset_at <= ?", now);
  }

  async alarm() {
    const now = Date.now();
    this.cleanup(now);
    const nextRows = this.sql
      .exec("SELECT MIN(expires_at) AS next_exp FROM invites")
      .toArray();
    const nextExp = nextRows[0]?.next_exp;
    if (nextExp != null) {
      await this.scheduleCleanupAlarm(Number(nextExp) + TOMBSTONE_GRACE_MS + 1000);
    }
  }

  checkRateLimit(bucket, limit, now) {
    const windowMs = 60_000;
    const rows = this.sql
      .exec("SELECT count, reset_at FROM rate_limits WHERE bucket = ?", bucket)
      .toArray();
    if (rows.length === 0 || Number(rows[0].reset_at) <= now) {
      const resetAt = now + windowMs;
      this.sql.exec(
        "INSERT OR REPLACE INTO rate_limits (bucket, count, reset_at) VALUES (?, ?, ?)",
        bucket, 1, resetAt
      );
      return { allowed: true, retryAfterSec: 0 };
    }
    if (Number(rows[0].count) >= limit) {
      const retryAfterSec = Math.max(1, Math.ceil((Number(rows[0].reset_at) - now) / 1000));
      return { allowed: false, retryAfterSec };
    }
    this.sql.exec("UPDATE rate_limits SET count = count + 1 WHERE bucket = ?", bucket);
    return { allowed: true, retryAfterSec: 0 };
  }

  async fetch(request) {
    const url = new URL(request.url);
    const now = Date.now();
    this.cleanup(now);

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
      await this.scheduleCleanupAlarm(now + 120_000);
      return json(result, result.allowed ? 200 : 429, this.env);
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

      const existing = this.sql
        .exec("SELECT expires_at FROM invites WHERE code = ?", code)
        .toArray();
      if (existing.length > 0 && Number(existing[0].expires_at) > now) {
        return json({ error: "code_collision" }, 409, this.env);
      }

      const invite = body.invite;
      const sessionId = body.sessionId || null;
      const deleteTokenHash = body.deleteTokenHash;
      const ttlSeconds = Number(body.ttlSeconds);
      const expiresAt = now + ttlSeconds * 1000;

      this.sql.exec(
        `INSERT OR REPLACE INTO invites
         (code, invite, session_id, delete_token_hash, created_at, expires_at)
         VALUES (?, ?, ?, ?, ?, ?)`,
        code, invite, sessionId, deleteTokenHash, now, expiresAt
      );
      await this.scheduleCleanupAlarm(expiresAt + TOMBSTONE_GRACE_MS + 1000);

      return json({ code, sessionId, createdAt: now, expiresAt, ttlSeconds }, 201, this.env);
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
        const rows = this.sql
          .exec(
            "SELECT invite, session_id, created_at, expires_at FROM invites WHERE code = ?",
            code
          )
          .toArray();
        if (rows.length === 0) {
          return json({
            error: "not_found",
            message: `Invite code '${code}' was not found.`,
          }, 404, this.env);
        }
        const row = rows[0];
        if (Number(row.expires_at) <= now) {
          return json({
            error: "code_expired",
            message: `Invite code '${code}' has expired. Ask the host for a fresh code.`,
            expiredAt: Number(row.expires_at),
          }, 410, this.env);
        }
        return json({
          code,
          invite: row.invite,
          sessionId: row.session_id || null,
          createdAt: Number(row.created_at),
          expiresAt: Number(row.expires_at),
        }, 200, this.env);
      }

      if (request.method === "DELETE") {
        const auth = request.headers.get("Authorization") || "";
        const token = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
        if (!token) {
          return json({
            error: "unauthorized",
            message: "Bearer delete token is required to delete an invite code.",
          }, 401, this.env);
        }
        const rows = this.sql
          .exec("SELECT delete_token_hash FROM invites WHERE code = ?", code)
          .toArray();
        if (rows.length === 0) {
          return json({ error: "not_found", message: `Invite code '${code}' was not found.` }, 404, this.env);
        }
        const providedHash = await sha256Hex(token);
        if (!timingSafeEqualHex(providedHash, rows[0].delete_token_hash)) {
          return json({ error: "forbidden", message: "Invalid delete token." }, 403, this.env);
        }
        this.sql.exec("DELETE FROM invites WHERE code = ?", code);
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

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: corsHeaders(env) });
    }
    if (url.pathname === "/health" || url.pathname === "/") {
      return json({
        service: "e4all-invite-code-worker",
        version: "1.1.0",
        status: "ok",
        relaysGameData: false,
        sharding: "code-prefix-2char",
      }, 200, env);
    }

    const clientIp = request.headers.get("CF-Connecting-IP") || "unknown";

    if (request.method === "POST" && url.pathname === "/api/v1/codes") {
      const limit = Number(env.CREATE_RATE_LIMIT_PER_MINUTE || env.RATE_LIMIT_PER_MINUTE || 30);
      const rl = await checkIpRateLimit(env, "create", clientIp, limit);
      if (!rl.allowed) {
        return json(
          { error: "rate_limited", message: "Too many invite creations. Please wait before retrying.", retryAfterSec: rl.retryAfterSec },
          429,
          env,
          { "Retry-After": String(rl.retryAfterSec) }
        );
      }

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
        if (typeof body.sessionId !== "string" || !SESSION_ID_RE.test(body.sessionId)) {
          return json({
            error: "invalid_session_id",
            message: "sessionId must be 6-64 characters matching [a-zA-Z0-9_-].",
          }, 400, env);
        }
        sessionId = body.sessionId;
      }

      const defaultTtl = Number(env.DEFAULT_TTL_SECONDS || 3600);
      const maxTtl = Number(env.MAX_TTL_SECONDS || 86400);
      const requestedTtl = body?.ttlSeconds == null ? defaultTtl : Number(body.ttlSeconds);
      if (!Number.isFinite(requestedTtl)) {
        return json({ error: "invalid_ttl", message: "ttlSeconds must be a finite number." }, 400, env);
      }
      const ttlSeconds = Math.min(maxTtl, Math.max(60, Math.floor(requestedTtl)));

      const deleteToken = generateToken(24);
      const deleteTokenHash = await sha256Hex(deleteToken);

      for (let attempt = 0; attempt < CODE_GENERATION_ATTEMPTS; attempt++) {
        const code = generateCode();
        const shardId = env.INVITE_STORE.idFromName(shardNameForCode(code));
        const stub = env.INVITE_STORE.get(shardId);
        const resp = await stub.fetch(new Request("https://internal/internal/codes", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ code, invite: rawInvite, sessionId, deleteTokenHash, ttlSeconds }),
        }));
        if (resp.status === 409) {
          continue; // collision, try another code
        }
        if (resp.ok) {
          const data = await resp.json();
          return json({ ...data, deleteToken }, 201, env);
        }
        return resp;
      }

      return json({ error: "code_generation_exhausted", message: "Could not allocate a unique invite code." }, 503, env);
    }

    const match = url.pathname.match(/^\/api\/v1\/codes\/([^/]+)$/);
    if (match) {
      let decoded;
      try {
        decoded = decodeURIComponent(match[1]);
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

      if (request.method === "GET") {
        const limit = Number(env.READ_RATE_LIMIT_PER_MINUTE || 60);
        const rl = await checkIpRateLimit(env, "read", clientIp, limit);
        if (!rl.allowed) {
          return json(
            { error: "rate_limited", message: "Too many invite lookups. Please wait before retrying.", retryAfterSec: rl.retryAfterSec },
            429,
            env,
            { "Retry-After": String(rl.retryAfterSec) }
          );
        }
      }

      const shardId = env.INVITE_STORE.idFromName(shardNameForCode(code));
      const stub = env.INVITE_STORE.get(shardId);
      return stub.fetch(request);
    }

    return json({ error: "not_found" }, 404, env);
  },
};
