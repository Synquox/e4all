import test from "node:test";
import assert from "node:assert/strict";
import worker, { SignalingSession, sanitizeCandidate } from "../src/index.js";

function createFakeSql() {
  const sessionState = new Map();
  const candidates = new Map();
  const peerCandidates = new Map();
  const signals = new Map();
  let writeCount = 0;
  const change = (n) => { writeCount += n; };
  return {
    sessionState,
    candidates,
    peerCandidates,
    signals,
    get writeCount() { return writeCount; },
    resetWrites() { writeCount = 0; },
    exec(query, ...params) {
      const q = query.trim().replace(/\s+/g, " ").toUpperCase();
      if (q.startsWith("CREATE TABLE") || q.startsWith("CREATE INDEX") || q.startsWith("PRAGMA")) {
        return { toArray: () => [] };
      }
      if (q.startsWith("INSERT INTO SESSION_STATE")) {
        const [session_id, state_json, expires_at] = params;
        sessionState.set(session_id, { session_id, state_json, expires_at });
        change(1);
        return { toArray: () => [] };
      }
      if (q.startsWith("SELECT STATE_JSON, EXPIRES_AT FROM SESSION_STATE WHERE SESSION_ID =")) {
        const row = sessionState.get(params[0]);
        return { toArray: () => (row ? [{ state_json: row.state_json, expires_at: row.expires_at }] : []) };
      }
      if (q.startsWith("DELETE FROM SESSION_STATE WHERE EXPIRES_AT <=")) {
        const cutoff = params[0];
        let removed = 0;
        for (const [k, v] of sessionState) {
          if (v.expires_at <= cutoff) {
            sessionState.delete(k);
            removed++;
          }
        }
        change(removed);
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM SESSION_STATE WHERE SESSION_ID =")) {
        if (sessionState.delete(params[0])) change(1);
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM PEER_CANDIDATES WHERE EXPIRES_AT <=")) {
        const cutoff = params[0];
        let removed = 0;
        for (const [k, v] of peerCandidates) {
          if (v.expires_at <= cutoff) {
            peerCandidates.delete(k);
            removed++;
          }
        }
        change(removed);
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM PEER_CANDIDATES WHERE SESSION_ID =")) {
        let removed = 0;
        for (const [k, v] of peerCandidates) {
          if (v.session_id === params[0]) {
            peerCandidates.delete(k);
            removed++;
          }
        }
        change(removed);
        return { toArray: () => [] };
      }
      if (q.startsWith("INSERT OR REPLACE INTO PEER_CANDIDATES")) {
        const [session_id, role, peer_id, candidates_json, expires_at] = params;
        peerCandidates.set(`${session_id}|${role}|${peer_id}`, {
          session_id, role, peer_id, candidates_json, expires_at,
        });
        change(1);
        return { toArray: () => [] };
      }
      if (q.startsWith("SELECT ROLE, PEER_ID, CANDIDATES_JSON, EXPIRES_AT FROM PEER_CANDIDATES")) {
        const [session_id, now] = params;
        const rows = Array.from(peerCandidates.values())
          .filter((r) => r.session_id === session_id && r.expires_at > now)
          .map(({ role, peer_id, candidates_json, expires_at }) => ({ role, peer_id, candidates_json, expires_at }));
        return { toArray: () => rows };
      }
      if (q.startsWith("DELETE FROM CANDIDATES WHERE EXPIRES_AT <=")) {
        const cutoff = params[0];
        let removed = 0;
        for (const [k, v] of candidates) {
          if (v.expires_at <= cutoff) {
            candidates.delete(k);
            removed++;
          }
        }
        change(removed);
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM SESSION_SIGNALS WHERE EXPIRES_AT <=")) {
        const cutoff = params[0];
        let removed = 0;
        for (const [k, v] of signals) {
          if (v.expires_at <= cutoff) {
            signals.delete(k);
            removed++;
          }
        }
        change(removed);
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM CANDIDATES WHERE SESSION_ID =")) {
        let removed = 0;
        for (const [k, v] of candidates) {
          if (v.session_id === params[0]) {
            candidates.delete(k);
            removed++;
          }
        }
        change(removed);
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM SESSION_SIGNALS WHERE SESSION_ID =")) {
        let removed = 0;
        for (const [k, v] of signals) {
          if (v.session_id === params[0]) {
            signals.delete(k);
            removed++;
          }
        }
        change(removed);
        return { toArray: () => [] };
      }
      if (q.startsWith("INSERT OR REPLACE INTO CANDIDATES")) {
        const [session_id, role, peer_id, type, host, port, ts, expires_at] = params;
        const key = `${session_id}|${role}|${peer_id}|${type}|${host}|${port}`;
        candidates.set(key, { session_id, role, peer_id, type, host, port, ts, expires_at });
        change(1);
        return { toArray: () => [] };
      }
      if (q.startsWith("SELECT ROLE, PEER_ID, TYPE, HOST, PORT, TS, EXPIRES_AT FROM CANDIDATES")) {
        const [session_id, now] = params;
        const rows = Array.from(candidates.values())
          .filter((r) => r.session_id === session_id && r.expires_at > now)
          .map(({ role, peer_id, type, host, port, ts, expires_at }) => ({
            role, peer_id, type, host, port, ts, expires_at,
          }));
        return { toArray: () => rows };
      }
      if (q.startsWith("INSERT OR REPLACE INTO SESSION_SIGNALS")) {
        const [session_id, role, peer_id, ready_at, punch_at, expires_at] = params;
        signals.set(`${session_id}|${role}|${peer_id}`, { session_id, role, peer_id, ready_at, punch_at, expires_at });
        change(1);
        return { toArray: () => [] };
      }
      if (q.startsWith("SELECT ROLE, PEER_ID, READY_AT, PUNCH_AT, EXPIRES_AT FROM SESSION_SIGNALS")) {
        const [session_id, now] = params;
        const rows = Array.from(signals.values())
          .filter((r) => r.session_id === session_id && r.expires_at > now)
          .map(({ role, peer_id, ready_at, punch_at, expires_at }) => ({
            role, peer_id, ready_at, punch_at, expires_at,
          }));
        return { toArray: () => rows };
      }
      if (q.startsWith("SELECT MIN(EXPIRES_AT) AS NEXT_EXP FROM SESSION_STATE")) {
        let min = null;
        for (const v of sessionState.values()) {
          if (min === null || v.expires_at < min) min = v.expires_at;
        }
        return { toArray: () => [{ next_exp: min }] };
      }
      if (q.startsWith("SELECT MIN(EXPIRES_AT) AS NEXT_EXP FROM PEER_CANDIDATES")) {
        let min = null;
        for (const v of peerCandidates.values()) {
          if (min === null || v.expires_at < min) min = v.expires_at;
        }
        return { toArray: () => [{ next_exp: min }] };
      }
      if (q.startsWith("SELECT MIN(EXPIRES_AT) AS NEXT_EXP FROM CANDIDATES")) {
        let min = null;
        for (const v of candidates.values()) {
          if (min === null || v.expires_at < min) min = v.expires_at;
        }
        return { toArray: () => [{ next_exp: min }] };
      }
      if (q.startsWith("SELECT MIN(EXPIRES_AT) AS NEXT_EXP FROM SESSION_SIGNALS")) {
        let min = null;
        for (const v of signals.values()) {
          if (min === null || v.expires_at < min) min = v.expires_at;
        }
        return { toArray: () => [{ next_exp: min }] };
      }
      throw new Error(`Unhandled SQL in fake: ${query}`);
    },
  };
}

