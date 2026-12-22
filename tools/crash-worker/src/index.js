/**
 * TarnDSP Hardened Crash Collector — Cloudflare Worker (Zero Inbound Home Ports!)
 *
 * Security & anti-abuse layers (all enforced at the Cloudflare edge):
 *  1. Strict route/method lock: POST /v1/crash, POST /v1/feedback, POST /v1/ping, GET /healthz, admin reads (auth)
 *  2. Hard payload limits (24 KB crash/feedback, 256 B ping; header + byte-length check before JSON parsing)
 *  3. Client header + 16-bit SHA-256 Proof-of-Work + ±15 min timestamp replay window (crash/feedback)
 *  4. Per-IP hashed rate limiting (5/hr) + Global daily ingestion cap (200/day crash/feedback)
 *  5. Strict JSON schema whitelist + server-side PII scrubbing (emails, IPs, paths, tokens)
 *  6. Bounded KV storage: normalized crash grouping (max 100 groups, 5 samples/group) + 90-day daily ping counts
 *  7. Constant-time Bearer token auth on GET /v1/admin/* for hpdevkev outbound pulls
 */

const MAX_BODY_BYTES = 24 * 1024;
const MAX_PING_BODY_BYTES = 256;
const POW_ZERO_BITS = 16;
const MIN_POW_ZERO_BITS = 12;
const MAX_POW_ZERO_BITS = 24;
const TIMESTAMP_SKEW_SECS = 15 * 60;
const IP_LIMIT_PER_HOUR = 5;
const GLOBAL_DAILY_CAP = 200;
const MAX_GROUPS = 100;
const MAX_SAMPLES_PER_GROUP = 5;
const MAX_SUMMARY_KEYS = 20;
const MAX_FEEDBACK_ITEMS = 200;
const STATS_DAU_DAYS = 30;
const STATS_DAU_TTL_SECS = 90 * 24 * 3600;
const MAX_VERSION_KEYS = 500;
const PING_VERSION_RE = /^[0-9]{1,2}\.[0-9]{1,2}\.[0-9]{1,2}(?:-[a-zA-Z0-9.]{1,16})?$/;
const EXPECTED_CLIENT = "tarndsp-v1";

const ALLOWED_TOP_KEYS = new Set([
  "schemaVersion",
  "appVersion",
  "versionCode",
  "crashType",
  "exception",
  "stackTrace",
  "deviceInfo",
]);

const ALLOWED_DEVICE_KEYS = new Set([
  "androidSdk",
  "androidRelease",
  "abi",
  "manufacturer",
  "model",
  "captureMode",
  "activeModules",
]);

const ALLOWED_FEEDBACK_KEYS = new Set([
  "schemaVersion",
  "appVersion",
  "versionCode",
  "category",
  "message",
  "deviceInfo",
]);

const FEEDBACK_CATEGORIES = new Set([
  "Idea / Suggestion",
  "Bug / Glitch",
  "General feedback",
]);

