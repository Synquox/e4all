import test from "node:test";
import assert from "node:assert/strict";
import worker, {
  InviteStore,
  normalizeCode,
  shardNameForCode,
  legacyShardNameForCode,
  sanitizeMetadata,
  sha256Hex,
} from "../src/index.js";

function cloneRow(row) {
  if (!row) return row;
  return {
    code: row.code,
    invite: row.invite,
    session_id: row.session_id,
    delete_token_hash: row.delete_token_hash,
    created_at: row.created_at,
    expires_at: row.expires_at,
    mode: row.mode,
    metadata_json: row.metadata_json,
    lease_expires_at: row.lease_expires_at,
    icon_version: row.icon_version,
    icon_mime: row.icon_mime,
    request_id: row.request_id,
  };
}

function createFakeSql() {
  const invites = new Map();
  const icons = new Map();
  const rateLimits = new Map();
  const savedQuota = new Map();
  return {
    invites,
    icons,
    rateLimits,
    savedQuota,
    exec(query, ...params) {
      const q = query.trim().replace(/\s+/g, " ").toUpperCase();
      if (q.startsWith("CREATE TABLE") || q.startsWith("CREATE INDEX")) {
        return { toArray: () => [] };
      }
      if (q.startsWith("ALTER TABLE")) {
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
      if (q.startsWith("DELETE FROM INVITE_ICONS WHERE CODE NOT IN")) {
        for (const code of [...icons.keys()]) {
          if (!invites.has(code)) icons.delete(code);
        }
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM INVITE_ICONS WHERE CODE =")) {
        icons.delete(params[0]);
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
      if (q.startsWith("SELECT MIN(EXPIRES_AT) AS NEXT_EXP FROM INVITES")) {
        let min = null;
        for (const v of invites.values()) {
          if (min === null || v.expires_at < min) min = v.expires_at;
        }
        return { toArray: () => [{ next_exp: min }] };
      }
      if (q.startsWith("SELECT MIN(EXPIRES_AT) AS NEXT_EXP FROM SAVED_CODE_QUOTA")) {
        let min = null;
        for (const v of savedQuota.values()) {
          if (min === null || v < min) min = v;
        }
        return { toArray: () => [{ next_exp: min }] };
      }
      if (q.startsWith("SELECT EXPIRES_AT FROM INVITES WHERE CODE =")) {
        const row = invites.get(params[0]);
        return { toArray: () => (row ? [{ expires_at: row.expires_at }] : []) };
      }
      if (q.startsWith("SELECT EXPIRES_AT FROM SAVED_CODE_QUOTA WHERE CODE =")) {
        const expiresAt = savedQuota.get(params[0]);
        return { toArray: () => (expiresAt == null ? [] : [{ expires_at: expiresAt }]) };
      }
      if (q.startsWith("INSERT OR REPLACE INTO INVITES")) {
        const [
          code, invite, session_id, delete_token_hash, created_at, expires_at,
          mode, metadata_json, lease_expires_at, icon_version, icon_mime, request_id,
        ] = params;
        invites.set(code, {
          code, invite, session_id, delete_token_hash, created_at, expires_at,
          mode, metadata_json, lease_expires_at, icon_version, icon_mime, request_id,
        });
        return { toArray: () => [] };
      }
      if (q.startsWith("SELECT INVITE, SESSION_ID, CREATED_AT, EXPIRES_AT")) {
        const row = invites.get(params[0]);
        return { toArray: () => (row ? [cloneRow(row)] : []) };
      }
      if (q.startsWith("SELECT MIME, DATA, SHA256 FROM INVITE_ICONS WHERE CODE =")) {
        const row = icons.get(params[0]);
        return { toArray: () => (row ? [row] : []) };
      }
      if (q.startsWith("INSERT OR REPLACE INTO INVITE_ICONS")) {
        const [code, mime, data, sha256, updated_at] = params;
        icons.set(code, { code, mime, data, sha256, updated_at });
        return { toArray: () => [] };
      }
      if (q.startsWith("UPDATE INVITES SET ICON_VERSION = ?, ICON_MIME = ? WHERE CODE =")) {
        const row = invites.get(params[2]);
        if (row) {
          row.icon_version = params[0];
          row.icon_mime = params[1];
        }
        return { toArray: () => [] };
      }
      if (q.startsWith("UPDATE INVITES SET ICON_VERSION = NULL, ICON_MIME = NULL WHERE CODE =")) {
        const row = invites.get(params[0]);
        if (row) {
          row.icon_version = null;
          row.icon_mime = null;
        }
        return { toArray: () => [] };
      }
      if (q.startsWith("UPDATE INVITES SET INVITE = ?, SESSION_ID = ?, LEASE_EXPIRES_AT = ?, METADATA_JSON = ? WHERE CODE =")) {
        const row = invites.get(params[4]);
        if (row) {
          row.invite = params[0];
          row.session_id = params[1];
          row.lease_expires_at = params[2];
          row.metadata_json = params[3];
        }
        return { toArray: () => [] };
      }
      if (q.startsWith("UPDATE INVITES SET INVITE = '', SESSION_ID = NULL, LEASE_EXPIRES_AT = NULL WHERE CODE =")) {
        const row = invites.get(params[0]);
        if (row) {
          row.invite = "";
          row.session_id = null;
          row.lease_expires_at = null;
        }
        return { toArray: () => [] };
      }
      if (q.startsWith("UPDATE INVITES SET LEASE_EXPIRES_AT = ? WHERE CODE =")) {
        const row = invites.get(params[1]);
        if (row) row.lease_expires_at = params[0];
        return { toArray: () => [] };
      }
      if (q.startsWith("UPDATE INVITES SET METADATA_JSON = ? WHERE CODE =")) {
        const row = invites.get(params[1]);
        if (row) row.metadata_json = params[0];
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM SAVED_CODE_QUOTA WHERE CODE =")) {
        savedQuota.delete(params[0]);
        return { toArray: () => [] };
      }
      if (q.startsWith("DELETE FROM SAVED_CODE_QUOTA WHERE EXPIRES_AT <=")) {
        const cutoff = params[0];
        for (const [k, v] of savedQuota) if (v <= cutoff) savedQuota.delete(k);
        return { toArray: () => [] };
      }
      if (q.startsWith("SELECT COUNT(*) AS CNT FROM SAVED_CODE_QUOTA WHERE EXPIRES_AT >")) {
        const now = params[0];
        const exclude = q.includes("AND CODE !=") ? params[1] : null;
        let cnt = 0;
        for (const [k, v] of savedQuota.entries()) if (v > now && k !== exclude) cnt++;
        return { toArray: () => [{ cnt }] };
      }
      if (q.startsWith("INSERT OR REPLACE INTO SAVED_CODE_QUOTA")) {
        savedQuota.set(params[0], params[1]);
        return { toArray: () => [] };
      }
      throw new Error(`Unhandled SQL in fake: ${query}`);
    },
  };
}

function createTestEnv(overrides = {}) {
  const objects = new Map();
  const calls = [];
  const env = {
    DEFAULT_TTL_SECONDS: "3600",
    MAX_TTL_SECONDS: "86400",
    MAX_SAVED_TTL_SECONDS: "2592000",
    DEFAULT_LEASE_SECONDS: "180",
    MAX_INVITE_LENGTH: "8192",
    MAX_ICON_BYTES: "262144",
    CREATE_RATE_LIMIT_PER_MINUTE: "30",
    READ_RATE_LIMIT_PER_MINUTE: "60",
    UPDATE_RATE_LIMIT_PER_MINUTE: "120",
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
          const instance = new InviteStore(ctx, env);
          const originalFetch = instance.fetch.bind(instance);
          instance.fetch = async (request) => {
            calls.push({ id, path: new URL(request.url).pathname });
            return originalFetch(request);
          };
          objects.set(id, { instance, sql, getAlarm: () => alarmAt });
        }
        return objects.get(id).instance;
      },
    },
  };
  return { env, objects, calls };
}