function createFakeSocket(meta) {
  const sent = [];
  let attachment = meta;
  return {
    sent,
    send(msg) { sent.push(JSON.parse(msg)); },
    close() {},
    serializeAttachment(v) { attachment = v; },
    deserializeAttachment() { return attachment; },
  };
}

async function testSha256Hex(value) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return Array.from(new Uint8Array(digest)).map((b) => b.toString(16).padStart(2, "0")).join("");
}

function createFakeInviteStore() {
  const shards = new Map();
  const calls = [];
  const records = new Map();
  function shardFor(name) {
    if (!shards.has(name)) {
      shards.set(name, {
        async fetch(request) {
          const url = new URL(request.url);
          const method = request.method;
          const auth = request.headers.get("Authorization") || "";
          const token = auth.startsWith("Bearer ") ? auth.slice(7) : "";
          let body = null;
          if (method !== "GET" && method !== "DELETE") {
            try {
              body = await request.clone().json();
            } catch {
              body = null;
            }
          }
          calls.push({ shard: name, path: url.pathname, method, token, body, headers: request.headers });
          let code = null;
          let suffix = null;
          if (url.pathname === "/internal/codes") {
            code = body?.code || null;
            suffix = "create";
          } else {
            const m = url.pathname.match(/^\/api\/v1\/codes\/([^/]+)(?:\/([^/]+))?$/);
            if (m) {
              code = decodeURIComponent(m[1]);
              suffix = m[2] || (method === "GET" ? "get" : "delete");
            }
          }
          if (!code) return new Response(JSON.stringify({ error: "not_found" }), { status: 404 });
          if (suffix === "create") {
            if (!body?.deleteTokenHash || !/^[0-9a-f]{64}$/.test(body.deleteTokenHash)) {
              return new Response(JSON.stringify({ error: "invalid_delete_token_hash" }), { status: 400 });
            }
            const existing = records.get(code);
            if (existing) {
              if (body.requestId && existing.requestId === body.requestId && existing.deleteTokenHash === body.deleteTokenHash) {
                return new Response(JSON.stringify({
                  code,
                  sessionId: existing.sessionId,
                  createdAt: existing.createdAt,
                  expiresAt: existing.expiresAt,
                  ttlSeconds: existing.ttlSeconds,
                  mode: existing.mode,
                  leaseExpiresAt: existing.leaseExpiresAt,
                  requestId: body.requestId,
                  idempotent: true,
                }), { status: 200, headers: { "Content-Type": "application/json" } });
              }
              return new Response(JSON.stringify({ error: "code_collision" }), { status: 409 });
            }
            const now = Date.now();
            const ttlSeconds = Math.min(86400, Math.max(60, Number(body.ttlSeconds || 3600)));
            const record = {
              code,
              deleteTokenHash: body.deleteTokenHash,
              sessionId: body.sessionId || null,
              invite: body.invite,
              mode: body.mode || "session",
              metadata: body.metadata || {},
              requestId: body.requestId || null,
              createdAt: now,
              expiresAt: now + ttlSeconds * 1000,
              ttlSeconds,
              leaseExpiresAt: body.leaseExpiresAt || null,
              active: true,
            };
            records.set(code, record);
            return new Response(JSON.stringify({
              code,
              sessionId: record.sessionId,
              createdAt: record.createdAt,
              expiresAt: record.expiresAt,
              ttlSeconds: record.ttlSeconds,
              mode: record.mode,
              leaseExpiresAt: record.leaseExpiresAt,
              requestId: record.requestId,
            }), { status: 201, headers: { "Content-Type": "application/json" } });
          }
          const record = records.get(code);
          if (!record) return new Response(JSON.stringify({ error: "not_found" }), { status: 404 });
          if (suffix === "get") {
            return new Response(JSON.stringify({
              code,
              active: record.active,
              offline: !record.active,
              status: record.active ? "active" : "offline",
              invite: record.active ? record.invite : null,
              sessionId: record.active ? record.sessionId : null,
              createdAt: record.createdAt,
              expiresAt: record.expiresAt,
              mode: record.mode,
              metadata: record.metadata,
            }), { status: 200 });
          }
          const incomingHash = token ? await testSha256Hex(token) : "";
          if (!token || incomingHash !== record.deleteTokenHash) {
            return new Response(JSON.stringify({ error: token ? "forbidden" : "unauthorized" }), { status: token ? 403 : 401 });
          }
          if (suffix === "session") {
            record.invite = body?.invite || record.invite;
            record.sessionId = body?.sessionId || null;
            record.leaseExpiresAt = Date.now() + Number(body?.leaseSeconds || 180) * 1000;
            if (body?.metadata) record.metadata = body.metadata;
            return new Response(JSON.stringify({
              code,
              active: true,
              offline: false,
              status: "active",
              invite: record.invite,
              sessionId: record.sessionId,
              createdAt: record.createdAt,
              expiresAt: record.expiresAt,
              mode: record.mode,
              metadata: record.metadata,
              leaseExpiresAt: record.leaseExpiresAt,
            }), { status: 200 });
          }
          if (suffix === "metadata") {
            record.metadata = body?.metadata || {};
            return new Response(JSON.stringify({
              code, metadata: record.metadata, expiresAt: record.expiresAt,
            }), { status: 200 });
          }
          if (suffix === "heartbeat") {
            record.leaseExpiresAt = Date.now() + Number(body?.leaseSeconds || 180) * 1000;
            return new Response(JSON.stringify({
              code, active: true, leaseExpiresAt: record.leaseExpiresAt,
            }), { status: 200 });
          }
          if (suffix === "deactivate") {
            if (body?.expectedSessionId && record.sessionId && body.expectedSessionId !== record.sessionId) {
              return new Response(JSON.stringify({ error: "session_mismatch" }), { status: 409 });
            }
            record.active = false;
            record.invite = null;
            record.sessionId = null;
            return new Response(JSON.stringify({
              code, active: false, offline: true, status: "offline", invite: null, sessionId: null,
              createdAt: record.createdAt, expiresAt: record.expiresAt, mode: record.mode, metadata: record.metadata,
              deactivated: true,
            }), { status: 200 });
          }
          if (suffix === "delete" && method === "DELETE") {
            records.delete(code);
            return new Response(JSON.stringify({ deleted: true, code }), { status: 200 });
          }
          return new Response(JSON.stringify({ error: "not_found" }), { status: 404 });
        },
      });
    }
    return shards.get(name);
  }
  return {
    env: {
      idFromName(name) { return name; },
      get(name) { return shardFor(name); },
    },
    calls,
    records,
  };
}

