
const ALLOWED_TYPES = new Set([
  "LAN",
  "IPV6_GLOBAL",
  "IPV4_PUBLIC",
  "IPV4_PCP",
  "IPV4_NAT_PMP",
  "IPV4_UPNP",
  "IPV4_STUN",
]);

const INVITE_WS_TYPES = new Set([
  "invite_create",
  "invite_bind",
  "invite_update",
  "invite_heartbeat",
  "session_end",
]);
const ALLOWED_WS_TYPES = new Set([
  "candidate",
  "candidates",
  "ready",
  "ping",
  "guest_init",
  ...INVITE_WS_TYPES,
]);
const SESSION_ID_RE = /^[a-zA-Z0-9_-]{6,64}$/;
const PEER_ID_RE = /^[a-zA-Z0-9_-]{1,64}$/;
const INVITE_TOKEN_RE = /^[A-Za-z0-9_-]{16,128}$/;
const CONTROL_CHAR_RE = /[\x00-\x1f\x7f]/;
const PUNCH_LEAD_TIME_MS = 1200;
const DEFAULT_SESSION_TTL_SECONDS = 900;
const INVITE_TIMEOUT_MS = 2500;
const MAX_INVITE_QUEUE_DEPTH = 8;
const DEFAULT_LEASE_SECONDS = 180;

export function sanitizePeerId(raw) {
  if (raw == null || raw === "") return "";
  if (typeof raw !== "string") return null;
  const trimmed = raw.trim();
  if (!trimmed) return "";
  return PEER_ID_RE.test(trimmed) ? trimmed : null;
}

export function normalizeInviteCode(raw) {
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

function shardNameForInviteCode(code) {
  return `shard:${code[0]}`;
}

function legacyShardNameForInviteCode(code) {
  return `shard:${code.slice(0, 2)}`;
}

async function sha256Hex(value) {
  const data = typeof value === "string" ? new TextEncoder().encode(value) : value;
  const digest = await crypto.subtle.digest("SHA-256", data);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

function sanitizeRequestId(raw) {
  if (raw == null || raw === "") return "";
  if (typeof raw !== "string") return null;
  const trimmed = raw.trim();
  if (!trimmed || trimmed.length > 128 || CONTROL_CHAR_RE.test(trimmed)) return null;
  return trimmed;
}

function clampLeaseSeconds(value) {
  const n = Number(value);
  if (!Number.isFinite(n)) return DEFAULT_LEASE_SECONDS;
  return Math.min(43_200, Math.max(30, Math.floor(n)));
}

function validInviteToken(token) {
  return typeof token === "string" && INVITE_TOKEN_RE.test(token);
}

function inviteErrorFrame(requestId, operation, status, data, fallbackError) {
  const frame = {
    type: "invite_error",
    operation,
    ...(requestId ? { requestId } : {}),
    status,
  };
  const allowed = ["error", "message", "retryAfterSec", "maxSavedCodes", "active", "max", "expiredAt", "code"];
  if (data && typeof data === "object") {
    for (const key of allowed) {
      if (data[key] == null) continue;
      frame[key] = typeof data[key] === "string" && data[key].length > 240
        ? data[key].slice(0, 240)
        : data[key];
    }
  }
  if (!frame.error) frame.error = fallbackError || "invite_backend_error";
  return frame;
}

function corsHeaders(env) {
  return {
    "Access-Control-Allow-Origin": env.ALLOWED_ORIGINS || "*",
    "Access-Control-Allow-Methods": "GET, POST, DELETE, OPTIONS",
    "Access-Control-Allow-Headers": "Content-Type, Authorization, X-Request-Id",
    "Content-Type": "application/json; charset=utf-8",
    "X-Content-Type-Options": "nosniff",
    "X-E4all-Service": "p2p-signaling-only",
    "Cache-Control": "no-store",
  };
}

function json(data, status, env, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { ...corsHeaders(env), ...extraHeaders },
  });
}

function isValidIpv4(host) {
  const parts = host.split(".");
  if (parts.length !== 4) return false;
  const nums = [];
  for (const part of parts) {
    if (!/^\d{1,3}$/.test(part)) return false;
    const n = Number(part);
    if (n < 0 || n > 255) return false;
    nums.push(n);
  }
  if (nums[0] === 0 || nums[0] >= 224) return false;
  return true;
}

function isValidIpv6(host) {
  if (!host.includes(":") || host.length > 45) return false;
  if (!/^[0-9a-fA-F:]+$/.test(host)) return false;
  const lower = host.toLowerCase();
  if (lower === "::" || lower.startsWith("ff")) return false;
  if (host.split("::").length > 2) return false;
  const groups = host.split(":").filter((g) => g.length > 0);
  if (groups.some((g) => g.length > 4)) return false;
  if (host.includes("::")) {
    return groups.length < 8;
  }
  return groups.length === 8;
}

export function sanitizeCandidate(raw, now) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return null;
  const type = typeof raw.type === "string" ? raw.type.toUpperCase() : "";
  const host = typeof raw.host === "string" ? raw.host.trim() : "";
  const port = Number(raw.port);
  if (!ALLOWED_TYPES.has(type)) return null;
  if (!host || host.length > 45) return null;
  const ipOk = host.includes(":") ? isValidIpv6(host) : isValidIpv4(host);
  if (!ipOk) return null;
  if (!Number.isInteger(port) || port < 1 || port > 65535) return null;
  const ts = Number.isFinite(Number(raw.ts)) ? Number(raw.ts) : now;
  return { type, host, port, ts };
}

function peerMapFor(state, kind, role, create) {
  if (!state[kind]) {
    if (!create) return null;
    state[kind] = {};
  }
  let roleMap = state[kind][role];
  if (!roleMap && create) {
    roleMap = {};
    state[kind][role] = roleMap;
  }
  return roleMap || null;
}

function pruneSessionState(state, now) {
  for (const kind of ["candidates", "signals"]) {
    const roles = state[kind] || {};
    for (const role of Object.keys(roles)) {
      const peers = roles[role] || {};
      for (const peerId of Object.keys(peers)) {
        const entry = peers[peerId];
        if (!entry || Number(entry.expiresAt) <= now) {
          delete peers[peerId];
          continue;
        }
        if (kind === "candidates") {
          if (!Array.isArray(entry.items)) {
            delete peers[peerId];
            continue;
          }
          entry.items = entry.items.filter((item) => item && typeof item === "object");
          if (entry.items.length === 0) delete peers[peerId];
        }
      }
      if (Object.keys(peers).length === 0) delete roles[role];
    }
  }
}

