import assert from "node:assert/strict";
import crypto from "node:crypto";
import worker from "./src/index.js";

class MockKV {
  constructor() {
    this.map = new Map();
    this.options = new Map();
  }
  async get(key, type) {
    const val = this.map.get(key);
    if (val === undefined) return null;
    return type === "json" ? JSON.parse(val) : val;
  }
  async put(key, value, opts) {
    this.map.set(key, String(value));
    if (opts) this.options.set(key, opts);
  }
  async list({ prefix = "" } = {}) {
    const keys = [];
    for (const name of this.map.keys()) {
      if (name.startsWith(prefix)) keys.push({ name });
    }
    return { keys, list_complete: true };
  }
}

function solvePow(rawStr, ts) {
  const bodySha = crypto.createHash("sha256").update(rawStr).digest("hex");
  for (let n = 0; ; n++) {
    const nonce = `n${n}`;
    const digest = crypto.createHash("sha256").update(`${ts}:${nonce}:${bodySha}`).digest();
    if (digest[0] === 0 && digest[1] === 0) return nonce;
  }
}

const env = { CRASH_KV: new MockKV(), ADMIN_TOKEN: "test-secret-token-256bit", POW_ZERO_BITS: "16" };

async function call(path, method = "GET", body = null, headers = {}) {
  const req = new Request(`https://example.workers.dev${path}`, { method, body, headers });
  const res = await worker.fetch(req, env);
  return [res.status, await res.json()];
}

function powHeaders(raw, ts, ip, client = "tarndsp-v1", timestampHeader = "X-TarnDSP-Timestamp") {
  return {
    "Content-Type": "application/json",
    "X-TarnDSP-Client": client,
    [timestampHeader]: String(ts),
    "X-TarnDSP-Nonce": solvePow(raw, ts),
    "CF-Connecting-IP": ip,
  };
}

// Route locks and health endpoint.
assert.equal((await call("/healthz"))[0], 200);
assert.equal((await call("/nope", "POST", "{}"))[0], 404);
assert.equal((await call("/v1/crash", "GET"))[0], 405);
assert.equal((await call("/v1/feedback", "GET"))[0], 405);

// Both administrative endpoints use the same constant-time Bearer token check.
assert.equal((await call("/v1/admin/groups"))[0], 401);
assert.equal((await call("/v1/admin/groups", "GET", null, { Authorization: "Bearer wrong" }))[0], 401);
assert.equal((await call("/v1/admin/groups", "GET", null, { Authorization: "Bearer test-secret-token-256bit" }))[0], 200);
assert.equal((await call("/v1/admin/feedback"))[0], 401);
assert.equal((await call("/v1/admin/feedback", "GET", null, { Authorization: "Bearer wrong" }))[0], 401);

// Missing client header, missing PoW, and oversized payloads are rejected.
assert.equal((await call("/v1/crash", "POST", "{}", { "Content-Type": "application/json" }))[0], 403);
assert.equal((await call("/v1/crash", "POST", "{}", { "Content-Type": "application/json", "X-TarnDSP-Client": "tarndsp-v1" }))[0], 403);
assert.equal((await call("/v1/crash", "POST", "A".repeat(26000), { "Content-Type": "application/json", "X-TarnDSP-Client": "tarndsp-v1" }))[0], 413);
assert.equal((await call("/v1/feedback", "POST", "{}", { "Content-Type": "application/json" }))[0], 403);
assert.equal((await call("/v1/feedback", "POST", "A".repeat(26000), { "Content-Type": "application/json", "X-TarnDSP-Client": "tarndsp-v1" }))[0], 413);

// Valid crash PoW, grouping, and PII scrubbing.
const ts = Math.floor(Date.now() / 1000);
const p1 = {
  schemaVersion: 1,
  appVersion: "0.5.0",
  versionCode: 55,
  crashType: "java",
  exception: "NullPointerException user@example.com 203.0.113.9",
  stackTrace: "at me.timschneeberger.rootlessjamesdsp.service.Foo.bar(Foo.kt:42)\n/home/bob/key.pem",
};
const raw1 = JSON.stringify(p1);
const h1 = powHeaders(raw1, ts, "198.51.100.7", "tarndsp-v1", "X-TarnDSP-Ts");
const [c1, r1] = await call("/v1/crash", "POST", raw1, h1);
assert.equal(c1, 202);
assert.equal(r1.groupCount, 1);
assert.equal((await call("/v1/crash", "POST", raw1, h1))[0], 409);