function createTestEnv(overrides = {}) {
  const objects = new Map();
  const env = {
    SESSION_TTL_SECONDS: "900",
    MAX_CANDIDATES_PER_ROLE: "32",
    MAX_WS_MESSAGE_BYTES: "16384",
    MAX_SESSION_PARTICIPANTS: "32",
    RATE_LIMIT_PER_MINUTE: "60",
    ALLOWED_ORIGINS: "*",
    ...overrides,
    SIGNALING_STORE: {
      idFromName(name) { return name; },
      get(id) {
        if (!objects.has(id)) {
          const sql = createFakeSql();
          const sockets = new Map();
          let alarmAt = null;
          const pending = [];
          const ctx = {
            storage: {
              sql,
              async getAlarm() { return alarmAt; },
              async setAlarm(ts) { alarmAt = ts; },
            },
            waitUntil(p) { pending.push(p); },
            getWebSockets(tag) {
              if (!tag) return Array.from(sockets.keys());
              return Array.from(sockets.entries()).filter(([, t]) => t === tag).map(([s]) => s);
            },
            acceptWebSocket(s, tags) {
              sockets.set(s, tags[0]);
            },
          };
          objects.set(id, {
            instance: new SignalingSession(ctx, env),
            sql,
            sockets,
            pending,
            getAlarm: () => alarmAt,
          });
        }
        return objects.get(id).instance;
      },
    },
  };
  return { env, objects };
}

test("health reports signaling-only and no game relay / no STUN", async () => {
  const { env } = createTestEnv();
  const res = await worker.fetch(new Request("https://signal.test/health"), env);
  assert.equal(res.status, 200);
  const body = await res.json();
  assert.equal(body.service, "e4all-p2p-signaling-worker");
  assert.equal(body.relaysGameData, false);
  assert.equal(body.isStunServer, false);
  assert.equal(body.supportsWebSocket, true);
});

test("candidate validation rejects malformed, unspecified, multicast, and bad ports", () => {
  const now = Date.now();
  assert.ok(sanitizeCandidate({ type: "IPV6_GLOBAL", host: "2001:db8::1", port: 25565 }, now));
  assert.ok(sanitizeCandidate({ type: "IPV4_PUBLIC", host: "203.0.113.5", port: 25565 }, now));
  assert.equal(sanitizeCandidate({ type: "IPV4_PUBLIC", host: "0.0.0.0", port: 25565 }, now), null);
  assert.equal(sanitizeCandidate({ type: "IPV4_PUBLIC", host: "224.0.0.1", port: 25565 }, now), null);
  assert.equal(sanitizeCandidate({ type: "IPV4_PUBLIC", host: "999.0.0.1", port: 25565 }, now), null);
  assert.equal(sanitizeCandidate({ type: "IPV6_GLOBAL", host: "ff02::1", port: 25565 }, now), null);
  assert.equal(sanitizeCandidate({ type: "IPV4_PUBLIC", host: "203.0.113.5", port: 70000 }, now), null);
  assert.equal(sanitizeCandidate({ type: "RELAY_FAKE", host: "203.0.113.5", port: 25565 }, now), null);
});

test("HTTP candidate exchange, ready signal, and game-data field rejection", async () => {
  const { env } = createTestEnv();

  const bad = await worker.fetch(new Request("https://signal.test/api/v1/sessions/sess1234/candidates", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ role: "host", candidates: [], worldData: "secret" }),
  }), env);
  assert.equal(bad.status, 400);
  const badBody = await bad.json();
  assert.equal(badBody.error, "forbidden_payload_field");

  const postRes = await worker.fetch(new Request("https://signal.test/api/v1/sessions/sess1234/candidates", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      role: "host",
      candidates: [
        { type: "IPV6_GLOBAL", host: "2001:db8::10", port: 25565 },
        { type: "IPV4_PUBLIC", host: "0.0.0.0", port: 25565 }, // rejected
      ],
    }),
  }), env);
  assert.equal(postRes.status, 200);
  const posted = await postRes.json();
  assert.equal(posted.stored, 1);
  assert.equal(posted.rejected, 1);

  const readyRes = await worker.fetch(new Request("https://signal.test/api/v1/sessions/sess1234/ready", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ role: "host" }),
  }), env);
  assert.equal(readyRes.status, 200);
  const ready = await readyRes.json();
  assert.ok(ready.punchAtMs > Date.now());

  const getRes = await worker.fetch(
    new Request("https://signal.test/api/v1/sessions/sess1234/candidates?role=host"),
    env
  );
  assert.equal(getRes.status, 200);
  const fetched = await getRes.json();
  assert.equal(fetched.candidates.length, 1);
  assert.equal(fetched.candidates[0].host, "2001:db8::10");
  assert.ok(fetched.punchAtMs > 0);
});

