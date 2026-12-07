import assert from "node:assert/strict";
import crypto from "node:crypto";
import worker from "./src/index.js";

class MockKV {
  constructor() {
    this.map = new Map();
  }
  async get(key, type) {
    const val = this.map.get(key);
    if (val === undefined) return null;
    return type === "json" ? JSON.parse(val) : val;
  }
  async put(key, value) {
    this.map.set(key, String(value));
  }
}

function solvePow(rawStr, ts) {
  const bsha = crypto.createHash("sha256").update(rawStr).digest("hex");
  for (let n = 0; ; n++) {
    const nonce = `n${n}`;
    const d = crypto.createHash("sha256").update(`${ts}:${nonce}:${bsha}`).digest();
    if (d[0] === 0 && d[1] === 0) return nonce;
  }
}

const env = { CRASH_KV: new MockKV(), ADMIN_TOKEN: "test-secret-token-256bit", POW_ZERO_BITS: "16" };

async function call(path, method = "GET", body = null, headers = {}) {
  const req = new Request(`https://example.workers.dev${path}`, { method, body, headers });
  const res = await worker.fetch(req, env);
  return [res.status, await res.json()];
}

// 1. Health & bad route & bad method
assert.equal((await call("/healthz"))[0], 200);
assert.equal((await call("/nope", "POST", "{}"))[0], 404);
assert.equal((await call("/v1/crash", "GET"))[0], 405);

// 2. Auth on admin endpoint
assert.equal((await call("/v1/admin/groups"))[0], 401);
assert.equal((await call("/v1/admin/groups", "GET", null, { Authorization: "Bearer wrong" }))[0], 401);
assert.equal((await call("/v1/admin/groups", "GET", null, { Authorization: "Bearer test-secret-token-256bit" }))[0], 200);

// 3. Missing client header, missing PoW, oversized body
assert.equal((await call("/v1/crash", "POST", "{}", { "Content-Type": "application/json" }))[0], 403);
assert.equal((await call("/v1/crash", "POST", "{}", { "Content-Type": "application/json", "X-TarnDSP-Client": "tarndsp-v1" }))[0], 403);
assert.equal((await call("/v1/crash", "POST", "A".repeat(26000), { "Content-Type": "application/json", "X-TarnDSP-Client": "tarndsp-v1" }))[0], 413);

// 4. Valid PoW + grouping + PII scrubbing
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
const n1 = solvePow(raw1, ts);
const h1 = {
  "Content-Type": "application/json",
  "X-TarnDSP-Client": "tarndsp-v1",
  "X-TarnDSP-Ts": String(ts),
  "X-TarnDSP-Nonce": n1,
  "CF-Connecting-IP": "198.51.100.7",
};
const [c1, r1] = await call("/v1/crash", "POST", raw1, h1);
assert.equal(c1, 202);
assert.equal(r1.groupCount, 1);

// 5. Exact replay -> 409
assert.equal((await call("/v1/crash", "POST", raw1, h1))[0], 409);

// 6. Same signature (different line number) -> same groupId (count 2)
const p2 = { ...p1, stackTrace: "at me.timschneeberger.rootlessjamesdsp.service.Foo.bar(Foo.kt:99)\n" };
const raw2 = JSON.stringify(p2);
const n2 = solvePow(raw2, ts);
const [c2, r2] = await call("/v1/crash", "POST", raw2, { ...h1, "X-TarnDSP-Nonce": n2 });
assert.equal(c2, 202);
assert.equal(r2.groupId, r1.groupId);
assert.equal(r2.groupCount, 2);

// 7. Per-IP rate limit (5/hr -> 6th blocked with 429)
for (let i = 0; i < 4; i++) {
  const px = JSON.stringify({ ...p1, exception: `OtherErr ${i}` });
  const nx = solvePow(px, ts);
  const [cx] = await call("/v1/crash", "POST", px, { ...h1, "X-TarnDSP-Nonce": nx });
  assert.equal(cx, i < 3 ? 202 : 429);
}

// 8. Admin pull returns scrubbed grouped crashes
const [ca, ra] = await call("/v1/admin/groups", "GET", null, {
  Authorization: "Bearer test-secret-token-256bit",
});
assert.equal(ca, 200);
const grp = ra.groups[r1.groupId];
assert.equal(grp.count, 2);
assert.ok(!grp.samples[0].exception.includes("user@example.com"));
assert.ok(grp.samples[0].exception.includes("<redacted-email>"));
assert.ok(!grp.samples[0].exception.includes("203.0.113.9"));

console.log("ALL 10 CLOUDFLARE WORKER SECURITY + GROUPING + ADMIN AUTH TESTS PASSED!");