const SAMPLE_PNG = new Uint8Array([
  0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
  0x00, 0x00, 0x00, 0x0d, 0x49, 0x48, 0x44, 0x52,
  0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
  0x08, 0x06, 0x00, 0x00, 0x00, 0x1f, 0x15, 0xc4, 0x89,
]);

async function createCode(env, body, ip = "198.51.100.1") {
  const res = await worker.fetch(new Request("https://invite.test/api/v1/codes", {
    method: "POST",
    headers: { "Content-Type": "application/json", "CF-Connecting-IP": ip },
    body: JSON.stringify(body),
  }), env);
  return { res, body: await res.json() };
}

test("health reports invite-code-only and relaysGameData=false", async () => {
  const { env } = createTestEnv();
  const res = await worker.fetch(new Request("https://invite.test/health"), env);
  assert.equal(res.status, 200);
  const body = await res.json();
  assert.equal(body.service, "e4all-invite-code-worker");
  assert.equal(body.relaysGameData, false);
  assert.equal(body.sharding, "code-prefix-1char");
  assert.equal(body.passwordStorage, "none");
  assert.equal(body.reusableCodes, true);
  assert.equal(body.maxSavedTtlSeconds, 30 * 86400);
});

test("create, resolve, sessionId, and authorized delete lifecycle", async () => {
  const { env } = createTestEnv();
  const { res: createRes, body: created } = await createCode(env, {
    invite: "v1_DIRECT_TICKET_PAYLOAD_12345",
    sessionId: "session_abc123",
    ttlSeconds: 300,
  });
  assert.equal(createRes.status, 201);
  assert.match(created.code, /^[0-9A-TV-Z]{4}-[0-9A-TV-Z]{4}$/);
  assert.equal(created.sessionId, "session_abc123");
  assert.equal(created.mode, "session");
  assert.ok(created.deleteToken);

  const lookupRes = await worker.fetch(
    new Request(`https://invite.test/api/v1/codes/${created.code.replace("-", "").toLowerCase()}`, {
      headers: { "CF-Connecting-IP": "198.51.100.2" },
    }),
    env
  );
  assert.equal(lookupRes.status, 200);
  const lookedUp = await lookupRes.json();
  assert.equal(lookedUp.active, true);
  assert.equal(lookedUp.invite, "v1_DIRECT_TICKET_PAYLOAD_12345");
  assert.equal(lookedUp.sessionId, "session_abc123");
  assert.equal(lookedUp.deleteToken, undefined);
  assert.equal(lookedUp.metadata.passwordRequired, false);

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
  const { res: badInvite } = await createCode(env, { invite: "not_a_v1_ticket" });
  assert.equal(badInvite.status, 400);

  const badCode = await worker.fetch(new Request("https://invite.test/api/v1/codes/invalid"), env);
  assert.equal(badCode.status, 400);

  const badSession = await createCode(env, { invite: "v1_DIRECT_TICKET_12345", sessionId: "bad session!" });
  assert.equal(badSession.res.status, 400);

  assert.equal(normalizeCode("oiab-cd34"), "01AB-CD34");
  assert.equal(normalizeCode("abc-12"), null);
});