test("WebSocket signaling rejects binary game data and replays, broadcasts candidates and punch_at", async () => {
  const { env, objects } = createTestEnv();
  const instance = env.SIGNALING_STORE.get("ws_sess_1");
  const entry = objects.get("ws_sess_1");

  const hostWs = createFakeSocket({ sessionId: "ws_sess_1", role: "host", clientIp: "198.51.100.10", lastSeq: 0 });
  const guestWs = createFakeSocket({ sessionId: "ws_sess_1", role: "guest", clientIp: "198.51.100.11", lastSeq: 0 });
  entry.sockets.set(hostWs, "host");
  entry.sockets.set(guestWs, "guest");

  await instance.webSocketMessage(hostWs, new Uint8Array([1, 2, 3, 4]));
  assert.equal(hostWs.sent.at(-1).error, "binary_forbidden");

  await instance.webSocketMessage(hostWs, JSON.stringify({ type: "mc_packet", data: "abc" }));
  assert.equal(hostWs.sent.at(-1).error, "unsupported_message_type");

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "candidate",
    seq: 1,
    candidate: { type: "IPV6_GLOBAL", host: "2001:db8::42", port: 25565 },
  }));
  assert.equal(hostWs.sent.at(-1).type, "ack");
  assert.equal(guestWs.sent.at(-1).type, "candidates");
  assert.equal(guestWs.sent.at(-1).candidates[0].host, "2001:db8::42");

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "ready",
    seq: 1,
  }));
  assert.equal(hostWs.sent.at(-1).error, "replayed_sequence");

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "ready",
    seq: 2,
  }));
  assert.equal(hostWs.sent.at(-1).type, "punch_at");
  assert.equal(guestWs.sent.at(-1).type, "punch_at");
});

test("rate limiting enforces 429 on candidate posts", async () => {
  const { env } = createTestEnv({ RATE_LIMIT_PER_MINUTE: "2" });
  const ip = "203.0.113.77";
  for (let i = 0; i < 2; i++) {
    const r = await worker.fetch(new Request("https://signal.test/api/v1/sessions/sess_rl/candidates", {
      method: "POST",
      headers: { "Content-Type": "application/json", "CF-Connecting-IP": ip },
      body: JSON.stringify({ role: "host", candidates: [{ type: "IPV4_PUBLIC", host: "203.0.113.5", port: 25565 }] }),
    }), env);
    assert.equal(r.status, 200);
  }
  const limited = await worker.fetch(new Request("https://signal.test/api/v1/sessions/sess_rl/candidates", {
    method: "POST",
    headers: { "Content-Type": "application/json", "CF-Connecting-IP": ip },
    body: JSON.stringify({ role: "host", candidates: [{ type: "IPV4_PUBLIC", host: "203.0.113.5", port: 25565 }] }),
  }), env);
  assert.equal(limited.status, 429);
});

test("multi-guest peerId isolation and serverNowMs clock-skew fields", async () => {
  const { env } = createTestEnv();

  for (const [peerId, host, port] of [["guest-a", "203.0.113.11", 40001], ["guest-b", "203.0.113.12", 40002]]) {
    const post = await worker.fetch(new Request("https://signal.test/api/v1/sessions/sess_multi/candidates", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        role: "guest",
        peerId,
        candidates: [{ type: "IPV4_STUN", host, port }],
      }),
    }), env);
    assert.equal(post.status, 200);
    const postBody = await post.json();
    assert.equal(postBody.peerId, peerId);
    assert.ok(postBody.serverNowMs > 0);

    const ready = await worker.fetch(new Request("https://signal.test/api/v1/sessions/sess_multi/ready", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ role: "guest", peerId }),
    }), env);
    assert.equal(ready.status, 200);
    const readyBody = await ready.json();
    assert.equal(readyBody.peerId, peerId);
    assert.ok(readyBody.serverNowMs > 0);
    assert.equal(readyBody.punchAtMs - readyBody.serverNowMs, 1200);
  }

  const allRes = await worker.fetch(new Request("https://signal.test/api/v1/sessions/sess_multi/candidates?role=guest"), env);
  assert.equal(allRes.status, 200);
  const allBody = await allRes.json();
  assert.equal(allBody.candidates.length, 2);
  assert.equal(allBody.signals.length, 2);
  assert.ok(allBody.serverNowMs > 0);

  const oneRes = await worker.fetch(new Request("https://signal.test/api/v1/sessions/sess_multi/candidates?role=guest&peerId=guest-a"), env);
  assert.equal(oneRes.status, 200);
  const oneBody = await oneRes.json();
  assert.equal(oneBody.candidates.length, 1);
  assert.equal(oneBody.candidates[0].host, "203.0.113.11");
  assert.equal(oneBody.signals.length, 1);
  assert.equal(oneBody.signals[0].peerId, "guest-a");
});

test("WebSocket upgrade rejects bad role, bad peerId, and missing Upgrade header", async () => {
  const { env } = createTestEnv();

  const noRole = await worker.fetch(new Request("https://signal.test/api/v1/sessions/ws_chk_1/ws"), env);
  assert.equal(noRole.status, 400);
  assert.equal((await noRole.json()).error, "role_query_required");

  const badPeer = await worker.fetch(
    new Request("https://signal.test/api/v1/sessions/ws_chk_1/ws?role=host&peerId=bad!id"),
    env
  );
  assert.equal(badPeer.status, 400);
  assert.equal((await badPeer.json()).error, "invalid_peer_id");

  const noUpgrade = await worker.fetch(
    new Request("https://signal.test/api/v1/sessions/ws_chk_1/ws?role=host&peerId=p_ok"),
    env
  );
  assert.equal(noUpgrade.status, 426);
  assert.equal((await noUpgrade.json()).error, "upgrade_required");
});