const PII_PATTERNS = [
  [/[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}/g, "<redacted-email>"],
  [/\b(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}\b/g, "<redacted-mac>"],
  [/(?<![A-Za-z0-9_:])(?:(?:(?:[0-9A-Fa-f]{1,4}:){1,4}:|::(?:[fF]{4}(?::0{1,4})?:)?)(?:\d{1,3}\.){3}\d{1,3}|(?:[0-9A-Fa-f]{1,4}:){7}[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,6}:[0-9A-Fa-f]{1,4}|(?:[0-9A-Fa-f]{1,4}:){1,5}(?::[0-9A-Fa-f]{1,4}){1,2}|(?:[0-9A-Fa-f]{1,4}:){1,4}(?::[0-9A-Fa-f]{1,4}){1,3}|(?:[0-9A-Fa-f]{1,4}:){1,3}(?::[0-9A-Fa-f]{1,4}){1,4}|(?:[0-9A-Fa-f]{1,4}:){1,2}(?::[0-9A-Fa-f]{1,4}){1,5}|[0-9A-Fa-f]{1,4}:(?::[0-9A-Fa-f]{1,4}){1,6}|:(?::[0-9A-Fa-f]{1,4}){1,7}|(?:[0-9A-Fa-f]{1,4}:){1,7}:)(?![A-Za-z0-9_:])/g, "<redacted-ip>"],
  [/\b(?:\d{1,3}\.){3}\d{1,3}\b/g, "<redacted-ip>"],
  [/\/(?:home|Users|storage\/emulated\/\d+|sdcard|data\/(?:user\/\d+|data))\/[^\s:,)"']+/g, "<redacted-path>"],
  [/\b(?:bearer|token|secret|apikey|api_key|password)\s*[:=]\s*[^\s,;"']+/gi, "<redacted-secret>"],
  [/\bBearer\s+[A-Za-z0-9._\-~+/]+=*/gi, "<redacted-secret>"],
  [/\b(?:gh[po]|github_pat)_[A-Za-z0-9_]+\b/g, "<redacted-token>"],
];

function jsonResponse(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: {
      "Content-Type": "application/json",
      "X-Content-Type-Options": "nosniff",
      "Cache-Control": "no-store",
    },
  });
}

function noContentResponse() {
  return new Response(null, {
    status: 204,
    headers: {
      "X-Content-Type-Options": "nosniff",
      "Cache-Control": "no-store",
    },
  });
}

function isAuthorizedAdmin(request, env) {
  const expectedToken = env.ADMIN_TOKEN || "";
  const auth = request.headers.get("Authorization") || "";
  const provided = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
  return Boolean(expectedToken && timingSafeEqualStr(provided, expectedToken));
}

function utcDateDaysAgo(daysAgo) {
  const d = new Date();
  d.setUTCHours(0, 0, 0, 0);
  d.setUTCDate(d.getUTCDate() - daysAgo);
  return d.toISOString().slice(0, 10);
}

async function handlePing(request, env) {
  if (request.method.toUpperCase() !== "POST") {
    return jsonResponse({ error: "method not allowed" }, 405);
  }

  const ctype = (request.headers.get("Content-Type") || "").split(";")[0].trim().toLowerCase();
  if (ctype !== "application/json") {
    return jsonResponse({ error: "json required" }, 415);
  }

  const clHeader = request.headers.get("Content-Length");
  if (clHeader !== null) {
    const cl = Number.parseInt(clHeader, 10);
    if (!Number.isFinite(cl) || cl <= 0 || cl > MAX_PING_BODY_BYTES) {
      return jsonResponse({ error: "payload too large" }, 413);
    }
  }

  const rawBytes = await readBodyBounded(request, MAX_PING_BODY_BYTES);
  if (rawBytes === null || rawBytes.length === 0 || rawBytes.length > MAX_PING_BODY_BYTES) {
    return jsonResponse({ error: "payload too large" }, 413);
  }

  let payload;
  try {
    payload = JSON.parse(new TextDecoder().decode(rawBytes));
  } catch {
    return jsonResponse({ error: "malformed json" }, 400);
  }

  if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
    return jsonResponse({ error: "json object required" }, 400);
  }
  const keys = Object.keys(payload);
  if (keys.length !== 1 || keys[0] !== "v") {
    return jsonResponse({ error: "invalid payload fields" }, 400);
  }
  if (typeof payload.v !== "string" || !PING_VERSION_RE.test(payload.v)) {
    return jsonResponse({ error: "invalid version" }, 400);
  }

  const todayUtc = new Date().toISOString().slice(0, 10);
  const dayKey = `daily:${todayUtc}`;
  const clientIp = request.headers.get("CF-Connecting-IP") || "unknown";
  const ipHash = toHex(await sha256Bytes(`ip:${clientIp}:${dayKey}`)).slice(0, 16);
  const hourSlot = Math.floor(Date.now() / 3600000);
  const ipKey = `rl:${ipHash}:${hourSlot}`;
  const ipCount = Number.parseInt((await env.CRASH_KV.get(ipKey)) || "0", 10);
  if (ipCount >= IP_LIMIT_PER_HOUR) {
    return jsonResponse({ error: "rate limit exceeded" }, 429);
  }

  const dauKey = `stats:dau:${todayUtc}`;
  const verKey = `stats:ver:${payload.v}`;
  const [dauRaw, verRaw] = await Promise.all([
    env.CRASH_KV.get(dauKey),
    env.CRASH_KV.get(verKey),
  ]);
  const dauCount = Number.parseInt(dauRaw || "0", 10) || 0;
  const verCount = Number.parseInt(verRaw || "0", 10) || 0;

  await Promise.all([
    env.CRASH_KV.put(ipKey, String(ipCount + 1), { expirationTtl: 3600 }),
    env.CRASH_KV.put(dauKey, String(dauCount + 1), { expirationTtl: STATS_DAU_TTL_SECS }),
    env.CRASH_KV.put(verKey, String(verCount + 1)),
  ]);
  return noContentResponse();
}