test("expired code returns 410 Gone and alarm cleans it up", async () => {
  const { env, objects } = createTestEnv();
  const { body: created } = await createCode(env, {
    invite: "v1_EXPIRING_TICKET_123456",
    ttlSeconds: 60,
  });
  const shardObj = objects.get(shardNameForCode(created.code));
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

test("saved mode TTL is clamped to 30 days and session mode to 1 day", async () => {
  const { env } = createTestEnv();
  const before = Date.now();
  const { body: saved } = await createCode(env, {
    invite: "v1_SAVED_TICKET_123456789",
    ttlSeconds: 99 * 86400,
    mode: "saved",
  });
  assert.equal(saved.mode, "saved");
  assert.ok(saved.expiresAt >= before + 30 * 86400 * 1000 - 2000);
  assert.ok(saved.expiresAt <= Date.now() + 30 * 86400 * 1000 + 2000);

  const { body: session } = await createCode(env, {
    invite: "v1_SESSION_TICKET_12345678",
    ttlSeconds: 99 * 86400,
    mode: "session",
  });
  assert.equal(session.mode, "session");
  assert.ok(session.expiresAt <= Date.now() + 86400 * 1000 + 2000);
});

test("saved code rebind preserves expiry, deactivate marks offline, and heartbeat extends lease", async () => {
  const { env, objects } = createTestEnv();
  const { body: created } = await createCode(env, {
    invite: "v1_FIRST_SESSION_TICKET_123",
    sessionId: "session_first1",
    ttlSeconds: 7 * 86400,
    mode: "saved",
  });
  const originalExpiry = created.expiresAt;
  const shardObj = objects.get(shardNameForCode(created.code));
  const originalCreatedAt = shardObj.sql.invites.get(created.code).created_at;
  const auth = { Authorization: `Bearer ${created.deleteToken}`, "Content-Type": "application/json" };

  // Deactivate the first host session.
  const deact = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/deactivate`, {
    method: "POST",
    headers: auth,
    body: JSON.stringify({ expectedSessionId: "session_first1" }),
  }), env);
  assert.equal(deact.status, 200);
  const deactBody = await deact.json();
  assert.equal(deactBody.deactivated, true);
  assert.equal(deactBody.active, false);
  assert.equal(deactBody.offline, true);

  // Offline lookup must never expose the old session or ticket.
  const offlineRes = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}`), env);
  assert.equal(offlineRes.status, 200);
  const offline = await offlineRes.json();
  assert.equal(offline.active, false);
  assert.equal(offline.offline, true);
  assert.equal(offline.status, "offline");
  assert.equal(offline.invite, null);
  assert.equal(offline.sessionId, null);
  assert.equal(offline.expiresAt, originalExpiry);

  // Stale host cannot deactivate a newer session.
  const bind1 = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/session`, {
    method: "POST",
    headers: auth,
    body: JSON.stringify({
      invite: "v1_SECOND_SESSION_TICKET_12",
      sessionId: "session_second2",
      leaseSeconds: 90,
      metadata: { motd: "Hello", protocolVersion: "26.4", passwordRequired: true },
    }),
  }), env);
  assert.equal(bind1.status, 200);
  const bound = await bind1.json();
  assert.equal(bound.expiresAt, originalExpiry);
  assert.equal(bound.invite, "v1_SECOND_SESSION_TICKET_12");
  assert.equal(bound.sessionId, "session_second2");
  assert.equal(bound.metadata.motd, "Hello");
  assert.equal(bound.metadata.passwordRequired, true);

  const mismatch = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/deactivate`, {
    method: "POST",
    headers: auth,
    body: JSON.stringify({ expectedSessionId: "session_first1" }),
  }), env);
  assert.equal(mismatch.status, 409);

  const hb = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/heartbeat`, {
    method: "POST",
    headers: auth,
    body: JSON.stringify({ sessionId: "session_second2", leaseSeconds: 300 }),
  }), env);
  assert.equal(hb.status, 200);
  const hbBody = await hb.json();
  assert.ok(hbBody.leaseExpiresAt > Date.now() + 250 * 1000);

  // Rebind again after deactivation; expires_at and created_at must stay fixed.
  await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/deactivate`, {
    method: "POST",
    headers: auth,
    body: JSON.stringify({ expectedSessionId: "session_second2" }),
  }), env);
  const rebind = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/session`, {
    method: "PUT",
    headers: auth,
    body: JSON.stringify({
      invite: "v1_THIRD_SESSION_TICKET_123",
      sessionId: "session_third33",
    }),
  }), env);
  assert.equal(rebind.status, 200);
  const rebound = await rebind.json();
  assert.equal(rebound.invite, "v1_THIRD_SESSION_TICKET_123");
  assert.equal(rebound.sessionId, "session_third33");
  assert.equal(rebound.expiresAt, originalExpiry);
  assert.equal(shardObj.sql.invites.get(created.code).created_at, originalCreatedAt);

  // Expired leases hide the old invite even before the saved code expires.
  shardObj.sql.invites.get(created.code).lease_expires_at = Date.now() - 1000;
  const stale = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}`), env);
  const staleBody = await stale.json();
  assert.equal(staleBody.active, false);
  assert.equal(staleBody.invite, null);
});

