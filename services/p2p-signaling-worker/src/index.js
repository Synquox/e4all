
const ALLOWED_TYPES = new Set([
  "LAN",
  "IPV6_GLOBAL",
  "IPV4_PUBLIC",
  "IPV4_PCP",
  "IPV4_NAT_PMP",
  "IPV4_UPNP",
  "IPV4_STUN",
]);

const ALLOWED_WS_TYPES = new Set(["candidate", "candidates", "ready", "ping"]);
const SESSION_ID_RE = /^[a-zA-Z0-9_-]{6,64}$/;
const PEER_ID_RE = /^[a-zA-Z0-9_-]{1,64}$/;
const PUNCH_LEAD_TIME_MS = 1200;

export function sanitizePeerId(raw) {
  if (raw == null || raw === "") return "";
  if (typeof raw !== "string") return null;
  const trimmed = raw.trim();
  if (!trimmed) return "";
  return PEER_ID_RE.test(trimmed) ? trimmed : null;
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

export class SignalingSession {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
    this.sql = ctx.storage.sql;
    this.sql.exec(`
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
      CREATE INDEX IF NOT EXISTS idx_candidates_expires_at ON candidates(expires_at);
      CREATE TABLE IF NOT EXISTS session_signals (
        session_id TEXT NOT NULL,
        role TEXT NOT NULL,
        peer_id TEXT NOT NULL DEFAULT '',
        ready_at INTEGER NOT NULL,
        punch_at INTEGER NOT NULL,
        expires_at INTEGER NOT NULL,
        PRIMARY KEY (session_id, role, peer_id)
      );
      CREATE TABLE IF NOT EXISTS rate_limits (
        bucket TEXT PRIMARY KEY,
        count INTEGER NOT NULL,
        reset_at INTEGER NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_rate_limits_reset_at ON rate_limits(reset_at);
    `);
    this.ensurePeerIdSchema();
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
          CREATE INDEX IF NOT EXISTS idx_candidates_expires_at ON candidates(expires_at);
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
    this.sql.exec("DELETE FROM candidates WHERE expires_at <= ?", now);
    this.sql.exec("DELETE FROM session_signals WHERE expires_at <= ?", now);
    this.sql.exec("DELETE FROM rate_limits WHERE reset_at <= ?", now);
  }

  async alarm() {
    const now = Date.now();
    this.cleanup(now);
    const nextRows = this.sql
      .exec("SELECT MIN(expires_at) AS next_exp FROM candidates")
      .toArray();
    const nextExp = nextRows[0]?.next_exp;
    if (nextExp != null) {
      await this.scheduleCleanupAlarm(Number(nextExp) + 1000);
    }
  }

  checkRateLimit(clientKey, limit, now) {
    const windowMs = 60_000;
    const rows = this.sql
      .exec("SELECT count, reset_at FROM rate_limits WHERE bucket = ?", clientKey)
      .toArray();
    if (rows.length === 0 || Number(rows[0].reset_at) <= now) {
      this.sql.exec(
        "INSERT OR REPLACE INTO rate_limits (bucket, count, reset_at) VALUES (?, ?, ?)",
        clientKey, 1, now + windowMs
      );
      return { allowed: true, retryAfterSec: 0 };
    }
    if (Number(rows[0].count) >= limit) {
      const retryAfterSec = Math.max(1, Math.ceil((Number(rows[0].reset_at) - now) / 1000));
      return { allowed: false, retryAfterSec };
    }
    this.sql.exec("UPDATE rate_limits SET count = count + 1 WHERE bucket = ?", clientKey);
    return { allowed: true, retryAfterSec: 0 };
  }

  storeCandidates(sessionId, role, rawCandidates, now, peerId = "") {
    const maxCandidates = Number(this.env.MAX_CANDIDATES_PER_ROLE || 32);
    const ttlSeconds = Math.max(60, Number(this.env.SESSION_TTL_SECONDS || 900));
    const expiresAt = now + ttlSeconds * 1000;

    const accepted = [];
    for (const raw of rawCandidates.slice(0, maxCandidates)) {
      const clean = sanitizeCandidate(raw, now);
      if (!clean) continue;
      this.sql.exec(
        `INSERT OR REPLACE INTO candidates
         (session_id, role, peer_id, type, host, port, ts, expires_at)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?)`,
        sessionId, role, peerId, clean.type, clean.host, clean.port, clean.ts, expiresAt
      );
      accepted.push({ ...clean, ...(peerId ? { peerId } : {}) });
    }
    return { accepted, expiresAt };
  }

  getCandidates(sessionId, role, now, peerId = null) {
    if (peerId != null && peerId !== "") {
      return this.sql
        .exec(
          `SELECT type, host, port, ts, peer_id FROM candidates
           WHERE session_id = ? AND role = ? AND peer_id = ? AND expires_at > ?
           ORDER BY ts DESC`,
          sessionId, role, peerId, now
        )
        .toArray();
    }
    return this.sql
      .exec(
        `SELECT type, host, port, ts, peer_id FROM candidates
         WHERE session_id = ? AND role = ? AND expires_at > ?
         ORDER BY ts DESC`,
        sessionId, role, now
      )
      .toArray();
  }

  recordReady(sessionId, role, now, peerId = "") {
    const ttlSeconds = Math.max(60, Number(this.env.SESSION_TTL_SECONDS || 900));
    const expiresAt = now + ttlSeconds * 1000;
    const punchAtMs = now + PUNCH_LEAD_TIME_MS;
    this.sql.exec(
      `INSERT OR REPLACE INTO session_signals (session_id, role, peer_id, ready_at, punch_at, expires_at)
       VALUES (?, ?, ?, ?, ?, ?)`,
      sessionId, role, peerId, now, punchAtMs, expiresAt
    );
    return { punchAtMs, serverNowMs: now, expiresAt };
  }

  getSignals(sessionId, role, now, peerId = null) {
    if (peerId != null && peerId !== "") {
      return this.sql
        .exec(
          `SELECT peer_id, punch_at, ready_at FROM session_signals
           WHERE session_id = ? AND role = ? AND peer_id = ? AND expires_at > ?
           ORDER BY ready_at DESC`,
          sessionId, role, peerId, now
        )
        .toArray();
    }
    return this.sql
      .exec(
        `SELECT peer_id, punch_at, ready_at FROM session_signals
         WHERE session_id = ? AND role = ? AND expires_at > ?
         ORDER BY ready_at DESC`,
        sessionId, role, now
      )
      .toArray();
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
    const maxParticipants = Number(this.env.MAX_SESSION_PARTICIPANTS || 16);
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
    }));

    return new Response(null, { status: 101, webSocket: client });
  }

  async webSocketMessage(ws, message) {
    const now = Date.now();
    this.cleanup(now);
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

    const maxBytes = Number(this.env.MAX_WS_MESSAGE_BYTES || 4096);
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
        message: "Only candidate, candidates, ready, and ping signaling messages are permitted.",
      }));
      return;
    }

    if (data.seq != null) {
      const seq = Number(data.seq);
      if (!Number.isInteger(seq) || seq <= (meta.lastSeq || 0)) {
        ws.send(JSON.stringify({ type: "error", error: "replayed_sequence" }));
        return;
      }
      meta.lastSeq = seq;
      if (ws.serializeAttachment) ws.serializeAttachment(meta);
    }

    const peerRole = meta.role === "host" ? "guest" : "host";

    if (data.type === "ping") {
      ws.send(JSON.stringify({ type: "pong", ts: now, serverNowMs: now }));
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
      await this.scheduleCleanupAlarm(expiresAt + 1000);
      if (accepted.length === 0) {
        ws.send(JSON.stringify({ type: "error", error: "no_valid_candidates" }));
        return;
      }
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
    this.cleanup(now);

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
      await this.scheduleCleanupAlarm(expiresAt + 1000);
      if (accepted.length > 0) {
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
      this.sql.exec("DELETE FROM candidates WHERE session_id = ?", sessionId);
      this.sql.exec("DELETE FROM session_signals WHERE session_id = ?", sessionId);
      return json({ deleted: true, sessionId }, 200, this.env);
    }

    return json({ error: "method_not_allowed" }, 405, this.env);
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: corsHeaders(env) });
    }
    if (url.pathname === "/health" || url.pathname === "/") {
      return json({
        service: "e4all-p2p-signaling-worker",
        version: "1.1.0",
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
  },
};
