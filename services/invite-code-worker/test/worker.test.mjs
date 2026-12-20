import test from "node:test";
import assert from "node:assert/strict";
import worker, { InviteStore, normalizeCode, shardNameForCode } from "../src/index.js";

function createFakeSql() {
  const invites = new Map();
  const rateLimits = new Map();
  return {
    invites,
    rateLimits,
    exec(query, ...params) {
      const q = query.trim().replace(/\s+/g, " ").toUpperCase();
      if (q.startsWith("CREATE TABLE") || q.startsWith("CREATE INDEX")) {
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM INVITES WHERE EXPIRES_AT <=")) {
        const cutoff = params[0];
        for (const [k, v] of invites) if (v.expires_at <= cutoff) invites.delete(k);
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM INVITES WHERE CODE =")) {
        invites.delete(params[0]);
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM RATE_LIMITS WHERE RESET_AT <=")) {
        const cutoff = params[0];
        for (const [k, v] of rateLimits) if (v.reset_at <= cutoff) rateLimits.delete(k);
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
      if (q.startsWith("SELECT MIN(EXPIRES_AT)")) {
        let min = null;
        for (const v of invites.values()) {
          if (min === null || v.expires_at < min) min = v.expires_at;
        }
        return { toArray: () => [{ next_exp: min }] };
      }
      if (q.startsWith("SELECT EXPIRES_AT FROM INVITES WHERE CODE =")) {
        const row = invites.get(params[0]);
        return { toArray: () => (row ? [{ expires_at: row.expires_at }] : []) };
      }
      if (q.startsWith("INSERT OR REPLACE INTO INVITES")) {
        const [code, invite, session_id, delete_token_hash, created_at, expires_at] = params;
        invites.set(code, { code, invite, session_id, delete_token_hash, created_at, expires_at });
        return { toArray: () => [] };
      }
      if (q.startsWith("SELECT INVITE, SESSION_ID, CREATED_AT, EXPIRES_AT FROM INVITES WHERE CODE =")) {
        const row = invites.get(params[0]);
        return { toArray: () => (row ? [row] : []) };
      }
      if (q.startsWith("SELECT DELETE_TOKEN_HASH FROM INVITES WHERE CODE =")) {
        const row = invites.get(params[0]);
        return { toArray: () => (row ? [{ delete_token_hash: row.delete_token_hash }] : []) };
      }
      throw new Error(`Unhandled SQL in fake: ${query}`);
    },
  };
}

function createTestEnv(overrides = {}) {
  const objects = new Map();
  const env = {
    DEFAULT_TTL_SECONDS: "3600",
    MAX_TTL_SECONDS: "86400",
    MAX_INVITE_LENGTH: "8192",
    CREATE_RATE_LIMIT_PER_MINUTE: "30",
    READ_RATE_LIMIT_PER_MINUTE: "60",
    ALLOWED_ORIGINS: "*",
    ...overrides,
    INVITE_STORE: {
      idFromName(name) {
        return name;
      },
      get(id) {
        if (!objects.has(id)) {
          const sql = createFakeSql();
          let alarmAt = null;
          const ctx = {
            storage: {
              sql,
              async getAlarm() { return alarmAt; },
              async setAlarm(ts) { alarmAt = ts; },
            },
          };
          objects.set(id, { instance: new InviteStore(ctx, env), sql, getAlarm: () => alarmAt });
        }
        return objects.get(id).instance;
      },
    },
  };
  return { env, objects };
}

test("health reports invite-code-only and relaysGameData=false", async () => {
  const { env } = createTestEnv();
  const res = await worker.fetch(new Request("https://invite.test/health"), env);
  assert.equal(res.status, 200);
  const body = await res.json();
  assert.equal(body.service, "e4all-invite-code-worker");
  assert.equal(body.relaysGameData, false);
  assert.equal(body.sharding, "code-prefix-2char");
});

test("create, resolve, sessionId, and authorized delete lifecycle", async () => {
  const { env } = createTestEnv();
  const createRes = await worker.fetch(new Request("https://invite.test/api/v1/codes", {
    method: "POST",
    headers: { "Content-Type": "application/json", "CF-Connecting-IP": "198.51.100.1" },
    body: JSON.stringify({ invite: "v1_DIRECT_TICKET_PAYLOAD_12345", sessionId: "session_abc123", ttlSeconds: 300 }),
  }), env);
  assert.equal(createRes.status, 201);
  const created = await createRes.json();
  assert.match(created.code, /^[0-9A-TV-Z]{4}-[0-9A-TV-Z]{4}$/);
  assert.equal(created.sessionId, "session_abc123");
  assert.ok(created.deleteToken);

  const lookupRes = await worker.fetch(
    new Request(`https://invite.test/api/v1/codes/${created.code.replace("-", "").toLowerCase()}`, {
      headers: { "CF-Connecting-IP": "198.51.100.2" },
    }),
    env
  );
  assert.equal(lookupRes.status, 200);
  const lookedUp = await lookupRes.json();
  assert.equal(lookedUp.invite, "v1_DIRECT_TICKET_PAYLOAD_12345");
  assert.equal(lookedUp.sessionId, "session_abc123");
  assert.equal(lookedUp.deleteToken, undefined);

  const noAuthDel = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}`, {
    method: "DELETE",
  }), env);
  assert.equal(noAuthDel.status, 401);

  const badAuthDel = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}`, {
    method: "DELETE",
    headers: { Authorization: "Bearer wrongtoken" },
  }), env);
  assert.equal(badAuthDel.status, 403);

  const okDel = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}`, {
    method: "DELETE",
    headers: { Authorization: `Bearer ${created.deleteToken}` },
  }), env);
  assert.equal(okDel.status, 200);

  const afterDel = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}`), env);
  assert.equal(afterDel.status, 404);
});