test("WebSocket handles plural candidates, ping/pong, invalid JSON, oversize, and close", async () => {
  const { env, objects } = createTestEnv({ MAX_WS_MESSAGE_BYTES: "256" });
  const instance = env.SIGNALING_STORE.get("ws_sess_2");
  const entry = objects.get("ws_sess_2");

  const hostWs = createFakeSocket({ sessionId: "ws_sess_2", role: "host", peerId: "h_1", clientIp: "198.51.100.20", lastSeq: 0 });
  const guestWs = createFakeSocket({ sessionId: "ws_sess_2", role: "guest", peerId: "g_1", clientIp: "198.51.100.21", lastSeq: 0 });
  entry.sockets.set(hostWs, "host");
  entry.sockets.set(guestWs, "guest");

  await instance.webSocketMessage(hostWs, "{not-json");
  assert.equal(hostWs.sent.at(-1).error, "invalid_json");

  await instance.webSocketMessage(hostWs, JSON.stringify({ type: "ping", pad: "x".repeat(300) }));
  assert.equal(hostWs.sent.at(-1).error, "payload_too_large");

  await instance.webSocketMessage(hostWs, JSON.stringify({ type: "ping", seq: 1 }));
  assert.equal(hostWs.sent.at(-1).type, "pong");
  assert.ok(hostWs.sent.at(-1).serverNowMs > 0);

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "candidates",
    seq: 2,
    candidates: [{ type: "IPV4_STUN", host: "203.0.113.55", port: 44444 }],
  }));
  assert.equal(hostWs.sent.at(-1).type, "ack");
  assert.equal(hostWs.sent.at(-1).stored, 1);
  assert.equal(guestWs.sent.at(-1).type, "candidates");
  assert.equal(guestWs.sent.at(-1).fromRole, "host");
  assert.equal(guestWs.sent.at(-1).candidates[0].port, 44444);

  await instance.webSocketMessage(guestWs, JSON.stringify({
    type: "candidates",
    seq: 1,
    candidates: [{ type: "IPV4_PUBLIC", host: "0.0.0.0", port: 1234 }],
  }));
  assert.equal(guestWs.sent.at(-1).error, "no_valid_candidates");

  // Replayed/decreasing sequence number rejected
  await instance.webSocketMessage(hostWs, JSON.stringify({ type: "ping", seq: 2 }));
  assert.equal(hostWs.sent.at(-1).error, "replayed_sequence");

  await instance.webSocketClose(hostWs);
});

test("host WebSocket invite lifecycle forwards to INVITE_STORE with token auth and serialized queue", async () => {
  const invites = createFakeInviteStore();
  const { env, objects } = createTestEnv({ INVITE_STORE: invites.env });
  const instance = env.SIGNALING_STORE.get("inv_ws_sess_1");
  const entry = objects.get("inv_ws_sess_1");
  const hostWs = createFakeSocket({ sessionId: "inv_ws_sess_1", role: "host", peerId: "h_1", clientIp: "198.51.100.40", lastSeq: 0 });
  const guestWs = createFakeSocket({ sessionId: "inv_ws_sess_1", role: "guest", peerId: "g_1", clientIp: "198.51.100.41", lastSeq: 0 });
  entry.sockets.set(hostWs, "host");
  entry.sockets.set(guestWs, "guest");

  const token = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcdef";
  const metadata = { motd: "Hello world", protocolVersion: "1.21.1", passwordRequired: false };

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "invite_create",
    requestId: "req-create-1",
    code: "AB12-CD34",
    deleteToken: token,
    invite: "v1_HOST_INVITE_TICKET_123456",
    sessionId: "inv_ws_sess_1",
    mode: "saved",
    ttlSeconds: 3600,
    leaseSeconds: 180,
    metadata,
  }));
  await instance.inviteQueue;
  assert.equal(hostWs.sent.at(-1).type, "invite_created");
  assert.equal(hostWs.sent.at(-1).requestId, "req-create-1");
  assert.equal(hostWs.sent.at(-1).code, "AB12-CD34");
  assert.equal(hostWs.sent.at(-1).deleteToken, undefined);
  assert.equal(invites.calls.length, 2);
  assert.equal(invites.calls[0].shard, "shard:AB");
  assert.equal(invites.calls[0].method, "GET");
  assert.equal(invites.calls[0].path, "/api/v1/codes/AB12-CD34");
  const createCall = invites.calls[1];
  assert.equal(createCall.shard, "shard:A");
  assert.equal(createCall.path, "/internal/codes");
  assert.equal(createCall.body.deleteTokenHash, await testSha256Hex(token));
  assert.equal(createCall.body.clientIpHash,
    (await testSha256Hex("ip:198.51.100.40")).slice(0, 24));
  assert.equal(createCall.body.leaseExpiresAt > Date.now(), true);
  assert.equal(createCall.token, "");

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "invite_create",
    requestId: "req-create-1",
    code: "AB12-CD34",
    deleteToken: token,
    invite: "v1_HOST_INVITE_TICKET_123456",
    sessionId: "inv_ws_sess_1",
    mode: "saved",
    ttlSeconds: 3600,
    metadata,
  }));
  await instance.inviteQueue;
  assert.equal(hostWs.sent.at(-1).type, "invite_created");
  assert.equal(hostWs.sent.at(-1).idempotent, true);

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "invite_bind",
    requestId: "req-bind-1",
    code: "AB12-CD34",
    deleteToken: token,
    invite: "v1_HOST_REBOUND_TICKET_123456",
    sessionId: "inv_ws_sess_2",
    leaseSeconds: 240,
    metadata: { ...metadata, motd: "Rebound" },
  }));
  await instance.inviteQueue;
  assert.equal(hostWs.sent.at(-1).type, "invite_bound");
  assert.equal(hostWs.sent.at(-1).invite, "v1_HOST_REBOUND_TICKET_123456");
  assert.equal(hostWs.sent.at(-1).sessionId, "inv_ws_sess_2");

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "invite_update",
    requestId: "req-update-1",
    code: "AB12-CD34",
    deleteToken: token,
    metadata: { motd: "Updated", protocolVersion: "1.21.2", passwordRequired: true },
  }));
  await instance.inviteQueue;
  assert.equal(hostWs.sent.at(-1).type, "invite_updated");
  assert.equal(hostWs.sent.at(-1).metadata.motd, "Updated");

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "invite_heartbeat",
    requestId: "req-hb-1",
    code: "AB12-CD34",
    deleteToken: token,
    sessionId: "inv_ws_sess_2",
    leaseSeconds: 300,
  }));
  await instance.inviteQueue;
  assert.equal(hostWs.sent.at(-1).type, "invite_heartbeat_ack");
  assert.ok(hostWs.sent.at(-1).leaseExpiresAt > Date.now() + 200_000);

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "invite_heartbeat",
    requestId: "req-hb-bad",
    code: "AB12-CD34",
    deleteToken: "wrong_token_that_is_long_enough_123",
    sessionId: "inv_ws_sess_2",
    leaseSeconds: 300,
  }));
  await instance.inviteQueue;
  assert.equal(hostWs.sent.at(-1).type, "invite_error");
  assert.equal(hostWs.sent.at(-1).error, "forbidden");
  assert.equal(hostWs.sent.at(-1).requestId, "req-hb-bad");

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "session_end",
    requestId: "req-end-1",
    code: "AB12-CD34",
    deleteToken: token,
    action: "deactivate",
    expectedSessionId: "inv_ws_sess_2",
  }));
  await instance.inviteQueue;
  assert.equal(hostWs.sent.at(-1).type, "session_ended");
  assert.equal(hostWs.sent.at(-1).action, "deactivate");
  assert.equal(invites.records.get("AB12-CD34").active, false);

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "session_end",
    requestId: "req-end-2",
    code: "AB12-CD34",
    deleteToken: token,
    action: "delete",
  }));
  await instance.inviteQueue;
  assert.equal(hostWs.sent.at(-1).type, "session_ended");
  assert.equal(hostWs.sent.at(-1).action, "delete");
  assert.equal(invites.records.has("AB12-CD34"), false);

  await instance.webSocketMessage(guestWs, JSON.stringify({
    type: "invite_create",
    requestId: "req-guest",
    code: "CD34-EF56",
    deleteToken: token,
    invite: "v1_HOST_INVITE_TICKET_123456",
  }));
  assert.equal(guestWs.sent.at(-1).type, "invite_error");
  assert.equal(guestWs.sent.at(-1).error, "forbidden");
});