test("saved metadata update drops password fields and never stores plaintext", async () => {
  const { env } = createTestEnv();
  const { body: created } = await createCode(env, {
    invite: "v1_META_TICKET_1234567890",
    sessionId: "session_meta1",
    mode: "saved",
  });
  const auth = { Authorization: `Bearer ${created.deleteToken}`, "Content-Type": "application/json" };
  const update = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/metadata`, {
    method: "POST",
    headers: auth,
    body: JSON.stringify({
      metadata: {
        motd: "Welcome\nSecond line",
        protocolVersion: "26.4.1",
        passwordRequired: true,
        password: "super-secret-should-not-store",
      },
    }),
  }), env);
  assert.equal(update.status, 200);
  const updated = await update.json();
  assert.equal(updated.metadata.motd, "Welcome\nSecond line");
  assert.equal(updated.metadata.protocolVersion, "26.4.1");
  assert.equal(updated.metadata.passwordRequired, true);
  assert.equal(updated.metadata.password, undefined);

  const { env: env2, objects } = createTestEnv();
  const { body: c2 } = await createCode(env2, {
    invite: "v1_META_TICKET_1234567891",
    mode: "saved",
    metadata: { motd: "x", password: "leak-me" },
  }, "198.51.100.3");
  const row = objects.get(shardNameForCode(c2.code)).sql.invites.get(c2.code);
  assert.ok(!row.metadata_json.includes("leak-me"));
  assert.deepEqual(JSON.parse(row.metadata_json), { motd: "x", protocolVersion: "", passwordRequired: false });
  assert.deepEqual(sanitizeMetadata({ motd: "a\x00b", passwordRequired: 1 }), {
    motd: "ab",
    protocolVersion: "",
    passwordRequired: true,
  });
});

test("icon upload/get/delete validates type and size and is owner-authorized", async () => {
  const { env } = createTestEnv({ MAX_ICON_BYTES: "64" });
  const { body: created } = await createCode(env, {
    invite: "v1_ICON_TICKET_1234567890",
    mode: "saved",
  });
  const auth = { Authorization: `Bearer ${created.deleteToken}` };

  const noAuth = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/icon`, {
    method: "POST",
    body: SAMPLE_PNG,
  }), env);
  assert.equal(noAuth.status, 401);

  const badType = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/icon`, {
    method: "POST",
    headers: auth,
    body: new Uint8Array([1, 2, 3, 4, 5, 6, 7, 8]),
  }), env);
  assert.equal(badType.status, 400);
  assert.equal((await badType.json()).error, "invalid_icon_type");

  const tooLarge = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/icon`, {
    method: "POST",
    headers: auth,
    body: new Uint8Array([...SAMPLE_PNG, ...new Array(40).fill(0)]),
  }), env);
  assert.equal(tooLarge.status, 400);
  assert.equal((await tooLarge.json()).error, "icon_too_large");

  const upload = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/icon`, {
    method: "PUT",
    headers: auth,
    body: SAMPLE_PNG,
  }), env);
  assert.equal(upload.status, 200);
  const uploadBody = await upload.json();
  assert.equal(uploadBody.mime, "image/png");
  assert.ok(uploadBody.iconVersion);

  const meta = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}`), env);
  const metaBody = await meta.json();
  assert.equal(metaBody.metadata.hasIcon, true);
  assert.equal(metaBody.metadata.iconVersion, uploadBody.iconVersion);

  const getIcon = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/icon`), env);
  assert.equal(getIcon.status, 200);
  assert.equal(getIcon.headers.get("Content-Type"), "image/png");
  assert.deepEqual(new Uint8Array(await getIcon.arrayBuffer()), SAMPLE_PNG);

  const delIcon = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/icon`, {
    method: "DELETE",
    headers: auth,
  }), env);
  assert.equal(delIcon.status, 200);
  const metaAfter = await (await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}`), env)).json();
  assert.equal(metaAfter.metadata.hasIcon, false);
  const getAfter = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/icon`), env);
  assert.equal(getAfter.status, 404);
});