// Leading-zero timestamp replay bypass is blocked (canonicalized replay key).
const h1LeadingZero = { ...h1, "X-TarnDSP-Ts": `0${ts}` };
assert.equal((await call("/v1/crash", "POST", raw1, h1LeadingZero))[0], 409);

// Oversized streamed body without Content-Length header is aborted at MAX_BODY_BYTES + 1 with 413.
let chunksSent = 0;
const bigStream = new ReadableStream({
  pull(controller) {
    chunksSent++;
    controller.enqueue(new Uint8Array(8192).fill(65));
    if (chunksSent >= 10) controller.close();
  },
});
const streamReq = new Request("https://example.workers.dev/v1/crash", {
  method: "POST",
  headers: { "Content-Type": "application/json", "X-TarnDSP-Client": "tarndsp-v1" },
  body: bigStream,
  duplex: "half",
});
assert.equal((await worker.fetch(streamReq, env)).status, 413);
assert.ok(chunksSent < 10, `expected early abort on overflow stream, got ${chunksSent} chunks`);

// Invalid POW_ZERO_BITS env (e.g. NaN / 0) falls back to safe default 16 bits instead of bypassing PoW.
const badPowEnv = { CRASH_KV: new MockKV(), ADMIN_TOKEN: "test-secret-token-256bit", POW_ZERO_BITS: "not-a-number" };
const badPowReq = new Request("https://example.workers.dev/v1/crash", {
  method: "POST",
  headers: {
    "Content-Type": "application/json",
    "X-TarnDSP-Client": "tarndsp-v1",
    "X-TarnDSP-Ts": String(ts),
    "X-TarnDSP-Nonce": "invalid",
    "CF-Connecting-IP": "198.51.100.99",
  },
  body: raw1,
});
assert.equal((await worker.fetch(badPowReq, badPowEnv)).status, 403);

// Same crash signature with a different line number groups together.
const p2 = { ...p1, stackTrace: "at me.timschneeberger.rootlessjamesdsp.service.Foo.bar(Foo.kt:99)\n" };
const raw2 = JSON.stringify(p2);
const h2 = powHeaders(raw2, ts, "198.51.100.7", "tarndsp-v1", "X-TarnDSP-Ts");
const [c2, r2] = await call("/v1/crash", "POST", raw2, h2);
assert.equal(c2, 202);
assert.equal(r2.groupId, r1.groupId);
assert.equal(r2.groupCount, 2);

// Feedback schema rejects unknown top-level and nested device fields.
const invalidTop = JSON.stringify({
  schemaVersion: 1, appVersion: "0.7.0", versionCode: 59,
  category: "Idea / Suggestion", message: "A useful idea", unexpected: true,
});
assert.equal((await call("/v1/feedback", "POST", invalidTop, powHeaders(invalidTop, ts, "203.0.113.20")))[0], 400);
const invalidDevice = JSON.stringify({
  schemaVersion: 1, appVersion: "0.7.0", versionCode: 59,
  category: "Bug / Glitch", message: "A small issue", deviceInfo: { email: "user@example.com" },
});
assert.equal((await call("/v1/feedback", "POST", invalidDevice, powHeaders(invalidDevice, ts, "203.0.113.21")))[0], 400);