test("guest_init publishes guest candidates + ready once and returns guest_ready with host candidates", async () => {
  const { env, objects } = createTestEnv();
  const instance = env.SIGNALING_STORE.get("guest_ws_sess_1");
  const entry = objects.get("guest_ws_sess_1");
  const hostWs = createFakeSocket({ sessionId: "guest_ws_sess_1", role: "host", peerId: "h_1", clientIp: "198.51.100.50", lastSeq: 0 });
  const guestWs = createFakeSocket({ sessionId: "guest_ws_sess_1", role: "guest", peerId: "g_1", clientIp: "198.51.100.51", lastSeq: 0 });
  entry.sockets.set(hostWs, "host");
  entry.sockets.set(guestWs, "guest");

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "candidates",
    seq: 1,
    candidates: [{ type: "IPV4_STUN", host: "203.0.113.10", port: 51000 }],
  }));

  const before = Date.now();
  const writesBefore = entry.sql.writeCount;
  await instance.webSocketMessage(guestWs, JSON.stringify({
    type: "guest_init",
    seq: 1,
    requestId: "guest-req-1",
    candidates: [
      { type: "IPV4_STUN", host: "203.0.113.20", port: 52000 },
      { type: "IPV4_PUBLIC", host: "0.0.0.0", port: 52001 },
    ],
  }));
  assert.equal(entry.sql.writeCount - writesBefore, 1);
  const storedState = JSON.parse(entry.sql.sessionState.get("guest_ws_sess_1").state_json);
  assert.equal(storedState.candidates.guest.g_1.items.length, 1);
  assert.ok(storedState.signals.guest.g_1.expiresAt > 0);

  const ready = guestWs.sent.at(-1);
  assert.equal(ready.type, "guest_ready");
  assert.equal(ready.requestId, "guest-req-1");
  assert.equal(ready.peerId, "g_1");
  assert.equal(ready.candidates.length, 1);
  assert.equal(ready.candidates[0].host, "203.0.113.10");
  assert.ok(ready.punchAtMs >= before + 1200);
  assert.ok(ready.serverNowMs >= before);
  assert.equal(ready.punchAtMs - ready.serverNowMs, 1200);
  assert.ok(Array.isArray(ready.signals));

  assert.ok(hostWs.sent.some((m) => m.type === "candidates" && m.fromRole === "guest"
    && m.candidates.length === 1 && m.candidates[0].host === "203.0.113.20"));
  assert.ok(hostWs.sent.some((m) => m.type === "punch_at" && m.fromRole === "guest"
    && m.peerId === "g_1" && m.punchAtMs === ready.punchAtMs));

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "guest_init",
    candidates: [{ type: "IPV4_STUN", host: "203.0.113.30", port: 53000 }],
  }));
  assert.equal(hostWs.sent.at(-1).error, "guest_init_requires_guest_role");

  await instance.webSocketMessage(guestWs, JSON.stringify({
    type: "guest_init",
    candidates: [{ type: "IPV4_PUBLIC", host: "0.0.0.0", port: 1234 }],
  }));
  assert.equal(guestWs.sent.at(-1).error, "no_valid_candidates");
});