test("expired codes reject binds and lookups with 410", async () => {
  const { env, objects } = createTestEnv();
  const { body: created } = await createCode(env, {
    invite: "v1_EXPIRING_SAVED_123456",
    sessionId: "session_exp1",
    mode: "saved",
  });
  const shardObj = objects.get(shardNameForCode(created.code));
  shardObj.sql.invites.get(created.code).expires_at = Date.now() - 1000;
  const auth = { Authorization: `Bearer ${created.deleteToken}`, "Content-Type": "application/json" };

  const lookup = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}`), env);
  assert.equal(lookup.status, 410);
  const rebind = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${created.code}/session`, {
    method: "POST",
    headers: auth,
    body: JSON.stringify({ invite: "v1_ANY_TICKET_1234567890", sessionId: "session_new1" }),
  }), env);
  assert.equal(rebind.status, 410);
});

test("rate limiting enforces 429 on create and read", async () => {
  const { env } = createTestEnv({ CREATE_RATE_LIMIT_PER_MINUTE: "2", READ_RATE_LIMIT_PER_MINUTE: "2" });
  const ip = "203.0.113.50";
  for (let i = 0; i < 2; i++) {
    const { res } = await createCode(env, { invite: "v1_RATE_TEST_TICKET_12345" }, ip);
    assert.equal(res.status, 201);
  }
  const limited = await createCode(env, { invite: "v1_RATE_TEST_TICKET_12345" }, ip);
  assert.equal(limited.res.status, 429);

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

test("max 3 saved codes per IP enforced, session codes still allowed", async () => {
  const { env } = createTestEnv({ MAX_SAVED_CODES_PER_IP: "3", CREATE_RATE_LIMIT_PER_MINUTE: "20" });
  const ip = "203.0.113.77";
  for (let i = 0; i < 3; i++) {
    const { res } = await createCode(env, { invite: `v1_SAVED_${i}_TICKET_12345`, mode: "saved", ttlSeconds: 86400 }, ip);
    assert.equal(res.status, 201);
  }
  const fourth = await createCode(env, { invite: "v1_SAVED_4_TICKET_12345", mode: "saved", ttlSeconds: 86400 }, ip);
  assert.equal(fourth.res.status, 429);
  assert.equal(fourth.body.error, "saved_code_limit_reached");

  // Session codes remain allowed after hitting the saved-code cap.
  const session = await createCode(env, { invite: "v1_SESSION_TICKET_12345", mode: "session" }, ip);
  assert.equal(session.res.status, 201);
});

test("create checks legacy shard, supports client code/requestId idempotency, and records saved quota once", async () => {
  const { env, calls, objects } = createTestEnv();
  const payload = {
    invite: "v1_CLIENT_CODE_TICKET_12345",
    sessionId: "session_client1",
    mode: "saved",
    code: "AB12-CD34",
    requestId: "req-12345678",
  };
  const first = await createCode(env, payload, "198.51.100.10");
  assert.equal(first.res.status, 201);
  assert.equal(first.body.code, "AB12-CD34");
  assert.equal(first.body.requestId, "req-12345678");
  assert.ok(first.body.deleteToken);
  assert.deepEqual(
    calls.map((c) => c.path).sort(),
    ["/api/v1/codes/AB12-CD34", "/internal/codes", "/internal/guard/create"]
  );
  assert.equal(calls.find((c) => c.path === "/api/v1/codes/AB12-CD34").id, "shard:AB");

  const guardObj = objects.get("rl:" + (await import("node:crypto")).createHash("sha256")
    .update("ip:198.51.100.10").digest("hex").slice(0, 24));
  assert.ok(guardObj);
  assert.equal(guardObj.sql.savedQuota.has("AB12-CD34"), true);

  const retry = await createCode(env, { ...payload, deleteToken: first.body.deleteToken }, "198.51.100.10");
  assert.equal(retry.res.status, 200);
  assert.equal(retry.body.idempotent, true);
  assert.equal(retry.body.code, "AB12-CD34");
  assert.equal(retry.body.deleteToken, first.body.deleteToken);
  assert.equal(calls.filter((c) => c.path === "/internal/guard/create").length, 1);

  const hijack = await createCode(env, { ...payload, requestId: "different-req-id", deleteToken: "another_valid_token_123456" }, "198.51.100.10");
  assert.equal(hijack.res.status, 409);
  assert.equal(hijack.body.error, "code_collision");
  assert.equal(guardObj.sql.savedQuota.has("AB12-CD34"), true);
  const second = await createCode(env, { ...payload, code: "CD34-EF56", requestId: "req-second" }, "198.51.100.10");
  assert.equal(second.res.status, 201);
  const third = await createCode(env, { ...payload, code: "EF56-GH78", requestId: "req-third" }, "198.51.100.10");
  assert.equal(third.res.status, 201);
  const fourth = await createCode(env, { ...payload, code: "GH78-JK90", requestId: "req-fourth" }, "198.51.100.10");
  assert.equal(fourth.res.status, 429);
  assert.equal(fourth.body.error, "saved_code_limit_reached");
});

test("internal create route rejects malformed invite/token/session metadata", async () => {
  const { env } = createTestEnv();
  const stub = env.INVITE_STORE.get(shardNameForCode("AB12-CD34"));
  const post = (body) => stub.fetch(new Request("https://internal/internal/codes", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body),
  }));
  const validHash = "a".repeat(64);
  const base = {
    code: "AB12-CD34",
    invite: "v1_INTERNAL_VALID_TICKET_123",
    deleteTokenHash: validHash,
  };

  const badInvite = await post({ ...base, invite: "not_v1" });
  assert.equal(badInvite.status, 400);
  assert.equal((await badInvite.json()).error, "invalid_invite_payload");

  const badHash = await post({ ...base, deleteTokenHash: "xyz" });
  assert.equal(badHash.status, 400);
  assert.equal((await badHash.json()).error, "invalid_delete_token_hash");

  const badSession = await post({ ...base, sessionId: "bad session!" });
  assert.equal(badSession.status, 400);
  assert.equal((await badSession.json()).error, "invalid_session_id");

  const badRequestId = await post({ ...base, requestId: "x".repeat(200) });
  assert.equal(badRequestId.status, 400);
  assert.equal((await badRequestId.json()).error, "invalid_request_id");

  const ok = await post({ ...base, requestId: "req-1" });
  assert.equal(ok.status, 201);
});