async function handleAdminStats(request, env) {
  if (request.method.toUpperCase() !== "GET") {
    return jsonResponse({ error: "method not allowed" }, 405);
  }
  if (!isAuthorizedAdmin(request, env)) {
    return jsonResponse({ error: "unauthorized" }, 401);
  }

  const dates = [];
  for (let i = STATS_DAU_DAYS - 1; i >= 0; i--) {
    dates.push(utcDateDaysAgo(i));
  }
  const dauValues = await Promise.all(
    dates.map((date) => env.CRASH_KV.get(`stats:dau:${date}`))
  );
  const dau = {};
  for (let i = 0; i < dates.length; i++) {
    dau[dates[i]] = Number.parseInt(dauValues[i] || "0", 10) || 0;
  }

  const versionKeys = [];
  if (typeof env.CRASH_KV.list === "function") {
    let cursor;
    do {
      const page = await env.CRASH_KV.list(
        cursor ? { prefix: "stats:ver:", cursor } : { prefix: "stats:ver:" }
      );
      for (const entry of page.keys || []) {
        if (entry && typeof entry.name === "string") {
          versionKeys.push(entry.name);
          if (versionKeys.length >= MAX_VERSION_KEYS) break;
        }
      }
      cursor = page.list_complete ? undefined : page.cursor;
    } while (cursor && versionKeys.length < MAX_VERSION_KEYS);
  }
  versionKeys.sort();

  const verValues = await Promise.all(versionKeys.map((key) => env.CRASH_KV.get(key)));
  const versions = {};
  for (let i = 0; i < versionKeys.length; i++) {
    const version = versionKeys[i].slice("stats:ver:".length);
    versions[version] = Number.parseInt(verValues[i] || "0", 10) || 0;
  }

  return jsonResponse({
    generatedAt: new Date().toISOString().replace(/\.\d{3}Z$/, "Z"),
    dau,
    versions,
  }, 200);
}

function scrubText(text, maxLen) {
  let s = String(text).replace(/\0/g, "").slice(0, maxLen);
  for (const [re, repl] of PII_PATTERNS) {
    s = s.replace(re, repl);
  }
  return s.trim();
}

async function sha256Bytes(data) {
  const buf = typeof data === "string" ? new TextEncoder().encode(data) : data;
  const hash = await crypto.subtle.digest("SHA-256", buf);
  return new Uint8Array(hash);
}

function toHex(bytes) {
  let out = "";
  for (let i = 0; i < bytes.length; i++) {
    out += bytes[i].toString(16).padStart(2, "0");
  }
  return out;
}

function leadingZeroBits(bytes) {
  let bits = 0;
  for (let i = 0; i < bytes.length; i++) {
    const b = bytes[i];
    if (b === 0) {
      bits += 8;
    } else {
      bits += Math.clz32(b) - 24;
      break;
    }
  }
  return bits;
}

function timingSafeEqualStr(a, b) {
  if (typeof a !== "string" || typeof b !== "string") return false;
  const enc = new TextEncoder();
  const ab = enc.encode(a);
  const bb = enc.encode(b);
  if (ab.length !== bb.length || ab.length === 0) return false;
  let diff = 0;
  for (let i = 0; i < ab.length; i++) {
    diff |= ab[i] ^ bb[i];
  }
  return diff === 0;
}