// A valid feedback report is scrubbed and stored in the bounded index.
await env.CRASH_KV.put("feedback_index", JSON.stringify(Array.from({ length: 200 }, (_, i) => ({ id: `old-${i}` }))));
const feedbackPayload = {
  schemaVersion: 1,
  appVersion: "0.7.0",
  versionCode: 59,
  category: "Bug / Glitch",
  message: "Great sound. Contact user@example.com at 203.0.113.44, ipv6 2001:db8::1 fe80::1ff:fe23:4567:890a ::ffff:203.0.113.9, keep std::vector 12:34:56, bt AA:BB:CC:DD:EE:FF, Bearer eyJhbGciOiJIUzI1NiJ9.abc-def_123/456+789==, see /home/alex/preset.json, /data/user/0/com.app/files/a, /sdcard/Download/x.wav, token=secret123",
  deviceInfo: {
    androidSdk: 36,
    androidRelease: "16",
    model: "Pixel 10",
    captureMode: "media_projection",
    activeModules: ["peq", "token=private-value"],
  },
};
const feedbackRaw = JSON.stringify(feedbackPayload);
const feedbackHeaders = powHeaders(feedbackRaw, ts, "203.0.113.22");
const [feedbackStatus, feedbackResult] = await call("/v1/feedback", "POST", feedbackRaw, feedbackHeaders);
assert.equal(feedbackStatus, 202);
assert.equal(feedbackResult.accepted, true);
assert.equal((await call("/v1/feedback", "POST", feedbackRaw, feedbackHeaders))[0], 409);
const feedbackIndex = await env.CRASH_KV.get("feedback_index", "json");
assert.equal(feedbackIndex.length, 200);
assert.equal(feedbackIndex[0].category, "Bug / Glitch");
assert.ok(feedbackIndex[0].message.includes("<redacted-email>"));
assert.ok(feedbackIndex[0].message.includes("<redacted-ip>"));
assert.ok(!feedbackIndex[0].message.includes("2001:db8::1"));
assert.ok(!feedbackIndex[0].message.includes("fe80::1ff:fe23:4567:890a"));
assert.ok(!feedbackIndex[0].message.includes("::ffff:203.0.113.9"));
assert.ok(feedbackIndex[0].message.includes("std::vector"));
assert.ok(feedbackIndex[0].message.includes("12:34:56"));
assert.ok(feedbackIndex[0].message.includes("<redacted-mac>"));
assert.ok(!feedbackIndex[0].message.includes("AA:BB:CC:DD:EE:FF"));
assert.ok(!feedbackIndex[0].message.includes("eyJhbGciOiJIUzI1NiJ9"));
assert.ok(!feedbackIndex[0].message.includes("/data/user/0/"));
assert.ok(!feedbackIndex[0].message.includes("/sdcard/Download/"));
assert.ok(feedbackIndex[0].message.includes("<redacted-path>"));
assert.ok(feedbackIndex[0].message.includes("<redacted-secret>"));
assert.equal(feedbackIndex[0].deviceInfo.model, "Pixel 10");
assert.equal(feedbackIndex[0].deviceInfo.activeModules[1], "<redacted-secret>");
assert.equal((await call("/v1/admin/feedback", "GET", null, { Authorization: "Bearer test-secret-token-256bit" }))[0], 200);

// Per-IP caps are shared by crash and feedback routes.
for (let i = 0; i < 4; i++) {
  const px = JSON.stringify({ ...p1, exception: `OtherErr ${i}` });
  const headers = powHeaders(px, ts, "198.51.100.7", "tarndsp-v1", "X-TarnDSP-Ts");
  const [status] = await call("/v1/crash", "POST", px, headers);
  assert.equal(status, i < 3 ? 202 : 429);
}
const limitedFeedback = JSON.stringify({
  schemaVersion: 1, appVersion: "0.7.0", versionCode: 59,
  category: "General feedback", message: "Please add this feature",
});
assert.equal((await call("/v1/feedback", "POST", limitedFeedback, powHeaders(limitedFeedback, ts, "198.51.100.7")))[0], 429);

// The shared global daily cap also blocks feedback intake.
const dayKey = `daily:${new Date().toISOString().slice(0, 10)}`;
await env.CRASH_KV.put(dayKey, "200");
const cappedFeedback = JSON.stringify({
  schemaVersion: 1, appVersion: "0.7.0", versionCode: 59,
  category: "General feedback", message: "Please add this feature",
});
assert.equal((await call("/v1/feedback", "POST", cappedFeedback, powHeaders(cappedFeedback, ts, "203.0.113.23")))[0], 429);

// Admin groups still return scrubbed crash samples after both routes are used.
const [adminStatus, adminResult] = await call("/v1/admin/groups", "GET", null, {
  Authorization: "Bearer test-secret-token-256bit",
});
assert.equal(adminStatus, 200);
const group = adminResult.groups[r1.groupId];
assert.equal(group.count, 2);
assert.ok(!group.samples[0].exception.includes("user@example.com"));
assert.ok(group.samples[0].exception.includes("<redacted-email>"));
assert.ok(!group.samples[0].exception.includes("203.0.113.9"));

// Zero-ID anonymous daily ping route locks, strict validation, rate limit, and admin stats.
assert.equal((await call("/v1/ping", "GET"))[0], 405);
assert.equal((await call("/v1/admin/stats", "POST", "{}"))[0], 405);
assert.equal((await call("/v1/admin/stats"))[0], 401);
assert.equal((await call("/v1/admin/stats", "GET", null, { Authorization: "Bearer wrong" }))[0], 401);