test("invite cleanup alarms are batched to 6h boundaries", async () => {
  const { env, objects } = createTestEnv();
  const { body: created } = await createCode(env, {
    invite: "v1_BATCH_ALARM_TICKET_1234",
    ttlSeconds: 300,
  });
  const shardObj = objects.get(shardNameForCode(created.code));
  const alarmAt = shardObj.getAlarm();
  const batch = 6 * 60 * 60_000;
  assert.ok(alarmAt != null);
  assert.equal(alarmAt % batch, 0);
  assert.ok(alarmAt >= created.expiresAt + 10 * 60_000);

  shardObj.sql.invites.get(created.code).expires_at = Date.now() - 11 * 60_000;
  await shardObj.instance.alarm();
  assert.equal(shardObj.sql.invites.size, 0);
});

test("existing codes on legacy 2-char shards are found through fallback", async () => {
  const { env, objects } = createTestEnv();
  const code = "AB12-CD34";
  const token = "legacy_token_1234567890";
  const legacyStub = env.INVITE_STORE.get(legacyShardNameForCode(code));
  const created = await legacyStub.fetch(new Request("https://internal/internal/codes", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      code,
      invite: "v1_LEGACY_TICKET_123456",
      sessionId: "session_legacy1",
      deleteTokenHash: await sha256Hex(token),
    }),
  }));
  assert.equal(created.status, 201);

  const lookup = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${code}`), env);
  assert.equal(lookup.status, 200);
  assert.equal((await lookup.json()).invite, "v1_LEGACY_TICKET_123456");

  const hb = await worker.fetch(new Request(`https://invite.test/api/v1/codes/${code}/heartbeat`, {
    method: "POST",
    headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
    body: JSON.stringify({ sessionId: "session_legacy1", leaseSeconds: 300 }),
  }), env);
  assert.equal(hb.status, 200);
  assert.ok((await hb.json()).leaseExpiresAt > Date.now() + 200_000);

  const duplicate = await createCode(env, {
    invite: "v1_DUPLICATE_TICKET_123456",
    code,
    requestId: "new-req-legacy",
    mode: "saved",
  }, "198.51.100.77");
  assert.equal(duplicate.res.status, 409);
  assert.equal(duplicate.body.error, "code_collision");
  const primary = objects.get("shard:A");
  assert.ok(!primary || primary.sql.invites.size === 0);
});

