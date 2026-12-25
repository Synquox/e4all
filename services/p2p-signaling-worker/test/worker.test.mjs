import test from "node:test";
import assert from "node:assert/strict";
import worker, { SignalingSession, sanitizeCandidate } from "../src/index.js";

function createFakeSql() {
  const candidates = new Map();
  const signals = new Map();
  const rateLimits = new Map();
  return {
    candidates,
    signals,
    rateLimits,
    exec(query, ...params) {
      const q = query.trim().replace(/\s+/g, " ").toUpperCase();
      if (q.startsWith("CREATE TABLE") || q.startsWith("CREATE INDEX")) {
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM CANDIDATES WHERE EXPIRES_AT <=")) {
        const cutoff = params[0];
        for (const [k, v] of candidates) if (v.expires_at <= cutoff) candidates.delete(k);
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM SESSION_SIGNALS WHERE EXPIRES_AT <=")) {
        const cutoff = params[0];
        for (const [k, v] of signals) if (v.expires_at <= cutoff) signals.delete(k);
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM RATE_LIMITS WHERE RESET_AT <=")) {
        const cutoff = params[0];
        for (const [k, v] of rateLimits) if (v.reset_at <= cutoff) rateLimits.delete(k);
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM CANDIDATES WHERE SESSION_ID =")) {
        for (const [k, v] of candidates) if (v.session_id === params[0]) candidates.delete(k);
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM SESSION_SIGNALS WHERE SESSION_ID =")) {
        for (const [k, v] of signals) if (v.session_id === params[0]) signals.delete(k);
        return { toArray: () => [] };
      }
      if (q.startsWith("SELECT COUNT, RESET_AT FROM RATE_LIMITS WHERE BUCKET =")) {
        const row = rateLimits.get(params[0]);
        return { toArray: () => (row ? [{ count: row.count, reset_at: row.reset_at }] : []) };
      }
      if (q.startsWith("INSERT OR REPLACE INTO RATE_LIMITS")) {
        rateLimits.set(params[0], { bucket: params[0], count: params[1], reset_at: params[2] });
        return { toArray: () => [] };
      }
      if (q.startsWith("UPDATE RATE_LIMITS SET COUNT = COUNT + 1 WHERE BUCKET =")) {
        const row = rateLimits.get(params[0]);
        if (row) row.count += 1;
        return { toArray: () => [] };
      }
      if (q.startsWith("INSERT OR REPLACE INTO CANDIDATES")) {
        const [session_id, role, peer_id, type, host, port, ts, expires_at] = params;
        const key = `${session_id}|${role}|${peer_id}|${type}|${host}|${port}`;
        candidates.set(key, { session_id, role, peer_id, type, host, port, ts, expires_at });
        return { toArray: () => [] };
      }
      if (q.startsWith("SELECT TYPE, HOST, PORT, TS, PEER_ID FROM CANDIDATES")) {
        const hasPeerFilter = q.includes("AND PEER_ID = ?");
        const [session_id, role] = params;
        const peer_id = hasPeerFilter ? params[2] : null;
        const now = hasPeerFilter ? params[3] : params[2];
        const rows = Array.from(candidates.values())
          .filter((r) => r.session_id === session_id && r.role === role && (!hasPeerFilter || r.peer_id === peer_id) && r.expires_at > now)
          .sort((a, b) => b.ts - a.ts)
          .map(({ type, host, port, ts, peer_id: pid }) => ({ type, host, port, ts, peer_id: pid }));
        return { toArray: () => rows };
      }
      if (q.startsWith("INSERT OR REPLACE INTO SESSION_SIGNALS")) {
        const [session_id, role, peer_id, ready_at, punch_at, expires_at] = params;
        signals.set(`${session_id}|${role}|${peer_id}`, { session_id, role, peer_id, ready_at, punch_at, expires_at });
        return { toArray: () => [] };
      }
      if (q.startsWith("SELECT PEER_ID, PUNCH_AT, READY_AT FROM SESSION_SIGNALS")) {
        const hasPeerFilter = q.includes("AND PEER_ID = ?");
        const [session_id, role] = params;
        const peer_id = hasPeerFilter ? params[2] : null;
        const now = hasPeerFilter ? params[3] : params[2];
        const rows = Array.from(signals.values())
          .filter((r) => r.session_id === session_id && r.role === role && (!hasPeerFilter || r.peer_id === peer_id) && r.expires_at > now)
          .sort((a, b) => b.ready_at - a.ready_at)
          .map(({ peer_id: pid, punch_at, ready_at }) => ({ peer_id: pid, punch_at, ready_at }));
        return { toArray: () => rows };
      }
      if (q.startsWith("SELECT MIN(EXPIRES_AT)")) {
        let min = null;
        for (const v of candidates.values()) {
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

function createTestEnv(overrides = {}) {
  const objects = new Map();
  const env = {
    SESSION_TTL_SECONDS: "900",
    MAX_CANDIDATES_PER_ROLE: "32",
    MAX_WS_MESSAGE_BYTES: "4096",
    MAX_SESSION_PARTICIPANTS: "16",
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
          const ctx = {
            storage: {
              sql,
              async getAlarm() { return alarmAt; },
              async setAlarm(ts) { alarmAt = ts; },
            },
            getWebSockets(tag) {
              if (!tag) return Array.from(sockets.keys());
              return Array.from(sockets.entries()).filter(([, t]) => t === tag).map(([s]) => s);
            },
            acceptWebSocket(s, tags) {
              sockets.set(s, tags[0]);
            },
          };
          objects.set(id, { instance: new SignalingSession(ctx, env), sql, sockets, getAlarm: () => alarmAt });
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