const pingJsonHeaders = (ip) => ({ "Content-Type": "application/json", "CF-Connecting-IP": ip });
assert.equal((await call("/v1/ping", "POST", JSON.stringify({ v: "0.7.0" }), { "Content-Type": "text/plain" }))[0], 415);
assert.equal((await call("/v1/ping", "POST", "A".repeat(300), pingJsonHeaders("203.0.113.50")))[0], 413);
assert.equal((await call("/v1/ping", "POST", "{bad json", pingJsonHeaders("203.0.113.50")))[0], 400);
assert.equal((await call("/v1/ping", "POST", JSON.stringify({}), pingJsonHeaders("203.0.113.50")))[0], 400);
assert.equal((await call("/v1/ping", "POST", JSON.stringify({ v: "0.7.0", id: "abc" }), pingJsonHeaders("203.0.113.50")))[0], 400);
assert.equal((await call("/v1/ping", "POST", JSON.stringify({ v: "0.7.0-bad space" }), pingJsonHeaders("203.0.113.50")))[0], 400);
assert.equal((await call("/v1/ping", "POST", JSON.stringify({ v: "../secret" }), pingJsonHeaders("203.0.113.50")))[0], 400);
assert.equal((await call("/v1/ping", "POST", JSON.stringify({ v: 123 }), pingJsonHeaders("203.0.113.50")))[0], 400);

// Streamed oversized ping without Content-Length is aborted at MAX_PING_BODY_BYTES + 1 with 413.
const bigPingReq = new Request("https://example.workers.dev/v1/ping", {
  method: "POST",
  headers: { "Content-Type": "application/json", "CF-Connecting-IP": "203.0.113.50" },
  body: new ReadableStream({
    start(controller) {
      controller.enqueue(new Uint8Array(300).fill(65));
      controller.close();
    },
  }),
  duplex: "half",
});
assert.equal((await worker.fetch(bigPingReq, env)).status, 413);

// Valid pings return 204 with security headers and increment daily + version counters only (zero IP/ID stored).
const pingRes1 = await worker.fetch(new Request("https://example.workers.dev/v1/ping", {
  method: "POST",
  headers: pingJsonHeaders("203.0.113.51"),
  body: JSON.stringify({ v: "0.7.0" }),
}), env);
assert.equal(pingRes1.status, 204);
assert.equal(pingRes1.headers.get("X-Content-Type-Options"), "nosniff");
assert.equal(pingRes1.headers.get("Cache-Control"), "no-store");

const pingRes2 = await worker.fetch(new Request("https://example.workers.dev/v1/ping", {
  method: "POST",
  headers: pingJsonHeaders("203.0.113.52"),
  body: JSON.stringify({ v: "0.7.0-beta.1" }),
}), env);
assert.equal(pingRes2.status, 204);

const pingRes3 = await worker.fetch(new Request("https://example.workers.dev/v1/ping", {
  method: "POST",
  headers: pingJsonHeaders("203.0.113.53"),
  body: JSON.stringify({ v: "0.7.0" }),
}), env);
assert.equal(pingRes3.status, 204);

// Daily counter key uses a 90-day TTL and zero raw IPs appear anywhere in KV.
const todayUtc = new Date().toISOString().slice(0, 10);
assert.equal(env.CRASH_KV.options.get(`stats:dau:${todayUtc}`)?.expirationTtl, 90 * 24 * 3600);
for (const [k, v] of env.CRASH_KV.map.entries()) {
  if (k.startsWith("stats:")) {
    assert.ok(!k.includes("203.0.113.51") && !v.includes("203.0.113.51"));
    assert.ok(/^\d+$/.test(v));
  }
}

// Per-IP hashed rate limit also guards /v1/ping (5/hr max).
for (let i = 0; i < 6; i++) {
  const res = await worker.fetch(new Request("https://example.workers.dev/v1/ping", {
    method: "POST",
    headers: pingJsonHeaders("203.0.113.59"),
    body: JSON.stringify({ v: "0.7.0" }),
  }), env);
  assert.equal(res.status, i < 5 ? 204 : 429);
}

// Authenticated GET /v1/admin/stats returns 30-day DAU and per-version totals.
const [statsStatus, statsResult] = await call("/v1/admin/stats", "GET", null, {
  Authorization: "Bearer test-secret-token-256bit",
});
assert.equal(statsStatus, 200);
assert.equal(Object.keys(statsResult.dau).length, 30);
assert.equal(statsResult.dau[todayUtc], 8);
assert.equal(statsResult.versions["0.7.0"], 7);
assert.equal(statsResult.versions["0.7.0-beta.1"], 1);

console.log("ALL CRASH + FEEDBACK + PING SECURITY, STORAGE, SCRUBBING, RATE-LIMIT, AND ADMIN TESTS PASSED!");