test("session_state stores session data in one row, merges legacy rows, and cleans on alarm/delete", async () => {
  const { env, objects } = createTestEnv();
  const sessionId = "sess_state_1";

  const post1 = await worker.fetch(new Request(`https://signal.test/api/v1/sessions/${sessionId}/candidates`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      role: "host",
      peerId: "h_1",
      candidates: [
        { type: "IPV4_STUN", host: "203.0.113.1", port: 40001 },
        { type: "IPV6_GLOBAL", host: "2001:db8::1", port: 40002 },
      ],
    }),
  }), env);
  assert.equal(post1.status, 200);
  const entry = objects.get(sessionId);
  assert.equal(entry.sql.sessionState.size, 1);
  assert.equal(entry.sql.peerCandidates.size, 0);
  assert.equal(entry.sql.candidates.size, 0);
  const state1 = JSON.parse(entry.sql.sessionState.get(sessionId).state_json);
  assert.equal(state1.candidates.host.h_1.items.length, 2);

  const post2 = await worker.fetch(new Request(`https://signal.test/api/v1/sessions/${sessionId}/candidates`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      role: "host",
      peerId: "h_1",
      candidates: [{ type: "IPV4_STUN", host: "203.0.113.2", port: 40003 }],
    }),
  }), env);
  assert.equal(post2.status, 200);
  assert.equal(entry.sql.sessionState.size, 1);
  assert.equal(JSON.parse(entry.sql.sessionState.get(sessionId).state_json).candidates.host.h_1.items.length, 1);

  const legacySession = "sess_legacy_1";
  env.SIGNALING_STORE.get(legacySession);
  const legacyEntry = objects.get(legacySession);
  const now = Date.now();
  legacyEntry.sql.exec(
    "INSERT OR REPLACE INTO peer_candidates (session_id, role, peer_id, candidates_json, expires_at) VALUES (?, ?, ?, ?, ?)",
    legacySession, "host", "h_1",
    JSON.stringify([{ type: "IPV4_PUBLIC", host: "203.0.113.5", port: 40005, ts: 1 }]),
    now + 60_000
  );
  legacyEntry.sql.exec(
    "INSERT OR REPLACE INTO candidates (session_id, role, peer_id, type, host, port, ts, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
    legacySession, "host", "h_1", "IPV4_PUBLIC", "203.0.113.3", 40004, now, now + 60_000
  );
  legacyEntry.sql.exec(
    "INSERT OR REPLACE INTO session_signals (session_id, role, peer_id, ready_at, punch_at, expires_at) VALUES (?, ?, ?, ?, ?, ?)",
    legacySession, "host", "h_1", now, now + 1200, now + 60_000
  );
  legacyEntry.sql.resetWrites();
  const get = await worker.fetch(
    new Request(`https://signal.test/api/v1/sessions/${legacySession}/candidates?role=host&peerId=h_1`),
    env
  );
  assert.equal(get.status, 200);
  const got = await get.json();
  assert.equal(got.candidates.length, 2);
  assert.deepEqual(got.candidates.map((c) => c.host).sort(), ["203.0.113.3", "203.0.113.5"]);
  assert.equal(got.signals.length, 1);
  assert.equal(legacyEntry.sql.sessionState.size, 0);
  assert.equal(legacyEntry.sql.writeCount, 0, "hot-path reads must not write");

  const postLegacy = await worker.fetch(new Request(`https://signal.test/api/v1/sessions/${legacySession}/candidates`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      role: "guest",
      peerId: "g_1",
      candidates: [{ type: "IPV4_STUN", host: "203.0.113.6", port: 40006 }],
    }),
  }), env);
  assert.equal(postLegacy.status, 200);
  const legacyState = JSON.parse(legacyEntry.sql.sessionState.get(legacySession).state_json);
  assert.equal(legacyState.candidates.host.h_1.items.length, 2);
  assert.ok(legacyState.signals.host.h_1.punchAt > 0);
  assert.equal(legacyState.candidates.guest.g_1.items.length, 1);

  entry.sql.sessionState.get(sessionId).expires_at = now - 1_000;
  legacyEntry.sql.sessionState.get(legacySession).expires_at = now - 1_000;
  for (const row of legacyEntry.sql.peerCandidates.values()) row.expires_at = now - 1_000;
  for (const row of legacyEntry.sql.candidates.values()) row.expires_at = now - 1_000;
  for (const row of legacyEntry.sql.signals.values()) row.expires_at = now - 1_000;
  await entry.instance.alarm();
  await legacyEntry.instance.alarm();
  assert.equal(entry.sql.sessionState.size, 0);
  assert.equal(legacyEntry.sql.sessionState.size, 0);
  assert.equal(legacyEntry.sql.peerCandidates.size, 0);
  assert.equal(legacyEntry.sql.candidates.size, 0);
  assert.equal(legacyEntry.sql.signals.size, 0);

  const clearSessionId = "sess_clear_1";
  await worker.fetch(new Request(`https://signal.test/api/v1/sessions/${clearSessionId}/candidates`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      role: "host",
      peerId: "h_1",
      candidates: [{ type: "IPV4_STUN", host: "203.0.113.7", port: 40007 }],
    }),
  }), env);
  const clearEntry = objects.get(clearSessionId);
  clearEntry.sql.exec(
    "INSERT OR REPLACE INTO peer_candidates (session_id, role, peer_id, candidates_json, expires_at) VALUES (?, ?, ?, ?, ?)",
    clearSessionId, "guest", "g_1", "[]", now + 60_000
  );
  clearEntry.sql.exec(
    "INSERT OR REPLACE INTO candidates (session_id, role, peer_id, type, host, port, ts, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
    clearSessionId, "guest", "g_1", "IPV4_STUN", "203.0.113.4", 40005, now, now + 60_000
  );
  clearEntry.sql.exec(
    "INSERT OR REPLACE INTO session_signals (session_id, role, peer_id, ready_at, punch_at, expires_at) VALUES (?, ?, ?, ?, ?, ?)",
    clearSessionId, "guest", "g_1", now, now + 1200, now + 60_000
  );
  const del = await worker.fetch(new Request(`https://signal.test/api/v1/sessions/${clearSessionId}/candidates`, {
    method: "DELETE",
  }), env);
  assert.equal(del.status, 200);
  assert.equal(clearEntry.sql.sessionState.size, 0);
  assert.equal(clearEntry.sql.peerCandidates.size, 0);
  assert.equal(clearEntry.sql.candidates.size, 0);
  assert.equal(clearEntry.sql.signals.size, 0);
});