function sessionStateExpiresAt(state) {
  let max = null;
  for (const kind of ["candidates", "signals"]) {
    const roles = state[kind] || {};
    for (const peers of Object.values(roles)) {
      for (const entry of Object.values(peers || {})) {
        const exp = Number(entry?.expiresAt);
        if (Number.isFinite(exp) && (max == null || exp > max)) max = exp;
      }
    }
  }
  return max;
}

export class SignalingSession {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
    this.sql = ctx.storage.sql;
    this.rateLimits = new Map();
    this.socketSeq = new WeakMap();
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS session_state (
        session_id TEXT PRIMARY KEY,
        state_json TEXT NOT NULL,
        expires_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS candidates (
        session_id TEXT NOT NULL,
        role TEXT NOT NULL,
        peer_id TEXT NOT NULL DEFAULT '',
        type TEXT NOT NULL,
        host TEXT NOT NULL,
        port INTEGER NOT NULL,
        ts INTEGER NOT NULL,
        expires_at INTEGER NOT NULL,
        PRIMARY KEY (session_id, role, peer_id, type, host, port)
      );
      CREATE TABLE IF NOT EXISTS peer_candidates (
        session_id TEXT NOT NULL,
        role TEXT NOT NULL,
        peer_id TEXT NOT NULL DEFAULT '',
        candidates_json TEXT NOT NULL,
        expires_at INTEGER NOT NULL,
        PRIMARY KEY (session_id, role, peer_id)
      );
      CREATE TABLE IF NOT EXISTS session_signals (
        session_id TEXT NOT NULL,
        role TEXT NOT NULL,
        peer_id TEXT NOT NULL DEFAULT '',
        ready_at INTEGER NOT NULL,
        punch_at INTEGER NOT NULL,
        expires_at INTEGER NOT NULL,
        PRIMARY KEY (session_id, role, peer_id)
      );
    `);
    this.ensurePeerIdSchema();
    this.inviteQueue = Promise.resolve();
    this.inviteQueueDepth = 0;
  }

  ensurePeerIdSchema() {
    try {
      const candCols = this.sql.exec("PRAGMA table_info(candidates)").toArray();
      if (candCols.length > 0 && !candCols.some((c) => c.name === "peer_id")) {
        this.sql.exec(`
          DROP TABLE IF EXISTS candidates;
          CREATE TABLE candidates (
            session_id TEXT NOT NULL,
            role TEXT NOT NULL,
            peer_id TEXT NOT NULL DEFAULT '',
            type TEXT NOT NULL,
            host TEXT NOT NULL,
            port INTEGER NOT NULL,
            ts INTEGER NOT NULL,
            expires_at INTEGER NOT NULL,
            PRIMARY KEY (session_id, role, peer_id, type, host, port)
          );
        `);
      }
      const sigCols = this.sql.exec("PRAGMA table_info(session_signals)").toArray();
      if (sigCols.length > 0 && !sigCols.some((c) => c.name === "peer_id")) {
        this.sql.exec(`
          DROP TABLE IF EXISTS session_signals;
          CREATE TABLE session_signals (
            session_id TEXT NOT NULL,
            role TEXT NOT NULL,
            peer_id TEXT NOT NULL DEFAULT '',
            ready_at INTEGER NOT NULL,
            punch_at INTEGER NOT NULL,
            expires_at INTEGER NOT NULL,
            PRIMARY KEY (session_id, role, peer_id)
          );
        `);
      }
    } catch {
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

  cleanup(now) {
    this.sql.exec("DELETE FROM session_state WHERE expires_at <= ?", now);
    this.sql.exec("DELETE FROM peer_candidates WHERE expires_at <= ?", now);
    this.sql.exec("DELETE FROM candidates WHERE expires_at <= ?", now);
    this.sql.exec("DELETE FROM session_signals WHERE expires_at <= ?", now);
  }

  clearSession(sessionId) {
    this.sql.exec("DELETE FROM session_state WHERE session_id = ?", sessionId);
    this.sql.exec("DELETE FROM peer_candidates WHERE session_id = ?", sessionId);
    this.sql.exec("DELETE FROM candidates WHERE session_id = ?", sessionId);
    this.sql.exec("DELETE FROM session_signals WHERE session_id = ?", sessionId);
  }

  async alarm() {
    const now = Date.now();
    this.cleanup(now);
    let nextExp = null;
    for (const table of ["session_state", "peer_candidates", "candidates", "session_signals"]) {
      const rows = this.sql
        .exec(`SELECT MIN(expires_at) AS next_exp FROM ${table}`)
        .toArray();
      const exp = rows[0]?.next_exp;
      if (exp != null && (nextExp == null || Number(exp) < nextExp)) {
        nextExp = Number(exp);
      }
    }
    if (nextExp != null && this.ctx?.storage?.setAlarm) {
      try {
        await this.ctx.storage.setAlarm(nextExp + 1000);
      } catch {
      }
    }
  }

  checkRateLimit(clientKey, limit, now) {
    const windowMs = 60_000;
    if (this.rateLimits.size > 1000) {
      for (const [key, entry] of this.rateLimits) {
        if (entry.resetAt <= now) this.rateLimits.delete(key);
      }
    }
    const entry = this.rateLimits.get(clientKey);
    if (!entry || entry.resetAt <= now) {
      this.rateLimits.set(clientKey, { count: 1, resetAt: now + windowMs });
      return { allowed: true, retryAfterSec: 0 };
    }
    if (entry.count >= limit) {
      const retryAfterSec = Math.max(1, Math.ceil((entry.resetAt - now) / 1000));
      return { allowed: false, retryAfterSec };
    }
    entry.count += 1;
    return { allowed: true, retryAfterSec: 0 };
  }

  readStateRow(sessionId) {
    const rows = this.sql
      .exec("SELECT state_json, expires_at FROM session_state WHERE session_id = ?", sessionId)
      .toArray();
    const row = rows[0];
    if (!row) return null;
    let state;
    try {
      state = JSON.parse(row.state_json);
    } catch {
      return null;
    }
    if (!state || typeof state !== "object") return null;
    if (!state.candidates || typeof state.candidates !== "object") state.candidates = {};
    if (!state.signals || typeof state.signals !== "object") state.signals = {};
    return state;
  }

  loadState(sessionId, now) {
    const existing = this.readStateRow(sessionId);
    if (existing) return existing;
    const state = { candidates: {}, signals: {} };

    const peerRows = this.sql
      .exec(
        `SELECT role, peer_id, candidates_json, expires_at FROM peer_candidates
         WHERE session_id = ? AND expires_at > ?`,
        sessionId, now
      )
      .toArray();
    for (const row of peerRows) {
      let list;
      try {
        list = JSON.parse(row.candidates_json);
      } catch {
        continue;
      }
      if (!Array.isArray(list)) continue;
      const peers = peerMapFor(state, "candidates", String(row.role || ""), true);
      const peerId = String(row.peer_id || "");
      const items = [];
      for (const item of list) {
        if (!item || typeof item !== "object") continue;
        const type = typeof item.type === "string" ? item.type : "";
        const host = typeof item.host === "string" ? item.host : "";
        const port = Number(item.port);
        const ts = Number.isFinite(Number(item.ts)) ? Number(item.ts) : 0;
        if (!type || !host || !Number.isInteger(port)) continue;
        items.push({ type, host, port, ts });
      }
      if (items.length > 0) {
        peers[peerId] = { expiresAt: Number(row.expires_at), items };
      }
    }

    const legacyRows = this.sql
      .exec(
        `SELECT role, peer_id, type, host, port, ts, expires_at FROM candidates
         WHERE session_id = ? AND expires_at > ?`,
        sessionId, now
      )
      .toArray();
    for (const row of legacyRows) {
      const peers = peerMapFor(state, "candidates", String(row.role || ""), true);
      const peerId = String(row.peer_id || "");
      let entry = peers[peerId];
      if (!entry) {
        entry = { expiresAt: 0, items: [] };
        peers[peerId] = entry;
      }
      const item = {
        type: row.type,
        host: row.host,
        port: Number(row.port),
        ts: Number(row.ts),
      };
      const existingItem = entry.items.find(
        (c) => c.type === item.type && c.host === item.host && c.port === item.port
      );
      if (existingItem) {
        if (item.ts > existingItem.ts) existingItem.ts = item.ts;
      } else {
        entry.items.push(item);
      }
      if (Number(row.expires_at) > entry.expiresAt) entry.expiresAt = Number(row.expires_at);
    }

    const signalRows = this.sql
      .exec(
        `SELECT role, peer_id, ready_at, punch_at, expires_at FROM session_signals
         WHERE session_id = ? AND expires_at > ?`,
        sessionId, now
      )
      .toArray();
    for (const row of signalRows) {
      const peers = peerMapFor(state, "signals", String(row.role || ""), true);
      const peerId = String(row.peer_id || "");
      const existingSignal = peers[peerId];
      if (!existingSignal || Number(row.ready_at) > Number(existingSignal.readyAt)) {
        peers[peerId] = {
          readyAt: Number(row.ready_at),
          punchAt: Number(row.punch_at),
          expiresAt: Number(row.expires_at),
        };
      }
    }

    return state;
  }

  saveState(sessionId, state, now) {
    pruneSessionState(state, now);
    const expiresAt = sessionStateExpiresAt(state);
    if (expiresAt == null) {
      this.sql.exec("DELETE FROM session_state WHERE session_id = ?", sessionId);
      return null;
    }
    this.sql.exec(
      `INSERT INTO session_state (session_id, state_json, expires_at)
       VALUES (?, ?, ?)
       ON CONFLICT(session_id) DO UPDATE SET
         state_json = excluded.state_json,
         expires_at = excluded.expires_at`,
      sessionId, JSON.stringify(state), expiresAt
    );
    return expiresAt;
  }

  prepareCandidates(rawCandidates, now, peerId = "") {
    const maxCandidates = Number(this.env.MAX_CANDIDATES_PER_ROLE || 32);
    const accepted = [];
    const seen = new Set();
    for (const raw of rawCandidates.slice(0, maxCandidates)) {
      const clean = sanitizeCandidate(raw, now);
      if (!clean) continue;
      const dedupeKey = `${clean.type}|${clean.host}|${clean.port}`;
      if (seen.has(dedupeKey)) continue;
      seen.add(dedupeKey);
      accepted.push({ ...clean, ...(peerId ? { peerId } : {}) });
    }
    return accepted;
  }

  applyCandidates(state, role, peerId, accepted, expiresAt) {
    const stored = accepted.map((c) => ({ type: c.type, host: c.host, port: c.port, ts: c.ts }));
    const peers = peerMapFor(state, "candidates", role, true);
    peers[peerId || ""] = { expiresAt, items: stored };
  }

  storeCandidates(sessionId, role, rawCandidates, now, peerId = "") {
    const ttlSeconds = Math.max(60, Number(this.env.SESSION_TTL_SECONDS || DEFAULT_SESSION_TTL_SECONDS));
    const expiresAt = now + ttlSeconds * 1000;
    const accepted = this.prepareCandidates(rawCandidates, now, peerId);
    if (accepted.length === 0) return { accepted, expiresAt };
    const state = this.loadState(sessionId, now);
    this.applyCandidates(state, role, peerId, accepted, expiresAt);
    const savedExpiresAt = this.saveState(sessionId, state, now);
    return { accepted, expiresAt: savedExpiresAt ?? expiresAt };
  }

  getCandidates(sessionId, role, now, peerId = null) {
    const state = this.loadState(sessionId, now);
    const peers = state.candidates?.[role] || {};
    const filterPeer = peerId != null && peerId !== "";
    const byKey = new Map();
    for (const [pid, entry] of Object.entries(peers)) {
      if (filterPeer && pid !== peerId) continue;
      if (!entry || Number(entry.expiresAt) <= now || !Array.isArray(entry.items)) continue;
      for (const item of entry.items) {
        if (!item || typeof item !== "object") continue;
        const type = typeof item.type === "string" ? item.type : "";
        const host = typeof item.host === "string" ? item.host : "";
        const port = Number(item.port);
        const ts = Number.isFinite(Number(item.ts)) ? Number(item.ts) : 0;
        if (!type || !host || !Number.isInteger(port)) continue;
        byKey.set(`${pid}|${type}|${host}|${port}`, {
          type, host, port, ts, peer_id: pid,
        });
      }
    }
    return Array.from(byKey.values()).sort((a, b) => b.ts - a.ts);
  }

  applyReady(state, role, peerId, now) {
    const ttlSeconds = Math.max(60, Number(this.env.SESSION_TTL_SECONDS || DEFAULT_SESSION_TTL_SECONDS));
    const expiresAt = now + ttlSeconds * 1000;
    const punchAtMs = now + PUNCH_LEAD_TIME_MS;
    const peers = peerMapFor(state, "signals", role, true);
    peers[peerId || ""] = { readyAt: now, punchAt: punchAtMs, expiresAt };
    return { punchAtMs, serverNowMs: now, expiresAt };
  }

  recordReady(sessionId, role, now, peerId = "") {
    const state = this.loadState(sessionId, now);
    const ready = this.applyReady(state, role, peerId, now);
    const savedExpiresAt = this.saveState(sessionId, state, now);
    return { ...ready, expiresAt: savedExpiresAt ?? ready.expiresAt };
  }

  getSignals(sessionId, role, now, peerId = null) {
    const state = this.loadState(sessionId, now);
    const peers = state.signals?.[role] || {};
    const filterPeer = peerId != null && peerId !== "";
    const rows = [];
    for (const [pid, entry] of Object.entries(peers)) {
      if (filterPeer && pid !== peerId) continue;
      if (!entry || Number(entry.expiresAt) <= now) continue;
      rows.push({
        peer_id: pid,
        punch_at: Number(entry.punchAt),
        ready_at: Number(entry.readyAt),
      });
    }
    rows.sort((a, b) => b.ready_at - a.ready_at);
    return rows;
  }

  broadcastToRole(targetRole, payload) {
    if (!this.ctx?.getWebSockets) return;
    const msg = JSON.stringify(payload);
    for (const ws of this.ctx.getWebSockets(targetRole)) {
      try {
        ws.send(msg);
      } catch {
      }
    }
  }

  sendJsonSafe(ws, payload) {
    try {
      ws.send(JSON.stringify(payload));
    } catch {
    }
  }

  withTimeout(promise, timeoutMs, operation) {
    return new Promise((resolve, reject) => {
      let settled = false;
      const timer = setTimeout(() => {
        if (settled) return;
        settled = true;
        const err = new Error(`invite operation timed out: ${operation}`);
        err.code = "invite_timeout";
        reject(err);
      }, timeoutMs);
      promise.then(
        (value) => {
          if (settled) return;
          settled = true;
          clearTimeout(timer);
          resolve(value);
        },
        (error) => {
          if (settled) return;
          settled = true;
          clearTimeout(timer);
          reject(error);
        }
      );
    });
  }

  async callInviteShard(shardName, path, method, body, token) {
    if (!this.env?.INVITE_STORE) {
      return { status: 503, ok: false, data: { error: "invite_store_unavailable" } };
    }
    const stub = this.env.INVITE_STORE.get(this.env.INVITE_STORE.idFromName(shardName));
    const headers = { "Content-Type": "application/json" };
    if (token) headers.Authorization = `Bearer ${token}`;
    const request = new Request(`https://internal${path}`, {
      method,
      headers,
      ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
    });
    let resp;
    try {
      resp = await stub.fetch(request);
    } catch {
      return { status: 503, ok: false, data: { error: "invite_store_unavailable" } };
    }
    const text = await resp.text();
    let data = {};
    if (text) {
      try {
        data = JSON.parse(text);
      } catch {
        data = {};
      }
    }
    return { status: resp.status, ok: resp.ok, data };
  }

  async callInviteCodeShard(code, path, method, body, token) {
    const primary = await this.callInviteShard(shardNameForInviteCode(code), path, method, body, token);
    if (primary.status === 404 && primary.data?.error === "not_found") {
      return this.callInviteShard(legacyShardNameForInviteCode(code), path, method, body, token);
    }
    return primary;
  }

  async callInviteCreateShard(code, path, method, body, token) {
    const legacyName = legacyShardNameForInviteCode(code);
    const legacy = await this.callInviteShard(
      legacyName,
      `/api/v1/codes/${encodeURIComponent(code)}`,
      "GET",
      undefined,
      null
    );
    let shardName;
    if (legacy.status === 200 || legacy.status === 410) {
      shardName = legacyName;
    } else if (legacy.status === 404) {
      shardName = shardNameForInviteCode(code);
    } else {
      return legacy;
    }
    return this.callInviteShard(shardName, path, method, body, token);
  }

  enqueueInviteWork(ws, meta, data, requestId, operation) {
    if (this.inviteQueueDepth >= MAX_INVITE_QUEUE_DEPTH) {
      this.sendJsonSafe(ws, inviteErrorFrame(requestId, operation, 429, {
        error: "invite_queue_full",
        message: "Too many pending invite operations.",
      }));
      return;
    }
    this.inviteQueueDepth++;
    const run = async () => {
      try {
        const result = await this.withTimeout(
          this.processInviteFrame(meta, data, requestId, operation),
          INVITE_TIMEOUT_MS,
          operation
        );
        this.sendJsonSafe(ws, result);
      } catch (err) {
        const timedOut = err && err.code === "invite_timeout";
        this.sendJsonSafe(ws, inviteErrorFrame(requestId, operation, timedOut ? 504 : 502, {
          error: timedOut ? "invite_timeout" : "invite_backend_error",
          message: timedOut ? "Invite operation timed out." : "Invite operation failed.",
        }));
      } finally {
        this.inviteQueueDepth = Math.max(0, this.inviteQueueDepth - 1);
      }
    };
    const next = this.inviteQueue.then(run, run);
    this.inviteQueue = next.catch(() => {});
    if (typeof this.ctx?.waitUntil === "function") {
      try {
        this.ctx.waitUntil(this.inviteQueue);
      } catch {
      }
    }
  }

  async processInviteFrame(meta, data, requestId, operation) {
    if (!this.env?.INVITE_STORE) {
      return inviteErrorFrame(requestId, operation, 503, { error: "invite_store_unavailable" });
    }
    const now = Date.now();
    const validToken = validInviteToken(data.deleteToken);

    if (operation === "invite_create") {
      const code = normalizeInviteCode(data.code);
      if (!code) {
        return inviteErrorFrame(requestId, operation, 400, {
          error: "invalid_code_format",
          message: "Short Invite Code must match format XXXX-XXXX.",
        });
      }
      if (!validToken) {
        return inviteErrorFrame(requestId, operation, 400, { error: "invalid_delete_token" });
      }
      const invite = typeof data.invite === "string" ? data.invite.trim() : "";
      if (!invite.startsWith("v1_") || invite.length < 10 || invite.length > Number(this.env.MAX_INVITE_LENGTH || 8192)) {
        return inviteErrorFrame(requestId, operation, 400, { error: "invalid_invite_payload" });
      }
      let sessionId = null;
      if (data.sessionId != null && data.sessionId !== "") {
        if (typeof data.sessionId !== "string" || !SESSION_ID_RE.test(data.sessionId)) {
          return inviteErrorFrame(requestId, operation, 400, { error: "invalid_session_id" });
        }
        sessionId = data.sessionId;
      }
      let ttlSeconds;
      if (data.ttlSeconds != null) {
        ttlSeconds = Number(data.ttlSeconds);
        if (!Number.isFinite(ttlSeconds)) {
          return inviteErrorFrame(requestId, operation, 400, { error: "invalid_ttl" });
        }
      }
      const mode = data.mode === "saved" ? "saved" : "session";
      const leaseSeconds = clampLeaseSeconds(data.leaseSeconds);
      const leaseExpiresAt = now + leaseSeconds * 1000;
      const metadata = data.metadata && typeof data.metadata === "object" && !Array.isArray(data.metadata)
        ? data.metadata
        : {};
      const deleteTokenHash = await sha256Hex(data.deleteToken);
      const clientIpHash = (await sha256Hex(`ip:${meta.clientIp || "unknown"}`)).slice(0, 24);
      const res = await this.callInviteCreateShard(
        code,
        "/internal/codes",
        "POST",
        {
          code,
          invite,
          sessionId,
          deleteTokenHash,
          ...(ttlSeconds !== undefined ? { ttlSeconds } : {}),
          mode,
          metadata,
          leaseExpiresAt,
          clientIpHash,
          requestId: requestId || null,
        },
        null
      );
      if (!res.ok) {
        return inviteErrorFrame(requestId, operation, res.status, res.data);
      }
      const d = res.data || {};
      return {
        type: "invite_created",
        ...(requestId ? { requestId } : {}),
        code: d.code || code,
        sessionId: d.sessionId ?? sessionId,
        createdAt: d.createdAt,
        expiresAt: d.expiresAt,
        ttlSeconds: d.ttlSeconds,
        mode: d.mode || mode,
        leaseExpiresAt: d.leaseExpiresAt ?? leaseExpiresAt,
        ...(d.idempotent ? { idempotent: true } : {}),
      };
    }

    if (operation === "session_end") {
      if (data.code == null || data.code === "") {
        this.clearSession(meta.sessionId);
        return {
          type: "session_ended",
          ...(requestId ? { requestId } : {}),
          ok: true,
          code: null,
          action: null,
        };
      }
      const code = normalizeInviteCode(data.code);
      if (!code) {
        return inviteErrorFrame(requestId, operation, 400, { error: "invalid_code_format" });
      }
      if (!validToken) {
        return inviteErrorFrame(requestId, operation, 400, { error: "invalid_delete_token" });
      }
      const action = data.action === "deactivate" || data.action === "delete"
        ? data.action
        : (data.mode === "saved" ? "deactivate" : "delete");
      const path = `/api/v1/codes/${encodeURIComponent(code)}${action === "deactivate" ? "/deactivate" : ""}`;
      let body;
      if (action === "deactivate") {
        body = {};
        const expected = data.expectedSessionId != null ? data.expectedSessionId : data.sessionId;
        if (expected != null && typeof expected === "string" && expected.trim()) {
          body.expectedSessionId = expected.trim();
        }
      }
      const res = await this.callInviteCodeShard(
        code,
        path,
        action === "deactivate" ? "POST" : "DELETE",
        body,
        data.deleteToken
      );
      this.clearSession(meta.sessionId);
      if (!res.ok) {
        return inviteErrorFrame(requestId, operation, res.status, res.data);
      }
      return {
        ...(res.data && typeof res.data === "object" ? res.data : {}),
        type: "session_ended",
        ...(requestId ? { requestId } : {}),
        ok: true,
        action,
      };
    }

    if (operation === "invite_bind" || operation === "invite_update" || operation === "invite_heartbeat") {
      const code = normalizeInviteCode(data.code);
      if (!code) {
        return inviteErrorFrame(requestId, operation, 400, { error: "invalid_code_format" });
      }
      if (!validToken) {
        return inviteErrorFrame(requestId, operation, 400, { error: "invalid_delete_token" });
      }
      const base = `/api/v1/codes/${encodeURIComponent(code)}`;

      if (operation === "invite_bind") {
        const invite = typeof data.invite === "string" ? data.invite.trim() : "";
        if (!invite.startsWith("v1_") || invite.length < 10 || invite.length > Number(this.env.MAX_INVITE_LENGTH || 8192)) {
          return inviteErrorFrame(requestId, operation, 400, { error: "invalid_invite_payload" });
        }
        let sessionId = null;
        if (data.sessionId != null && data.sessionId !== "") {
          if (typeof data.sessionId !== "string" || !SESSION_ID_RE.test(data.sessionId)) {
            return inviteErrorFrame(requestId, operation, 400, { error: "invalid_session_id" });
          }
          sessionId = data.sessionId;
        }
        const payload = {
          invite,
          leaseSeconds: clampLeaseSeconds(data.leaseSeconds),
        };
        if (sessionId) payload.sessionId = sessionId;
        if (data.metadata && typeof data.metadata === "object" && !Array.isArray(data.metadata)) {
          payload.metadata = data.metadata;
        }
        const res = await this.callInviteCodeShard(code, `${base}/session`, "POST", payload, data.deleteToken);
        if (!res.ok) return inviteErrorFrame(requestId, operation, res.status, res.data);
        return {
          ...res.data,
          type: "invite_bound",
          ...(requestId ? { requestId } : {}),
        };
      }

      if (operation === "invite_update") {
        const metadata = data.metadata && typeof data.metadata === "object" && !Array.isArray(data.metadata)
          ? data.metadata
          : null;
        if (!metadata) {
          return inviteErrorFrame(requestId, operation, 400, { error: "invalid_metadata" });
        }
        const res = await this.callInviteCodeShard(code, `${base}/metadata`, "POST", { metadata }, data.deleteToken);
        if (!res.ok) return inviteErrorFrame(requestId, operation, res.status, res.data);
        return {
          ...res.data,
          type: "invite_updated",
          ...(requestId ? { requestId } : {}),
        };
      }

      let sessionId = null;
      if (data.sessionId != null && data.sessionId !== "") {
        if (typeof data.sessionId !== "string" || !SESSION_ID_RE.test(data.sessionId)) {
          return inviteErrorFrame(requestId, operation, 400, { error: "invalid_session_id" });
        }
        sessionId = data.sessionId;
      }
      const payload = { leaseSeconds: clampLeaseSeconds(data.leaseSeconds) };
      if (sessionId) payload.sessionId = sessionId;
      const res = await this.callInviteCodeShard(code, `${base}/heartbeat`, "POST", payload, data.deleteToken);
      if (!res.ok) return inviteErrorFrame(requestId, operation, res.status, res.data);
      return {
        ...res.data,
        type: "invite_heartbeat_ack",
        ...(requestId ? { requestId } : {}),
      };
    }

    return inviteErrorFrame(requestId, operation, 400, { error: "unsupported_message_type" });
  }

  async handleGuestInit(ws, meta, data, now) {
    if (meta.role !== "guest") {
      this.sendJsonSafe(ws, {
        type: "error",
        error: "guest_init_requires_guest_role",
        message: "guest_init is only valid on a guest signaling socket.",
      });
      return;
    }
    if (!Array.isArray(data.candidates)) {
      this.sendJsonSafe(ws, { type: "error", error: "invalid_guest_init" });
      return;
    }
    const msgPeerId = data.peerId != null ? sanitizePeerId(data.peerId) : (meta.peerId || "");
    if (msgPeerId === null) {
      this.sendJsonSafe(ws, { type: "error", error: "invalid_peer_id" });
      return;
    }
    const ttlSeconds = Math.max(60, Number(this.env.SESSION_TTL_SECONDS || DEFAULT_SESSION_TTL_SECONDS));
    const expiresAt = now + ttlSeconds * 1000;
    const accepted = this.prepareCandidates(data.candidates, now, msgPeerId);
    if (accepted.length === 0) {
      this.sendJsonSafe(ws, { type: "error", error: "no_valid_candidates" });
      return;
    }
    const state = this.loadState(meta.sessionId, now);
    this.applyCandidates(state, "guest", msgPeerId, accepted, expiresAt);
    const ready = this.applyReady(state, "guest", msgPeerId, now);
    const stateExpiresAt = this.saveState(meta.sessionId, state, now);
    await this.scheduleCleanupAlarm((stateExpiresAt ?? ready.expiresAt) + 1000);

    const hostCandidates = this.getCandidates(meta.sessionId, "host", now);
    const hostSignals = this.getSignals(meta.sessionId, "host", now).map((s) => ({
      peerId: s.peer_id || "",
      punchAtMs: Number(s.punch_at),
      readyAtMs: Number(s.ready_at),
    }));

    this.broadcastToRole("host", {
      type: "candidates",
      fromRole: "guest",
      ...(msgPeerId ? { peerId: msgPeerId } : {}),
      candidates: accepted,
      serverNowMs: now,
    });
    this.broadcastToRole("host", {
      type: "punch_at",
      fromRole: "guest",
      ...(msgPeerId ? { peerId: msgPeerId } : {}),
      punchAtMs: ready.punchAtMs,
      serverNowMs: ready.serverNowMs,
    });

    const requestId = sanitizeRequestId(data.requestId);
    this.sendJsonSafe(ws, {
      type: "guest_ready",
      ...(requestId ? { requestId } : {}),
      sessionId: meta.sessionId,
      role: "guest",
      ...(msgPeerId ? { peerId: msgPeerId } : {}),
      peerRole: "host",
      candidates: hostCandidates,
      signals: hostSignals,
      punchAtMs: ready.punchAtMs,
      serverNowMs: ready.serverNowMs,
      expiresAt: ready.expiresAt,
    });
  }

  async handleWebSocketUpgrade(request, sessionId, url) {
    const role = url.searchParams.get("role");
    if (role !== "host" && role !== "guest") {
      return json({ error: "role_query_required", message: "Query param ?role=host|guest is required." }, 400, this.env);
    }
    const peerId = sanitizePeerId(url.searchParams.get("peerId"));
    if (peerId === null) {
      return json({ error: "invalid_peer_id", message: "peerId must match [a-zA-Z0-9_-]{1,64}." }, 400, this.env);
    }
    const upgradeHeader = request.headers.get("Upgrade");
    if (!upgradeHeader || upgradeHeader.toLowerCase() !== "websocket") {
      return json({ error: "upgrade_required", message: "Expected WebSocket upgrade." }, 426, this.env);
    }
    const maxParticipants = Number(this.env.MAX_SESSION_PARTICIPANTS || 32);
    const currentSockets = this.ctx.getWebSockets ? this.ctx.getWebSockets().length : 0;
    if (currentSockets >= maxParticipants) {
      return json({ error: "session_full", message: "Maximum signaling participants reached." }, 429, this.env);
    }

    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    const clientIp = request.headers.get("CF-Connecting-IP") || "unknown";
    this.ctx.acceptWebSocket(server, [role]);
    server.serializeAttachment({ sessionId, role, peerId, clientIp, lastSeq: 0 });

    const now = Date.now();
    const peerRole = role === "host" ? "guest" : "host";
    const existing = this.getCandidates(sessionId, peerRole, now);
    server.send(JSON.stringify({
      type: "welcome",
      sessionId,
      role,
      peerId: peerId || undefined,
      peerRole,
      candidates: existing,
      serverNowMs: now,
      relaysGameData: false,
      capabilities: ["invite_lifecycle", "guest_init", "protocol_ping"],
    }));

    return new Response(null, { status: 101, webSocket: client });
  }

  async webSocketMessage(ws, message) {
    const now = Date.now();
    const meta = ws.deserializeAttachment ? ws.deserializeAttachment() : null;
    if (!meta?.sessionId || !meta?.role) {
      ws.send(JSON.stringify({ type: "error", error: "missing_session_metadata" }));
      return;
    }

    // no binary frames over signaling
    if (typeof message !== "string") {
      ws.send(JSON.stringify({
        type: "error",
        error: "binary_forbidden",
        message: "Binary/game payloads are strictly forbidden on the P2P signaling server.",
      }));
      return;
    }

    const maxBytes = Number(this.env.MAX_WS_MESSAGE_BYTES || 16384);
    if (message.length > maxBytes) {
      ws.send(JSON.stringify({ type: "error", error: "payload_too_large" }));
      return;
    }

    const limit = Number(this.env.RATE_LIMIT_PER_MINUTE || 60);
    const rl = this.checkRateLimit(`ws:${meta.clientIp || "unknown"}`, limit, now);
    if (!rl.allowed) {
      ws.send(JSON.stringify({ type: "error", error: "rate_limited", retryAfterSec: rl.retryAfterSec }));
      return;
    }

    let data;
    try {
      data = JSON.parse(message);
    } catch {
      ws.send(JSON.stringify({ type: "error", error: "invalid_json" }));
      return;
    }

    if (!data || typeof data !== "object" || !ALLOWED_WS_TYPES.has(data.type)) {
      ws.send(JSON.stringify({
        type: "error",
        error: "unsupported_message_type",
        message: "Only signaling, invite lifecycle, and guest_init messages are permitted.",
      }));
      return;
    }

    if (data.seq != null) {
      const seq = Number(data.seq);
      const lastSeq = this.socketSeq.get(ws) ?? Number(meta.lastSeq || 0);
      if (!Number.isInteger(seq) || seq <= lastSeq) {
        ws.send(JSON.stringify({ type: "error", error: "replayed_sequence" }));
        return;
      }
      this.socketSeq.set(ws, seq);
    }

    const peerRole = meta.role === "host" ? "guest" : "host";

    if (data.type === "ping") {
      ws.send(JSON.stringify({ type: "pong", ts: now, serverNowMs: now }));
      return;
    }

    if (data.type === "guest_init") {
      await this.handleGuestInit(ws, meta, data, now);
      return;
    }

    if (INVITE_WS_TYPES.has(data.type)) {
      const requestId = sanitizeRequestId(data.requestId);
      if (requestId === null) {
        ws.send(JSON.stringify(inviteErrorFrame("", data.type, 400, { error: "invalid_request_id" })));
        return;
      }
      if (meta.role !== "host") {
        ws.send(JSON.stringify(inviteErrorFrame(requestId, data.type, 403, {
          error: "forbidden",
          message: "Invite lifecycle frames are only accepted on host signaling sockets.",
        })));
        return;
      }
      this.enqueueInviteWork(ws, meta, data, requestId, data.type);
      return;
    }

    const msgPeerId = data.peerId != null ? sanitizePeerId(data.peerId) : (meta.peerId || "");
    if (msgPeerId === null) {
      ws.send(JSON.stringify({ type: "error", error: "invalid_peer_id" }));
      return;
    }

    if (data.type === "candidate" || data.type === "candidates") {
      const list = data.type === "candidate" ? [data.candidate] : (Array.isArray(data.candidates) ? data.candidates : []);
      const { accepted, expiresAt } = this.storeCandidates(meta.sessionId, meta.role, list, now, msgPeerId);
      if (accepted.length === 0) {
        ws.send(JSON.stringify({ type: "error", error: "no_valid_candidates" }));
        return;
      }
      await this.scheduleCleanupAlarm(expiresAt + 1000);
      ws.send(JSON.stringify({ type: "ack", stored: accepted.length, expiresAt, serverNowMs: now }));
      this.broadcastToRole(peerRole, {
        type: "candidates",
        fromRole: meta.role,
        ...(msgPeerId ? { peerId: msgPeerId } : {}),
        candidates: accepted,
        serverNowMs: now,
      });
      return;
    }

    if (data.type === "ready") {
      const { punchAtMs, serverNowMs, expiresAt } = this.recordReady(meta.sessionId, meta.role, now, msgPeerId);
      await this.scheduleCleanupAlarm(expiresAt + 1000);
      const signal = {
        type: "punch_at",
        fromRole: meta.role,
        ...(msgPeerId ? { peerId: msgPeerId } : {}),
        punchAtMs,
        serverNowMs,
      };
      ws.send(JSON.stringify(signal));
      this.broadcastToRole(peerRole, signal);
    }
  }

  async webSocketClose(ws) {
    try {
      ws.close(1000, "closed");
    } catch {
    }
  }

  async fetch(request) {
    const url = new URL(request.url);
    const now = Date.now();

    const wsMatch = url.pathname.match(/^\/api\/v1\/sessions\/([a-zA-Z0-9_-]{6,64})\/ws$/);
    if (wsMatch) {
      return this.handleWebSocketUpgrade(request, wsMatch[1], url);
    }

    const readyMatch = url.pathname.match(/^\/api\/v1\/sessions\/([a-zA-Z0-9_-]{6,64})\/ready$/);
    if (readyMatch && request.method === "POST") {
      const sessionId = readyMatch[1];
      const limit = Number(this.env.RATE_LIMIT_PER_MINUTE || 60);
      const clientIp = request.headers.get("CF-Connecting-IP") || "unknown";
      const rl = this.checkRateLimit(`sig:${clientIp}`, limit, now);
      if (!rl.allowed) {
        return json({ error: "rate_limited", retryAfterSec: rl.retryAfterSec }, 429, this.env, {
          "Retry-After": String(rl.retryAfterSec),
        });
      }
      let body;
      try {
        body = await request.json();
      } catch {
        return json({ error: "invalid_json" }, 400, this.env);
      }
      const role = body?.role === "host" ? "host" : (body?.role === "guest" ? "guest" : null);
      if (!role) {
        return json({ error: "invalid_role", message: "role must be 'host' or 'guest'." }, 400, this.env);
      }
      const peerId = sanitizePeerId(body?.peerId);
      if (peerId === null) {
        return json({ error: "invalid_peer_id", message: "peerId must match [a-zA-Z0-9_-]{1,64}." }, 400, this.env);
      }
      const { punchAtMs, serverNowMs, expiresAt } = this.recordReady(sessionId, role, now, peerId);
      await this.scheduleCleanupAlarm(expiresAt + 1000);
      const peerRole = role === "host" ? "guest" : "host";
      this.broadcastToRole(peerRole, {
        type: "punch_at",
        fromRole: role,
        ...(peerId ? { peerId } : {}),
        punchAtMs,
        serverNowMs,
      });
      return json({
        sessionId,
        role,
        ...(peerId ? { peerId } : {}),
        punchAtMs,
        serverNowMs,
        expiresAt,
      }, 200, this.env);
    }

    const match = url.pathname.match(/^\/api\/v1\/sessions\/([a-zA-Z0-9_-]{6,64})\/candidates$/);
    if (!match) {
      return json({ error: "not_found" }, 404, this.env);
    }
    const sessionId = match[1];
    const limit = Number(this.env.RATE_LIMIT_PER_MINUTE || 60);
    const clientIp = request.headers.get("CF-Connecting-IP") || "unknown";

    if (request.method === "POST") {
      const rl = this.checkRateLimit(`sig:${clientIp}`, limit, now);
      if (!rl.allowed) {
        return json({ error: "rate_limited", retryAfterSec: rl.retryAfterSec }, 429, this.env, {
          "Retry-After": String(rl.retryAfterSec),
        });
      }

      let body;
      try {
        body = await request.json();
      } catch {
        return json({ error: "invalid_json" }, 400, this.env);
      }

      const role = body?.role === "host" ? "host" : (body?.role === "guest" ? "guest" : null);
      if (!role || !Array.isArray(body?.candidates)) {
        return json({ error: "invalid_signaling_payload" }, 400, this.env);
      }
      const allowedKeys = new Set(["role", "candidates", "peerId"]);
      for (const k of Object.keys(body)) {
        if (!allowedKeys.has(k)) {
          return json({
            error: "forbidden_payload_field",
            message: `Unexpected field '${k}'. Only 'role', 'candidates', and optional 'peerId' are allowed.`,
          }, 400, this.env);
        }
      }
      const peerId = sanitizePeerId(body?.peerId);
      if (peerId === null) {
        return json({ error: "invalid_peer_id", message: "peerId must match [a-zA-Z0-9_-]{1,64}." }, 400, this.env);
      }

      const { accepted, expiresAt } = this.storeCandidates(sessionId, role, body.candidates, now, peerId);
      if (accepted.length > 0) {
        await this.scheduleCleanupAlarm(expiresAt + 1000);
        const peerRole = role === "host" ? "guest" : "host";
        this.broadcastToRole(peerRole, {
          type: "candidates",
          fromRole: role,
          ...(peerId ? { peerId } : {}),
          candidates: accepted,
          serverNowMs: now,
        });
      }
      return json({
        stored: accepted.length,
        rejected: body.candidates.length - accepted.length,
        sessionId,
        role,
        ...(peerId ? { peerId } : {}),
        serverNowMs: now,
        expiresAt,
      }, 200, this.env);
    }

    if (request.method === "GET") {
      const rl = this.checkRateLimit(`sig-get:${clientIp}`, limit * 2, now);
      if (!rl.allowed) {
        return json({ error: "rate_limited", retryAfterSec: rl.retryAfterSec }, 429, this.env, {
          "Retry-After": String(rl.retryAfterSec),
        });
      }
      const role = url.searchParams.get("role");
      if (role !== "host" && role !== "guest") {
        return json({ error: "role_query_required" }, 400, this.env);
      }
      const peerId = sanitizePeerId(url.searchParams.get("peerId"));
      if (peerId === null) {
        return json({ error: "invalid_peer_id", message: "peerId must match [a-zA-Z0-9_-]{1,64}." }, 400, this.env);
      }
      const rows = this.getCandidates(sessionId, role, now, peerId || null);
      const signalRows = this.getSignals(sessionId, role, now, peerId || null);
      return json({
        sessionId,
        role,
        ...(peerId ? { peerId } : {}),
        candidates: rows,
        punchAtMs: signalRows[0] ? Number(signalRows[0].punch_at) : null,
        signals: signalRows.map((s) => ({
          peerId: s.peer_id || "",
          punchAtMs: Number(s.punch_at),
          readyAtMs: Number(s.ready_at),
        })),
        serverNowMs: now,
      }, 200, this.env);
    }

    if (request.method === "DELETE") {
      this.clearSession(sessionId);
      return json({ deleted: true, sessionId }, 200, this.env);
    }

    return json({ error: "method_not_allowed" }, 405, this.env);
  }
}

async function handleRequest(request, env) {
  const url = new URL(request.url);
  if (request.method === "OPTIONS") {
    return new Response(null, { status: 204, headers: corsHeaders(env) });
  }
  if (url.pathname === "/health" || url.pathname === "/") {
    return json({
      service: "e4all-p2p-signaling-worker",
      version: "1.2.0",
      status: "ok",
      relaysGameData: false,
      isStunServer: false,
      supportsWebSocket: true,
      hibernation: true,
    }, 200, env);
  }
  const match = url.pathname.match(/^\/api\/v1\/sessions\/([a-zA-Z0-9_-]{6,64})\/(candidates|ready|ws)$/);
  if (match) {
    const sessionId = match[1];
    if (!SESSION_ID_RE.test(sessionId)) {
      return json({ error: "invalid_session_id" }, 400, env);
    }
    const id = env.SIGNALING_STORE.idFromName(sessionId);
    const stub = env.SIGNALING_STORE.get(id);
    return stub.fetch(request);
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
        message: "Signaling service is temporarily unavailable. Please try again shortly.",
      }, 503, env);
    }
  },
};