function resolvePowBits(env) {
  const raw = env && env.POW_ZERO_BITS !== undefined ? env.POW_ZERO_BITS : POW_ZERO_BITS;
  const parsed = Number.parseInt(String(raw), 10);
  if (Number.isInteger(parsed) && parsed >= MIN_POW_ZERO_BITS && parsed <= MAX_POW_ZERO_BITS) {
    return parsed;
  }
  return POW_ZERO_BITS;
}

async function readBodyBounded(request, maxBytes) {
  if (!request.body) return new Uint8Array(0);
  const reader = request.body.getReader();
  const chunks = [];
  let total = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      const chunk = value instanceof Uint8Array ? value : new Uint8Array(value);
      total += chunk.byteLength;
      if (total > maxBytes) {
        await reader.cancel();
        return null;
      }
      chunks.push(chunk);
    }
  } finally {
    try {
      reader.releaseLock();
    } catch {}
  }
  const merged = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    merged.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return merged;
}

function incrementSummaryKey(map, key) {
  if (Object.prototype.hasOwnProperty.call(map, key)) {
    map[key] += 1;
  } else if (Object.keys(map).length < MAX_SUMMARY_KEYS) {
    map[key] = 1;
  }
}

async function verifyPow(tsStr, nonce, bodyShaHex, powBits) {
  if (!tsStr || !nonce || nonce.length > 64) {
    return [false, "missing pow headers", null];
  }
  if (!/^\d{9,12}$/.test(tsStr)) {
    return [false, "bad timestamp", null];
  }
  const ts = Number.parseInt(tsStr, 10);
  const now = Math.floor(Date.now() / 1000);
  if (Math.abs(now - ts) > TIMESTAMP_SKEW_SECS) {
    return [false, "timestamp out of window", null];
  }
  const digest = await sha256Bytes(`${ts}:${nonce}:${bodyShaHex}`);
  if (leadingZeroBits(digest) < powBits) {
    return [false, "insufficient pow", null];
  }
  return [true, "ok", ts];
}

async function normalizeSignature(crashType, exc, trace) {
  const norm = (s) =>
    s
      .replace(/0x[0-9a-fA-F]+/g, "0xADDR")
      .replace(/:\d+\)/g, ":N)")
      .replace(/\b\d{4,}\b/g, "#")
      .trim();

  const excNorm = norm(exc).slice(0, 100);
  const lines = trace.split(/\r?\n/);
  const frames = [];
  for (const rawLine of lines) {
    const line = rawLine.trim();
    if (!line) continue;
    if (crashType === "java") {
      if (line.startsWith("at ") || line.includes("tarndsp") || line.includes("rootlessjamesdsp")) {
        frames.push(norm(line).slice(0, 140));
      }
    } else if (
      line.includes("libjamesdsp") ||
      line.includes("libjdsp") ||
      line.includes("SIG") ||
      line.includes("ABORT") ||
      line.includes("#00") ||
      line.includes("#01") ||
      line.includes("#02") ||
      line.includes("pc ")
    ) {
      frames.push(norm(line).slice(0, 140));
    }
    if (frames.length >= 4) break;
  }
  if (frames.length === 0) {
    for (const rawLine of lines.slice(0, 3)) {
      const line = rawLine.trim();
      if (line) frames.push(norm(line).slice(0, 140));
    }
  }
  const sigInput = `${crashType}|${excNorm}|${frames.join("|")}`;
  const groupId = toHex(await sha256Bytes(sigInput)).slice(0, 12);
  const title = `[${crashType.toUpperCase()}] ${excNorm || "Unknown crash"}`.slice(0, 120);
  return { groupId, title };
}