test("invalid payloads and bad formats return 400", async () => {
  const { env } = createTestEnv();
  const badInvite = await worker.fetch(new Request("https://invite.test/api/v1/codes", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ invite: "not_a_v1_ticket" }),
  }), env);
  assert.equal(badInvite.status, 400);

  const badCode = await worker.fetch(new Request("https://invite.test/api/v1/codes/invalid"), env);
  assert.equal(badCode.status, 400);

  assert.equal(normalizeCode("oiab-cd34"), "01AB-CD34");
  assert.equal(normalizeCode("abc-12"), null);
});

test("expired code returns 410 Gone and alarm cleans it up", async () => {
  const { env, objects } = createTestEnv();
  const createRes = await worker.fetch(new Request("https://invite.test/api/v1/codes", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ invite: "v1_EXPIRING_TICKET_123456", ttlSeconds: 60 }),
  }), env);
  const created = await createRes.json();
  const shardKey = shardNameForCode(created.code);
  const shardObj = objects.get(shardKey);
  const row = shardObj.sql.invites.get(created.code);
  row.expires_at = Date.now() - 5_000;

  const expiredRes = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}`), env);
  assert.equal(expiredRes.status, 410);
  const expiredBody = await expiredRes.json();
  assert.equal(expiredBody.error, "code_expired");

  row.expires_at = Date.now() - 15 * 60_000;
  await shardObj.instance.alarm();
  assert.equal(shardObj.sql.invites.size, 0);
});

test("rate limiting enforces 429 on create and read", async () => {
  const { env } = createTestEnv({ CREATE_RATE_LIMIT_PER_MINUTE: "2", READ_RATE_LIMIT_PER_MINUTE: "2" });
  const ip = "203.0.113.50";
  for (let i = 0; i < 2; i++) {
    const r = await worker.fetch(new Request("https://invite.test/api/v1/codes", {
      method: "POST",
      headers: { "Content-Type": "application/json", "CF-Connecting-IP": ip },
      body: JSON.stringify({ invite: "v1_RATE_TEST_TICKET_12345" }),
    }), env);
    assert.equal(r.status, 201);
  }
  const limited = await worker.fetch(new Request("https://invite.test/api/v1/codes", {
    method: "POST",
    headers: { "Content-Type": "application/json", "CF-Connecting-IP": ip },
    body: JSON.stringify({ invite: "v1_RATE_TEST_TICKET_12345" }),
  }), env);
  assert.equal(limited.status, 429);

  for (let i = 0; i < 2; i++) {
    await worker.fetch(new Request("https://invite.test/api/v1/codes/AB12-CD34", {
      headers: { "CF-Connecting-IP": ip },
    }), env);
  }
  const readLimited = await worker.fetch(new Request("https://invite.test/api/v1/codes/AB12-CD34", {
    headers: { "CF-Connecting-IP": ip },
  }), env);
  assert.equal(readLimited.status, 429);
});

test("concurrent invite creations succeed without conflicts", async () => {
  const { env } = createTestEnv({ CREATE_RATE_LIMIT_PER_MINUTE: "50" });
  const results = await Promise.all(
    Array.from({ length: 10 }, (_, idx) =>
      worker.fetch(new Request("https://invite.test/api/v1/codes", {
        method: "POST",
        headers: { "Content-Type": "application/json", "CF-Connecting-IP": "198.51.100.99" },
        body: JSON.stringify({ invite: `v1_CONCURRENT_TICKET_${idx}_123456` }),
      }), env)
    )
  );
  const codes = new Set();
  for (const r of results) {
    assert.equal(r.status, 201);
    const data = await r.json();
    codes.add(data.code);
  }
  assert.equal(codes.size, 10);
});