test("invite lifecycle falls back to legacy 2-char invite shard on 404", async () => {
  const calls = [];
  const inviteEnv = {
    idFromName(name) { return name; },
    get(name) {
      return {
        async fetch(request) {
          const url = new URL(request.url);
          calls.push({ name, path: url.pathname });
          if (name === "shard:A") {
            return new Response(JSON.stringify({ error: "not_found" }), { status: 404 });
          }
          if (name === "shard:AB") {
            return new Response(JSON.stringify({
              code: "AB12-CD34",
              active: true,
              leaseExpiresAt: Date.now() + 300_000,
            }), { status: 200 });
          }
          return new Response(JSON.stringify({ error: "unexpected_shard" }), { status: 500 });
        },
      };
    },
  };
  const { env, objects } = createTestEnv({ INVITE_STORE: inviteEnv });
  const instance = env.SIGNALING_STORE.get("inv_legacy_sess");
  const entry = objects.get("inv_legacy_sess");
  const hostWs = createFakeSocket({ sessionId: "inv_legacy_sess", role: "host", peerId: "h_1", clientIp: "198.51.100.60", lastSeq: 0 });
  entry.sockets.set(hostWs, "host");

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "invite_heartbeat",
    requestId: "req-legacy-hb",
    code: "AB12-CD34",
    deleteToken: "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcdef",
    sessionId: "inv_legacy_sess",
    leaseSeconds: 300,
  }));
  await instance.inviteQueue;
  assert.equal(hostWs.sent.at(-1).type, "invite_heartbeat_ack");
  assert.deepEqual(calls.map((c) => c.name), ["shard:A", "shard:AB"]);
});

test("HTTP guest ready/candidates broadcasts to connected host WebSocket", async () => {
  const { env, objects } = createTestEnv();
  const instance = env.SIGNALING_STORE.get("ws_bridge_1");
  const entry = objects.get("ws_bridge_1");

  const hostWs = createFakeSocket({ sessionId: "ws_bridge_1", role: "host", peerId: "h_1", clientIp: "198.51.100.30", lastSeq: 0 });
  entry.sockets.set(hostWs, "host");

  const post = await worker.fetch(new Request("https://signal.test/api/v1/sessions/ws_bridge_1/candidates", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      role: "guest",
      peerId: "g_9",
      candidates: [{ type: "IPV4_STUN", host: "203.0.113.99", port: 51234 }],
    }),
  }), env);
  assert.equal(post.status, 200);
  assert.equal(hostWs.sent.at(-1).type, "candidates");
  assert.equal(hostWs.sent.at(-1).peerId, "g_9");

  const ready = await worker.fetch(new Request("https://signal.test/api/v1/sessions/ws_bridge_1/ready", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ role: "guest", peerId: "g_9" }),
  }), env);
  assert.equal(ready.status, 200);
  assert.equal(hostWs.sent.at(-1).type, "punch_at");
  assert.equal(hostWs.sent.at(-1).fromRole, "guest");
  assert.equal(hostWs.sent.at(-1).peerId, "g_9");
  assert.ok(instance);
});

test("invite_create routes existing legacy codes to legacy shard and fails closed on probe errors", async () => {
  const calls = [];
  const inviteEnv = {
    idFromName(name) { return name; },
    get(name) {
      return {
        async fetch(request) {
          const url = new URL(request.url);
          calls.push({ name, path: url.pathname, method: request.method });
          if (url.pathname.startsWith("/api/v1/codes/")) {
            if (url.pathname.endsWith("AB12-CD34")) {
              return new Response(JSON.stringify({ code: "AB12-CD34", active: false }), { status: 200 });
            }
            return new Response(JSON.stringify({ code: "CD34-EF56", active: false }), { status: 410 });
          }
          if (url.pathname === "/internal/codes") {
            const body = await request.json();
            return new Response(JSON.stringify({
              code: body.code,
              sessionId: body.sessionId,
              createdAt: Date.now(),
              expiresAt: Date.now() + 60_000,
              ttlSeconds: 60,
              mode: body.mode,
              leaseExpiresAt: body.leaseExpiresAt,
            }), { status: 201 });
          }
          return new Response(JSON.stringify({ error: "unexpected" }), { status: 500 });
        },
      };
    },
  };
  const { env, objects } = createTestEnv({ INVITE_STORE: inviteEnv });
  const instance = env.SIGNALING_STORE.get("inv_create_legacy");
  const hostWs = createFakeSocket({ sessionId: "inv_create_legacy", role: "host", peerId: "h_1", clientIp: "198.51.100.70", lastSeq: 0 });
  objects.get("inv_create_legacy").sockets.set(hostWs, "host");
  const token = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcdef";

  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "invite_create",
    requestId: "req-legacy-create",
    code: "AB12-CD34",
    deleteToken: token,
    invite: "v1_HOST_INVITE_TICKET_123456",
    mode: "session",
  }));
  await instance.inviteQueue;
  assert.equal(hostWs.sent.at(-1).type, "invite_created");
  assert.deepEqual(calls.map((c) => `${c.method} ${c.name} ${c.path}`), [
    "GET shard:AB /api/v1/codes/AB12-CD34",
    "POST shard:AB /internal/codes",
  ]);

  calls.length = 0;
  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "invite_create",
    requestId: "req-expired-create",
    code: "CD34-EF56",
    deleteToken: token,
    invite: "v1_HOST_INVITE_TICKET_123456",
    mode: "session",
  }));
  await instance.inviteQueue;
  assert.equal(hostWs.sent.at(-1).type, "invite_created");
  assert.equal(calls.some((c) => c.name === "shard:C"), false);

  calls.length = 0;
  env.INVITE_STORE = {
    idFromName(name) { return name; },
    get(name) {
      return {
        async fetch() {
          calls.push({ name });
          return new Response(JSON.stringify({ error: "service_unavailable" }), { status: 503 });
        },
      };
    },
  };
  await instance.webSocketMessage(hostWs, JSON.stringify({
    type: "invite_create",
    requestId: "req-probe-down",
    code: "EF56-GH78",
    deleteToken: token,
    invite: "v1_HOST_INVITE_TICKET_123456",
    mode: "session",
  }));
  await instance.inviteQueue;
  assert.equal(hostWs.sent.at(-1).type, "invite_error");
  assert.equal(hostWs.sent.at(-1).requestId, "req-probe-down");
  assert.equal(hostWs.sent.at(-1).status, 503);
  assert.deepEqual(calls, [{ name: "shard:EF" }]);
});