test("expired legacy codes are recreated on their legacy shard and probe errors fail closed", async () => {
  const { env, objects, calls } = createTestEnv();
  const code = "AB12-CD34";
  const legacyStub = env.INVITE_STORE.get(legacyShardNameForCode(code));
  const legacyObj = objects.get(legacyShardNameForCode(code));
  const initial = await legacyStub.fetch(new Request("https://internal/internal/codes", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({
      code,
      invite: "v1_LEGACY_EXPIRED_TICKET_123",
      sessionId: "session_legacy2",
      deleteTokenHash: await sha256Hex("legacy_token_1234567890"),
    }),
  }));
  assert.equal(initial.status, 201);
  legacyObj.sql.invites.get(code).expires_at = Date.now() - 1000;

  const recreated = await createCode(env, {
    invite: "v1_RECREATED_TICKET_123456",
    code,
    requestId: "req-recreate",
  }, "198.51.100.78");
  assert.equal(recreated.res.status, 201);
  assert.equal(recreated.body.code, code);
  assert.equal(legacyObj.sql.invites.get(code).invite, "v1_RECREATED_TICKET_123456");
  const primary = objects.get("shard:A");
  assert.ok(!primary || primary.sql.invites.size === 0);

  const baseStore = env.INVITE_STORE;
  env.INVITE_STORE = {
    idFromName: baseStore.idFromName,
    get(id) {
      if (id === "shard:CD") {
        return {
          async fetch() {
            return new Response(JSON.stringify({ error: "service_unavailable" }), { status: 503 });
          },
        };
      }
      return baseStore.get(id);
    },
  };
  calls.length = 0;
  const failed = await createCode(env, {
    invite: "v1_PROBE_FAILURE_TICKET_123",
    code: "CD34-EF56",
    requestId: "req-probe-fail",
  }, "198.51.100.78");
  assert.equal(failed.res.status, 503);
  assert.equal(failed.body.error, "service_unavailable");
  assert.equal(calls.filter((c) => c.path === "/internal/codes").length, 0);
});

test("concurrent invite creations succeed without conflicts", async () => {
  const { env } = createTestEnv({ CREATE_RATE_LIMIT_PER_MINUTE: "50" });
  const results = await Promise.all(
    Array.from({ length: 10 }, (_, idx) =>
      createCode(env, { invite: `v1_CONCURRENT_TICKET_${idx}_123456` }, "198.51.100.99")
    )
  );
  const codes = new Set();
  for (const { res, body } of results) {
    assert.equal(res.status, 201);
    codes.add(body.code);
  }
  assert.equal(codes.size, 10);
});