function validatePayload(payload) {
  if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
    return "json object required";
  }
  for (const k of Object.keys(payload)) {
    if (!ALLOWED_TOP_KEYS.has(k)) return "unknown fields";
  }
  if (payload.schemaVersion !== 1) return "unsupported schemaVersion";
  if (payload.crashType !== "java" && payload.crashType !== "native") return "invalid crashType";
  if (typeof payload.appVersion !== "string" || !payload.appVersion.trim()) return "invalid appVersion";
  if (!Number.isInteger(payload.versionCode) || payload.versionCode < 1 || payload.versionCode > 999999) {
    return "invalid versionCode";
  }
  if (typeof payload.exception !== "string" || !payload.exception.trim()) return "invalid exception";
  if (typeof payload.stackTrace !== "string" || !payload.stackTrace.trim()) return "invalid stackTrace";
  if (payload.deviceInfo !== undefined && payload.deviceInfo !== null) {
    if (typeof payload.deviceInfo !== "object" || Array.isArray(payload.deviceInfo)) {
      return "invalid deviceInfo";
    }
    for (const k of Object.keys(payload.deviceInfo)) {
      if (!ALLOWED_DEVICE_KEYS.has(k)) return "unknown deviceInfo fields";
    }
  }
  return null;
}

function validateFeedbackPayload(payload) {
  if (!payload || typeof payload !== "object" || Array.isArray(payload)) {
    return "json object required";
  }
  for (const key of Object.keys(payload)) {
    if (!ALLOWED_FEEDBACK_KEYS.has(key)) return "unknown fields";
  }
  if (payload.schemaVersion !== 1) return "unsupported schemaVersion";
  if (typeof payload.appVersion !== "string" || !payload.appVersion.trim()) return "invalid appVersion";
  if (!Number.isInteger(payload.versionCode) || payload.versionCode < 1 || payload.versionCode > 999999) {
    return "invalid versionCode";
  }
  if (!FEEDBACK_CATEGORIES.has(payload.category)) return "invalid category";
  if (typeof payload.message !== "string" || payload.message.trim().length < 5 || payload.message.length > 2000) {
    return "invalid message";
  }
  if (payload.deviceInfo !== undefined && payload.deviceInfo !== null) {
    if (typeof payload.deviceInfo !== "object" || Array.isArray(payload.deviceInfo)) {
      return "invalid deviceInfo";
    }
    for (const [key, value] of Object.entries(payload.deviceInfo)) {
      if (!ALLOWED_DEVICE_KEYS.has(key)) return "unknown deviceInfo fields";
      if (key === "androidSdk") {
        if (!Number.isInteger(value) || value < 21 || value > 60) return "invalid deviceInfo";
      } else if (key === "activeModules") {
        if (!Array.isArray(value) || value.length > 40 || value.some((entry) => typeof entry !== "string")) {
          return "invalid deviceInfo";
        }
      } else if (typeof value !== "string") {
        return "invalid deviceInfo";
      }
    }
  }
  return null;
}

function cleanFeedbackDeviceInfo(deviceInfo) {
  if (!deviceInfo || typeof deviceInfo !== "object" || Array.isArray(deviceInfo)) return null;
  const cleaned = {};
  for (const [key, value] of Object.entries(deviceInfo)) {
    if (!ALLOWED_DEVICE_KEYS.has(key)) continue;
    if (key === "androidSdk" && Number.isInteger(value) && value >= 21 && value <= 60) {
      cleaned[key] = value;
    } else if (key === "activeModules" && Array.isArray(value)) {
      cleaned[key] = value.slice(0, 20).map((entry) => scrubText(entry, 32));
    } else if (typeof value === "string") {
      cleaned[key] = scrubText(value, 48);
    }
  }
  return cleaned;
}

async function handleFeedback(request, env) {
  if (request.method.toUpperCase() !== "POST") {
    return jsonResponse({ error: "method not allowed" }, 405);
  }
  if ((request.headers.get("X-TarnDSP-Client") || "") !== EXPECTED_CLIENT) {
    return jsonResponse({ error: "unauthorized client" }, 403);
  }

  const ctype = (request.headers.get("Content-Type") || "").split(";")[0].trim().toLowerCase();
  if (ctype !== "application/json") return jsonResponse({ error: "json required" }, 415);
  const clHeader = request.headers.get("Content-Length");
  if (clHeader !== null) {
    const cl = Number.parseInt(clHeader, 10);
    if (!Number.isFinite(cl) || cl <= 0 || cl > MAX_BODY_BYTES) {
      return jsonResponse({ error: "payload too large" }, 413);
    }
  }

  const rawBytes = await readBodyBounded(request, MAX_BODY_BYTES);
  if (rawBytes === null || rawBytes.length === 0 || rawBytes.length > MAX_BODY_BYTES) {
    return jsonResponse({ error: "payload too large" }, 413);
  }

  const bodyShaHex = toHex(await sha256Bytes(rawBytes));
  const tsStr = (request.headers.get("X-TarnDSP-Timestamp") || request.headers.get("X-TarnDSP-Ts") || "").trim();
  const nonce = (request.headers.get("X-TarnDSP-Nonce") || "").trim();
  const powBits = resolvePowBits(env);
  const [powOk, powReason, canonicalTs] = await verifyPow(tsStr, nonce, bodyShaHex, powBits);
  if (!powOk) return jsonResponse({ error: powReason }, 403);

  const replayKey = `replay:${canonicalTs}:${nonce}:${bodyShaHex.slice(0, 16)}`;
  if (await env.CRASH_KV.get(replayKey)) return jsonResponse({ error: "duplicate replay" }, 409);

  const dayKey = `daily:${new Date().toISOString().slice(0, 10)}`;
  const dailyCount = Number.parseInt((await env.CRASH_KV.get(dayKey)) || "0", 10);
  if (dailyCount >= GLOBAL_DAILY_CAP) return jsonResponse({ error: "global daily limit reached" }, 429);

  const clientIp = request.headers.get("CF-Connecting-IP") || "unknown";
  const ipHash = toHex(await sha256Bytes(`ip:${clientIp}:${dayKey}`)).slice(0, 16);
  const hourSlot = Math.floor(Date.now() / 3600000);
  const ipKey = `rl:${ipHash}:${hourSlot}`;
  const ipCount = Number.parseInt((await env.CRASH_KV.get(ipKey)) || "0", 10);
  if (ipCount >= IP_LIMIT_PER_HOUR) return jsonResponse({ error: "rate limit exceeded" }, 429);

  let payload;
  try {
    payload = JSON.parse(new TextDecoder().decode(rawBytes));
  } catch {
    return jsonResponse({ error: "malformed json" }, 400);
  }
  const validationError = validateFeedbackPayload(payload);
  if (validationError) return jsonResponse({ error: validationError }, 400);

  const item = {
    id: `${Date.now().toString(36)}-${bodyShaHex.slice(0, 16)}`,
    receivedAt: new Date().toISOString().replace(/\.\d{3}Z$/, "Z"),
    appVersion: scrubText(payload.appVersion, 24),
    versionCode: payload.versionCode,
    category: payload.category,
    message: scrubText(payload.message, 2000),
  };
  const deviceInfo = cleanFeedbackDeviceInfo(payload.deviceInfo);
  if (deviceInfo && Object.keys(deviceInfo).length > 0) item.deviceInfo = deviceInfo;

  const existing = (await env.CRASH_KV.get("feedback_index", "json")) || [];
  const feedback = Array.isArray(existing) ? existing : [];
  const boundedFeedback = [item, ...feedback].slice(0, MAX_FEEDBACK_ITEMS);

  await Promise.all([
    env.CRASH_KV.put(replayKey, "1", { expirationTtl: TIMESTAMP_SKEW_SECS * 2 }),
    env.CRASH_KV.put(ipKey, String(ipCount + 1), { expirationTtl: 3600 }),
    env.CRASH_KV.put(dayKey, String(dailyCount + 1), { expirationTtl: 90000 }),
    env.CRASH_KV.put("feedback_index", JSON.stringify(boundedFeedback)),
  ]);
  return jsonResponse({ accepted: true }, 202);
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const path = url.pathname;
    const method = request.method.toUpperCase();

    if (method === "GET" && path === "/healthz") {
      return jsonResponse({ status: "ok" }, 200);
    }

    // Authenticated admin endpoint for hpdevkev outbound crash pulls
    if (method === "GET" && path === "/v1/admin/groups") {
      if (!isAuthorizedAdmin(request, env)) {
        return jsonResponse({ error: "unauthorized" }, 401);
      }
      const rawGroups = (await env.CRASH_KV.get("groups:v1", "json")) || {};
      return jsonResponse({ groups: rawGroups }, 200);
    }

    if (method === "GET" && path === "/v1/admin/feedback") {
      if (!isAuthorizedAdmin(request, env)) {
        return jsonResponse({ error: "unauthorized" }, 401);
      }
      const feedback = (await env.CRASH_KV.get("feedback_index", "json")) || [];
      return jsonResponse({ feedback: Array.isArray(feedback) ? feedback : [] }, 200);
    }

    if (path === "/v1/admin/stats") {
      return handleAdminStats(request, env);
    }

    if (path === "/v1/ping") {
      return handlePing(request, env);
    }

    if (path === "/v1/feedback") {
      return handleFeedback(request, env);
    }

    if (path !== "/v1/crash") {
      return jsonResponse({ error: "not found" }, 404);
    }
    if (method !== "POST") {
      return jsonResponse({ error: "method not allowed" }, 405);
    }

    if ((request.headers.get("X-TarnDSP-Client") || "") !== EXPECTED_CLIENT) {
      return jsonResponse({ error: "unauthorized client" }, 403);
    }

    const ctype = (request.headers.get("Content-Type") || "").split(";")[0].trim().toLowerCase();
    if (ctype !== "application/json") {
      return jsonResponse({ error: "json required" }, 415);
    }

    const clHeader = request.headers.get("Content-Length");
    if (clHeader !== null) {
      const cl = Number.parseInt(clHeader, 10);
      if (!Number.isFinite(cl) || cl <= 0 || cl > MAX_BODY_BYTES) {
        return jsonResponse({ error: "payload too large" }, 413);
      }
    }

    const rawBytes = await readBodyBounded(request, MAX_BODY_BYTES);
    if (rawBytes === null || rawBytes.length === 0 || rawBytes.length > MAX_BODY_BYTES) {
      return jsonResponse({ error: "payload too large" }, 413);
    }

    const bodyShaHex = toHex(await sha256Bytes(rawBytes));
    const tsStr = (request.headers.get("X-TarnDSP-Timestamp") || request.headers.get("X-TarnDSP-Ts") || "").trim();
    const nonce = (request.headers.get("X-TarnDSP-Nonce") || "").trim();
    const powBits = resolvePowBits(env);
    const [powOk, powReason, canonicalTs] = await verifyPow(tsStr, nonce, bodyShaHex, powBits);
    if (!powOk) {
      return jsonResponse({ error: powReason }, 403);
    }

    // Replay protection (30-min TTL per PoW nonce+hash)
    const replayKey = `replay:${canonicalTs}:${nonce}:${bodyShaHex.slice(0, 16)}`;
    if (await env.CRASH_KV.get(replayKey)) {
      return jsonResponse({ error: "duplicate replay" }, 409);
    }

    // Global daily ingestion cap
    const dayKey = `daily:${new Date().toISOString().slice(0, 10)}`;
    const dailyCount = Number.parseInt((await env.CRASH_KV.get(dayKey)) || "0", 10);
    if (dailyCount >= GLOBAL_DAILY_CAP) {
      return jsonResponse({ error: "global daily limit reached" }, 429);
    }

    // Per-IP hourly rate limit (hashed IP — raw IP is never stored)
    const clientIp = request.headers.get("CF-Connecting-IP") || "unknown";
    const ipHash = toHex(await sha256Bytes(`ip:${clientIp}:${dayKey}`)).slice(0, 16);
    const hourSlot = Math.floor(Date.now() / 3600000);
    const ipKey = `rl:${ipHash}:${hourSlot}`;
    const ipCount = Number.parseInt((await env.CRASH_KV.get(ipKey)) || "0", 10);
    if (ipCount >= IP_LIMIT_PER_HOUR) {
      return jsonResponse({ error: "rate limit exceeded" }, 429);
    }

    let payload;
    try {
      payload = JSON.parse(new TextDecoder().decode(rawBytes));
    } catch {
      return jsonResponse({ error: "malformed json" }, 400);
    }

    const err = validatePayload(payload);
    if (err) {
      return jsonResponse({ error: err }, 400);
    }

    const nowIso = new Date().toISOString().replace(/\.\d{3}Z$/, "Z");
    const crashType = payload.crashType;
    const exc = scrubText(payload.exception, 120);
    const trace = scrubText(payload.stackTrace, 12000);
    const appVer = scrubText(payload.appVersion, 24);
    const verCode = payload.versionCode;

    let devClean = null;
    if (payload.deviceInfo && typeof payload.deviceInfo === "object") {
      devClean = {};
      for (const [k, v] of Object.entries(payload.deviceInfo)) {
        if (!ALLOWED_DEVICE_KEYS.has(k)) continue;
        if (k === "androidSdk" && Number.isInteger(v) && v >= 21 && v <= 60) {
          devClean[k] = v;
        } else if (k === "activeModules" && Array.isArray(v)) {
          devClean[k] = v.slice(0, 20).map((x) => scrubText(x, 32));
        } else if (typeof v === "string") {
          devClean[k] = scrubText(v, 48);
        }
      }
    }

    const { groupId, title } = await normalizeSignature(crashType, exc, trace);

    // Record rate-limit & replay markers
    await Promise.all([
      env.CRASH_KV.put(replayKey, "1", { expirationTtl: TIMESTAMP_SKEW_SECS * 2 }),
      env.CRASH_KV.put(ipKey, String(ipCount + 1), { expirationTtl: 3600 }),
      env.CRASH_KV.put(dayKey, String(dailyCount + 1), { expirationTtl: 90000 }),
    ]);

    const groups = (await env.CRASH_KV.get("groups:v1", "json")) || {};
    let grp = groups[groupId];
    if (!grp) {
      const keys = Object.keys(groups);
      if (keys.length >= MAX_GROUPS) {
        let oldestKey = keys[0];
        for (const k of keys) {
          if ((groups[k].lastSeen || "") < (groups[oldestKey].lastSeen || "")) {
            oldestKey = k;
          }
        }
        delete groups[oldestKey];
      }
      grp = {
        groupId,
        crashType,
        title,
        count: 0,
        firstSeen: nowIso,
        lastSeen: nowIso,
        affectedVersions: [],
        deviceSummary: {},
        samples: [],
      };
      groups[groupId] = grp;
    }

    grp.count += 1;
    grp.lastSeen = nowIso;
    const verTag = `${appVer} (${verCode})`;
    if (!grp.affectedVersions.includes(verTag)) {
      grp.affectedVersions = [...grp.affectedVersions, verTag].slice(-15);
    }

    if (devClean) {
      const summary = grp.deviceSummary || (grp.deviceSummary = {});
      if (devClean.androidRelease) {
        const ar = summary.android || (summary.android = {});
        incrementSummaryKey(ar, `Android ${devClean.androidRelease}`);
      }
      if (devClean.model) {
        const md = summary.models || (summary.models = {});
        incrementSummaryKey(md, devClean.model);
      }
      if (devClean.captureMode) {
        const cm = summary.captureModes || (summary.captureModes = {});
        incrementSummaryKey(cm, devClean.captureMode);
      }
    }

    const sample = {
      receivedAt: nowIso,
      appVersion: verTag,
      exception: exc,
      stackTrace: trace,
    };
    if (devClean) sample.deviceInfo = devClean;
    grp.samples = [sample, ...(grp.samples || [])].slice(0, MAX_SAMPLES_PER_GROUP);

    await env.CRASH_KV.put("groups:v1", JSON.stringify(groups));
    return jsonResponse({ accepted: true, groupId, groupCount: grp.count }, 202);
  },
};
