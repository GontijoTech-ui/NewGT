// GtStore API Worker (Cloudflare Workers) — PS4 PKG (Licença Vitalícia + Teste 5x) + Android ECDSA + Admin
// Variáveis / Secrets no Cloudflare:
// - FIREBASE_URL          (ex: https://gtstore-ps4-default-rtdb.firebaseio.com)
// - FIREBASE_CLIENT_EMAIL
// - FIREBASE_PRIVATE_KEY
// - PS4_CLIENT_KEY        (chave fixa do PKG PS4 enviada em X-GtStore-Key)
// - HMAC_SECRET           (segredo HMAC-SHA256 das sessões PS4 e tokens Android)
// - ADMIN_KEY             (chave administrativa X-Admin-Key)
// - ADMIN_2FA             (opcional: segredo adicional X-Admin-2FA quando configurado)
// - ANDROID_APK_SHA256    (opcional: SHA-256 esperado do APK Android)
// - STRIP_CATALOG_URLS    (opcional: "false" para legado; padrão "true" remove URLs de /catalog)

const CATALOG_CACHE_TTL_SEC = 300;        // 5 minutos de cache na Edge
const LICENSE_CACHE_TTL_SEC = 120;        // 2 minutos para propagar revogações
const TOKEN_TTL_SEC = 60 * 60 * 24 * 7;   // 7 dias por sessão Android
const PS4_SESSION_TTL_SEC = 60 * 60 * 24 * 365; // 1 ano por sessão PS4 vinculada ao console
const PS4_TRIAL_MAX = 5;                  // Máximo de 5 downloads no Modo Teste PS4
const PS4_TRIAL_MAX_BYTES = 6 * 1024 * 1024 * 1024; // 6 GiB para destaque do catálogo de teste
const CACHE_ORIGIN = "https://api.gontijotech.com.br";

const ALLOWED_HOSTER_PATTERNS = [
  "filekeeper", "fkcdn", "fetchio", "dlproxy",
  "vikingfile", "vik1ng", "omni",
  "akira", "akirabox",
  "mocha", "matchaup", "zeppla",
  "gontijotech.com.br",
  "r2.dev"
];

let cachedGoogleToken = { token: "", exp: 0 };

function json(data, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      ...extraHeaders
    }
  });
}

function safeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string") return false;
  const enc = new TextEncoder();
  const ba = enc.encode(a);
  const bb = enc.encode(b);
  if (ba.length !== bb.length || ba.length === 0) return false;
  let diff = 0;
  for (let i = 0; i < ba.length; i++) diff |= ba[i] ^ bb[i];
  return diff === 0;
}

function b64urlEncode(bytes) {
  let bin = "";
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function b64urlDecode(str) {
  const pad = str.length % 4 === 0 ? "" : "=".repeat(4 - (str.length % 4));
  const bin = atob(str.replace(/-/g, "+").replace(/_/g, "/") + pad);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

async function sha256Etag(text) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  const bytes = new Uint8Array(digest);
  let hex = "";
  for (let i = 0; i < 12; i++) hex += bytes[i].toString(16).padStart(2, "0");
  return `"gt-${hex}"`;
}

function matchesIfNoneMatch(request, etag) {
  const inm = (request.headers.get("If-None-Match") || "").trim();
  if (!inm || !etag) return false;
  if (inm === "*") return true;
  const target = etag.replace(/^W\//, "");
  return inm.split(",").some((part) => part.trim().replace(/^W\//, "") === target);
}

function stripPkgSecrets(item) {
  if (!item || typeof item !== "object") return item;
  const clean = { ...item };
  delete clean.url;
  delete clean.directUrl;
  delete clean.packageUrl;
  delete clean.sourceUrl;
  return clean;
}

function sanitizeCatalogJson(rawText) {
  const parsed = JSON.parse(rawText);
  if (Array.isArray(parsed)) {
    return JSON.stringify(parsed.map((it) => (it ? stripPkgSecrets(it) : null)));
  }
  if (parsed && typeof parsed === "object") {
    const out = {};
    for (const [k, v] of Object.entries(parsed)) {
      out[k] = v ? stripPkgSecrets(v) : null;
    }
    return JSON.stringify(out);
  }
  return rawText;
}

function parsePkgSizeBytes(item) {
  if (!item || typeof item !== "object") return 0;
  const numericFields = ["sizeBytes", "size_bytes", "bytes", "fileSize"];
  for (const f of numericFields) {
    const n = Number(item[f]);
    if (Number.isFinite(n) && n > 0) return n;
  }
  const raw = String(item.size || item.tamanho || "").trim().toUpperCase();
  if (!raw) return 0;
  const m = raw.match(/([0-9]+(?:[.,][0-9]+)?)\s*(TB|GB|GIB|MB|MIB|KB|KIB|B)?/);
  if (!m) return 0;
  const val = parseFloat(m[1].replace(",", "."));
  if (!Number.isFinite(val) || val <= 0) return 0;
  const unit = m[2] || "B";
  if (unit === "TB") return Math.round(val * 1024 * 1024 * 1024 * 1024);
  if (unit === "GB" || unit === "GIB") return Math.round(val * 1024 * 1024 * 1024);
  if (unit === "MB" || unit === "MIB") return Math.round(val * 1024 * 1024);
  if (unit === "KB" || unit === "KIB") return Math.round(val * 1024);
  return Math.round(val);
}

function filterTrialCatalogJson(rawText, stripUrls) {
  const parsed = JSON.parse(rawText);
  const entries = [];
  if (Array.isArray(parsed)) {
    parsed.forEach((it, i) => {
      if (it && typeof it === "object") entries.push([String(i), it]);
    });
  } else if (parsed && typeof parsed === "object") {
    for (const [k, v] of Object.entries(parsed)) {
      if (v && typeof v === "object") entries.push([k, v]);
    }
  }

  const baseGames = entries.filter(([, it]) => {
    const t = String(it.type || it.kind || "GAME").trim().toUpperCase();
    return !t || t === "GAME" || t === "BASE";
  });
  const pool = baseGames.length > 0 ? baseGames : entries;
  const withSizes = pool.map(([k, it]) => ({
    k,
    it: stripUrls ? stripPkgSecrets(it) : it,
    bytes: parsePkgSizeBytes(it)
  }));

  const light = withSizes.filter((x) => x.bytes > 0 && x.bytes <= PS4_TRIAL_MAX_BYTES);
  let selected;
  if (light.length >= 10) {
    selected = light;
  } else {
    withSizes.sort((a, b) => {
      const ba = a.bytes > 0 ? a.bytes : Number.MAX_SAFE_INTEGER;
      const bb = b.bytes > 0 ? b.bytes : Number.MAX_SAFE_INTEGER;
      return ba - bb;
    });
    selected = withSizes.slice(0, 24);
  }

  if (Array.isArray(parsed)) {
    return JSON.stringify(selected.map((x) => x.it));
  }
  const out = {};
  for (const x of selected) out[x.k] = x.it;
  return JSON.stringify(out);
}

async function importServicePrivateKey(pem) {
  const cleanB64 = String(pem || "")
    .replace(/\\n/g, "\n")
    .replace(/-----BEGIN PRIVATE KEY-----/g, "")
    .replace(/-----END PRIVATE KEY-----/g, "")
    .replace(/\s+/g, "");
  const bin = atob(cleanB64);
  const der = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) der[i] = bin.charCodeAt(i);
  return crypto.subtle.importKey(
    "pkcs8",
    der.buffer,
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"]
  );
}

async function getFirebaseAccessToken(env) {
  const now = Math.floor(Date.now() / 1000);
  if (cachedGoogleToken.token && cachedGoogleToken.exp - 300 > now) {
    return cachedGoogleToken.token;
  }

  const enc = new TextEncoder();
  const headerB64 = b64urlEncode(enc.encode(JSON.stringify({ alg: "RS256", typ: "JWT" })));
  const claimB64 = b64urlEncode(
    enc.encode(
      JSON.stringify({
        iss: env.FIREBASE_CLIENT_EMAIL,
        scope: "https://www.googleapis.com/auth/firebase.database https://www.googleapis.com/auth/userinfo.email",
        aud: "https://oauth2.googleapis.com/token",
        iat: now,
        exp: now + 3600
      })
    )
  );
  const signingInput = `${headerB64}.${claimB64}`;
  const key = await importServicePrivateKey(env.FIREBASE_PRIVATE_KEY);
  const sig = new Uint8Array(
    await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, enc.encode(signingInput))
  );
  const jwt = `${signingInput}.${b64urlEncode(sig)}`;

  const res = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: `grant_type=urn%3Aietf%3Aparams%3Aoauth%3Agrant-type%3Ajwt-bearer&assertion=${encodeURIComponent(jwt)}`
  });
  if (!res.ok) {
    const errText = await res.text();
    throw new Error(`google_oauth_${res.status}: ${errText}`);
  }
  const data = await res.json();
  cachedGoogleToken = {
    token: data.access_token,
    exp: now + (Number(data.expires_in) || 3600)
  };
  return cachedGoogleToken.token;
}

async function fbFetch(env, path, init = {}) {
  const token = await getFirebaseAccessToken(env);
  const base = String(env.FIREBASE_URL || "").replace(/\/+$/, "");
  const headers = new Headers(init.headers || {});
  headers.set("Authorization", `Bearer ${token}`);
  return fetch(`${base}${path}`, { ...init, headers });
}

function getSigningSecret(env) {
  return String(env.HMAC_SECRET || env.PS4_CLIENT_KEY || "").trim();
}

async function signHmac(payloadObj, secret) {
  const enc = new TextEncoder();
  const payloadB64 = b64urlEncode(enc.encode(JSON.stringify(payloadObj)));
  const key = await crypto.subtle.importKey(
    "raw",
    enc.encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sig = new Uint8Array(await crypto.subtle.sign("HMAC", key, enc.encode(payloadB64)));
  return `${payloadB64}.${b64urlEncode(sig)}`;
}

async function verifyHmac(token, secret) {
  if (!secret) return null;
  const parts = String(token || "").split(".");
  if (parts.length !== 2) return null;
  const [payloadB64, sigB64] = parts;
  try {
    const enc = new TextEncoder();
    const key = await crypto.subtle.importKey(
      "raw",
      enc.encode(secret),
      { name: "HMAC", hash: "SHA-256" },
      false,
      ["verify"]
    );
    const ok = await crypto.subtle.verify("HMAC", key, b64urlDecode(sigB64), enc.encode(payloadB64));
    if (!ok) return null;
    const payload = JSON.parse(new TextDecoder().decode(b64urlDecode(payloadB64)));
    if (!payload || typeof payload.exp !== "number" || Date.now() / 1000 > payload.exp) {
      return null;
    }
    return payload;
  } catch {
    return null;
  }
}

function derToP1363(sigBytes) {
  if (!(sigBytes instanceof Uint8Array)) return null;
  if (sigBytes.length === 64) return sigBytes;
  if (sigBytes.length < 8 || sigBytes[0] !== 0x30) return null;
  let offset = 2;
  if (sigBytes[1] & 0x80) {
    const lenBytes = sigBytes[1] & 0x7f;
    if (lenBytes < 1 || lenBytes > 2 || offset + lenBytes > sigBytes.length) return null;
    offset += lenBytes;
  }
  if (sigBytes[offset] !== 0x02) return null;
  const rLen = sigBytes[offset + 1];
  const rStart = offset + 2;
  const rEnd = rStart + rLen;
  if (rEnd + 2 > sigBytes.length || sigBytes[rEnd] !== 0x02) return null;
  const sLen = sigBytes[rEnd + 1];
  const sStart = rEnd + 2;
  const sEnd = sStart + sLen;
  if (sEnd > sigBytes.length) return null;

  let r = sigBytes.slice(rStart, rEnd);
  let s = sigBytes.slice(sStart, sEnd);
  while (r.length > 0 && r[0] === 0x00) r = r.slice(1);
  while (s.length > 0 && s[0] === 0x00) s = s.slice(1);
  if (r.length > 32 || s.length > 32) return null;

  const out = new Uint8Array(64);
  out.set(r, 32 - r.length);
  out.set(s, 64 - s.length);
  return out;
}

function normalizeExpiryMs(raw) {
  const n = Number(raw || 0);
  if (!Number.isFinite(n) || n <= 0) return 0;
  return n < 1e12 ? n * 1000 : n;
}

function isLicenseExpired(lic) {
  const expMs = normalizeExpiryMs(lic && lic.expiresAt);
  return expMs > 0 && Date.now() > expMs;
}

function detectLicenseProduct(lic, licenseKey) {
  const explicit = String((lic && lic.product) || "").trim().toLowerCase();
  if (explicit === "ps4" || explicit === "android") return explicit;
  const itemId = String((lic && lic.itemId) || "").trim().toLowerCase();
  if (itemId.includes("ps4")) return "ps4";
  if (itemId.includes("apk") || itemId.includes("android") || itemId.includes("cliente")) return "android";
  const upperKey = String(licenseKey || "").trim().toUpperCase();
  if (upperKey.startsWith("PS4-")) return "ps4";
  if (upperKey.startsWith("GT-")) return "android";
  return "android";
}

function sanitizeFirebaseKey(raw) {
  return String(raw || "").trim().replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 128);
}

async function fetchLicenseRecord(env, rawKey, withEtag = false) {
  const candidates = [rawKey];
  const upper = rawKey.toUpperCase();
  if (upper !== rawKey) candidates.push(upper);

  for (const key of candidates) {
    const res = await fbFetch(env, `/licenses/${encodeURIComponent(key)}.json`, {
      headers: withEtag ? { "X-Firebase-ETag": "true" } : {}
    });
    if (!res.ok) return { ok: false, key, etag: "", lic: null };
    const etag = res.headers.get("ETag") || "";
    const lic = await res.json();
    if (lic && typeof lic === "object") {
      return { ok: true, key, etag, lic };
    }
  }
  return { ok: true, key: rawKey, etag: "", lic: null };
}

async function importEcPublicKey(publicKeyB64) {
  const spki = b64urlDecode(publicKeyB64);
  return crypto.subtle.importKey(
    "spki",
    spki,
    { name: "ECDSA", namedCurve: "P-256" },
    false,
    ["verify"]
  );
}

async function verifyAndroidKeystoreSig(publicKeyB64, method, path, tsStr, subjectId, sigB64) {
  if (!publicKeyB64 || !tsStr || !sigB64 || !subjectId) return false;
  const ts = Number(tsStr);
  const now = Math.floor(Date.now() / 1000);
  if (!Number.isFinite(ts) || Math.abs(now - ts) > 180) return false;
  try {
    const key = await importEcPublicKey(publicKeyB64);
    const rawSig = derToP1363(b64urlDecode(sigB64));
    if (!rawSig) return false;
    const msg = new TextEncoder().encode(`${method.toUpperCase()}:${path}:${tsStr}:${subjectId}`);
    return await crypto.subtle.verify({ name: "ECDSA", hash: "SHA-256" }, key, rawSig, msg);
  } catch {
    return false;
  }
}

async function isAndroidLicenseStillActive(env, ctx, licenseKey, deviceId, bypassCache = false) {
  const cache = caches.default;
  const cacheKey = new Request(`${CACHE_ORIGIN}/__cache/lic_${encodeURIComponent(licenseKey)}.json`);
  let lic = null;
  if (!bypassCache) {
    const cached = await cache.match(cacheKey);
    if (cached) {
      lic = await cached.json();
    }
  }
  if (!lic) {
    const fetched = await fetchLicenseRecord(env, licenseKey, false);
    if (!fetched.ok) return null;
    lic = fetched.lic;
    if (lic) {
      const cacheResp = new Response(
        JSON.stringify({
          active: lic.active === true,
          deviceId: lic.deviceId || "",
          publicKey: lic.publicKey || "",
          expiresAt: lic.expiresAt || 0,
          product: detectLicenseProduct(lic, licenseKey)
        }),
        { headers: { "Content-Type": "application/json", "Cache-Control": `public, max-age=${LICENSE_CACHE_TTL_SEC}` } }
      );
      ctx.waitUntil(cache.put(cacheKey, cacheResp));
    }
  }
  if (!lic || lic.active !== true || isLicenseExpired(lic)) return null;
  if (detectLicenseProduct(lic, licenseKey) !== "android") return null;
  if (!lic.publicKey) return null;
  if (!lic.deviceId || !deviceId || !safeEqual(lic.deviceId, deviceId)) return null;
  return {
    active: true,
    deviceId: lic.deviceId,
    publicKey: lic.publicKey,
    expiresAt: normalizeExpiryMs(lic.expiresAt)
  };
}

async function checkPs4SessionStatus(env, ctx, token, deviceId, bypassCache = false) {
  if (!token || !deviceId) return { licensed: false, revoked: false, wrongProduct: false, licenseKey: "" };
  const payload = await verifyHmac(token, getSigningSecret(env));
  if (!payload || payload.kind !== "ps4" || !payload.sub || !payload.deviceId) {
    return { licensed: false, revoked: true, wrongProduct: false, licenseKey: "" };
  }
  if (!safeEqual(payload.deviceId, deviceId)) {
    return { licensed: false, revoked: true, wrongProduct: false, licenseKey: payload.sub };
  }

  const cache = caches.default;
  const cacheKey = new Request(`${CACHE_ORIGIN}/__cache/lic_${encodeURIComponent(payload.sub)}.json`);
  let lic = null;
  if (!bypassCache) {
    const cached = await cache.match(cacheKey);
    if (cached) lic = await cached.json();
  }
  if (!lic) {
    const fetched = await fetchLicenseRecord(env, payload.sub, false);
    if (!fetched.ok) {
      return { licensed: true, revoked: false, wrongProduct: false, licenseKey: payload.sub };
    }
    lic = fetched.lic;
    if (lic) {
      const cacheResp = new Response(
        JSON.stringify({
          active: lic.active === true,
          deviceId: lic.deviceId || "",
          expiresAt: lic.expiresAt || 0,
          product: detectLicenseProduct(lic, payload.sub)
        }),
        { headers: { "Content-Type": "application/json", "Cache-Control": `public, max-age=${LICENSE_CACHE_TTL_SEC}` } }
      );
      ctx.waitUntil(cache.put(cacheKey, cacheResp));
    }
  }

  if (!lic || lic.active !== true || isLicenseExpired(lic)) {
    return { licensed: false, revoked: true, wrongProduct: false, licenseKey: payload.sub };
  }
  if (detectLicenseProduct(lic, payload.sub) !== "ps4") {
    return { licensed: false, revoked: false, wrongProduct: true, licenseKey: payload.sub };
  }
  if (!lic.deviceId || !safeEqual(lic.deviceId, deviceId)) {
    return { licensed: false, revoked: true, wrongProduct: false, licenseKey: payload.sub };
  }
  return { licensed: true, revoked: false, wrongProduct: false, licenseKey: payload.sub };
}

async function getPs4TrialRecord(env, deviceId, withEtag = false) {
  const safeDev = sanitizeFirebaseKey(deviceId);
  if (!safeDev) return { ok: false, safeDev: "", etag: "", downloadsUsed: 0, record: null };
  const res = await fbFetch(env, `/ps4_trials/${safeDev}.json`, {
    headers: withEtag ? { "X-Firebase-ETag": "true" } : {}
  });
  if (!res.ok) return { ok: false, safeDev, etag: "", downloadsUsed: 0, record: null };
  const etag = res.headers.get("ETag") || "";
  const rec = (await res.json()) || {};
  const downloadsUsed = Math.max(0, Number(rec.downloadsUsed || 0) || 0);
  return { ok: true, safeDev, etag, downloadsUsed, record: rec };
}

async function purgeCatalogEdgeCaches() {
  await Promise.all([
    caches.default.delete(new Request(`${CACHE_ORIGIN}/__cache/catalog_public_all.json`)),
    caches.default.delete(new Request(`${CACHE_ORIGIN}/__cache/catalog_public_trial.json`)),
    caches.default.delete(new Request(`${CACHE_ORIGIN}/__cache/catalog_full_all.json`)),
    caches.default.delete(new Request(`${CACHE_ORIGIN}/__cache/catalog_full_trial.json`))
  ]);
}

async function authorizeClient(request, env, ctx, path) {
  // Trilha PS4 PKG: licença física embutida no PKG (X-GtStore-Key) + sessão Bearer PS4 opcional (Trial vs Vitalícia)
  const ps4Key = request.headers.get("X-GtStore-Key") || "";
  if (env.PS4_CLIENT_KEY && safeEqual(ps4Key, env.PS4_CLIENT_KEY)) {
    const devId = (request.headers.get("X-Device-Id") || "").trim();
    const auth = request.headers.get("Authorization") || "";
    const bearer = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
    let licensed = false;
    let licenseKey = "";
    if (bearer && devId) {
      const st = await checkPs4SessionStatus(env, ctx, bearer, devId, path === "/ps4/status");
      licensed = st.licensed;
      licenseKey = st.licenseKey;
    }
    return { kind: "ps4", deviceId: devId, licensed, licenseKey };
  }

  // Trilha Android GtStoreClient: Bearer HMAC + Device Binding + ECDSA P-256 Proof-of-Possession
  const auth = request.headers.get("Authorization") || "";
  if (auth.startsWith("Bearer ") && env.HMAC_SECRET) {
    const token = auth.slice(7).trim();
    const payload = await verifyHmac(token, env.HMAC_SECRET);
    if (!payload || !payload.deviceId || !payload.sub) return null;
    if (payload.kind === "ps4") return null;
    const reqDev = request.headers.get("X-Device-Id") || "";
    if (!reqDev || !safeEqual(payload.deviceId, reqDev)) {
      return null;
    }
    const bypassCache = path === "/android/refresh";
    const licInfo = await isAndroidLicenseStillActive(env, ctx, payload.sub, payload.deviceId, bypassCache);
    if (!licInfo || !licInfo.publicKey) return null;

    const tsStr = request.headers.get("X-Device-Ts") || "";
    const sigB64 = request.headers.get("X-Device-Sig") || "";
    const validSig = await verifyAndroidKeystoreSig(
      licInfo.publicKey,
      request.method,
      path,
      tsStr,
      payload.deviceId,
      sigB64
    );
    if (!validSig) return null;

    return {
      kind: "android",
      licensed: true,
      payload,
      hardwareBound: true,
      licenseExpiresAt: licInfo.expiresAt || 0
    };
  }
  return null;
}

function isAllowedPkgUrl(rawUrl) {
  try {
    const u = new URL(rawUrl);
    if (u.protocol !== "https:" && u.protocol !== "http:") return false;
    const host = u.hostname.toLowerCase();
    return ALLOWED_HOSTER_PATTERNS.some((p) => host.includes(p));
  } catch {
    return false;
  }
}

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    const path = url.pathname;
    const stripUrls = String(env.STRIP_CATALOG_URLS || "true").toLowerCase() !== "false";
    const isTrialReq =
      url.searchParams.get("mode") === "trial" ||
      (request.headers.get("X-GtStore-Mode") || "").trim().toLowerCase() === "trial";
    const catalogCacheKey = new Request(
      `${CACHE_ORIGIN}/__cache/catalog_${stripUrls ? "public" : "full"}_${isTrialReq ? "trial" : "all"}.json`
    );

    if (request.method === "GET" && path === "/health") {
      return json({ ok: true, service: "gtstore-api" });
    }

    // ---- ADMIN ROUTES ------------------------------------------------------------------------
    if (path.startsWith("/admin/")) {
      const adminKey = request.headers.get("X-Admin-Key") || "";
      if (!env.ADMIN_KEY || !safeEqual(adminKey, env.ADMIN_KEY)) {
        return json({ error: "unauthorized" }, 401);
      }
      if (env.ADMIN_2FA) {
        const twoFa = request.headers.get("X-Admin-2FA") || "";
        if (!safeEqual(twoFa, env.ADMIN_2FA)) {
          return json({ error: "unauthorized_2fa" }, 401);
        }
      }

      if (request.method === "POST" && path === "/admin/purge-catalog") {
        await purgeCatalogEdgeCaches();
        return json({ ok: true, purged: true });
      }

      if (request.method === "PUT" && path === "/admin/catalog") {
        let body;
        try {
          body = await request.json();
        } catch {
          return json({ error: "invalid_json" }, 400);
        }
        const incomingPackages = body && typeof body === "object" && body.packages !== undefined
          ? body.packages
          : body;
        if (!incomingPackages || typeof incomingPackages !== "object") {
          return json({ error: "invalid_catalog" }, 400);
        }

        const preserveRenewals = body.preserveClientRenewals !== false && body.mergeMode !== "replace";
        let finalPackages = incomingPackages;

        if (preserveRenewals && !Array.isArray(incomingPackages)) {
          const existingRes = await fbFetch(env, "/packages.json");
          const existing = existingRes.ok ? await existingRes.json().catch(() => null) : null;
          if (existing && typeof existing === "object" && !Array.isArray(existing)) {
            const merged = {};
            for (const [k, item] of Object.entries(incomingPackages)) {
              if (!item || typeof item !== "object") continue;
              const prev = existing[k];
              if (prev && typeof prev === "object" && prev.url) {
                const prevUpdated = Number(prev.urlUpdatedAt || 0);
                const nextUpdated = Number(item.urlUpdatedAt || 0);
                if (!item.url || prevUpdated > nextUpdated) {
                  merged[k] = {
                    ...item,
                    url: prev.url,
                    urlUpdatedAt: prevUpdated || nextUpdated
                  };
                  continue;
                }
              }
              merged[k] = item;
            }
            finalPackages = merged;
          }
        }

        const writeRes = await fbFetch(env, "/packages.json", {
          method: "PUT",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(finalPackages)
        });
        if (!writeRes.ok) return json({ error: "db_write_failed" }, 502);
        await purgeCatalogEdgeCaches();
        return json({
          ok: true,
          count: Array.isArray(finalPackages) ? finalPackages.length : Object.keys(finalPackages).length
        });
      }

      if (request.method === "GET" && path === "/admin/licenses") {
        const res = await fbFetch(env, "/licenses.json");
        if (!res.ok) return json({ error: "db_error" }, 502);
        const list = (await res.json()) || {};
        return json({ ok: true, licenses: list });
      }

      if (request.method === "POST" && path === "/admin/ps4-trial/reset") {
        let body;
        try {
          body = await request.json();
        } catch {
          return json({ error: "invalid_json" }, 400);
        }
        const safeDev = sanitizeFirebaseKey(body.deviceId || "");
        if (!safeDev) return json({ error: "invalid_device_id" }, 400);
        const res = await fbFetch(env, `/ps4_trials/${safeDev}.json`, {
          method: "PUT",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ deviceId: String(body.deviceId), downloadsUsed: 0, resetAt: Date.now() })
        });
        if (!res.ok) return json({ error: "db_write_failed" }, 502);
        return json({ ok: true, deviceId: body.deviceId, downloadsUsed: 0 });
      }

      const generateReadableKey = (product) => {
        const prefix = product === "ps4" ? "PS4" : "GT";
        const alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        const randBlock = (len) => {
          const arr = new Uint8Array(len);
          crypto.getRandomValues(arr);
          return Array.from(arr, (b) => alphabet[b % alphabet.length]).join("");
        };
        return `${prefix}-${randBlock(4)}-${randBlock(4)}-${randBlock(4)}`;
      };

      const legacyKeyActionMatch = path.match(/^\/admin\/licenses\/([^/]+)\/(revoke|reactivate|reset-device)$/);
      if (
        (request.method === "POST" || request.method === "PATCH") &&
        (path === "/admin/licenses" ||
          path === "/admin/license/revoke" ||
          path === "/admin/license/reset-device" ||
          path === "/admin/license/upsert" ||
          legacyKeyActionMatch ||
          (request.method === "PATCH" && /^\/admin\/licenses\/[^/]+$/.test(path)))
      ) {
        let body = {};
        try {
          body = await request.json();
        } catch {
          if (!legacyKeyActionMatch) {
            return json({ error: "invalid_json" }, 400);
          }
        }
        const pathKey = legacyKeyActionMatch
          ? decodeURIComponent(legacyKeyActionMatch[1])
          : (request.method === "PATCH" && path.startsWith("/admin/licenses/"))
            ? decodeURIComponent(path.slice("/admin/licenses/".length))
            : "";
        let licenseKey = String(body.licenseKey || body.key || pathKey || "").trim();
        if (!licenseKey && path === "/admin/licenses") {
          const reqProd = String(body.product || "").trim().toLowerCase() === "ps4" ? "ps4" : "android";
          licenseKey = generateReadableKey(reqProd);
        }
        if (!/^[a-zA-Z0-9_-]{6,64}$/.test(licenseKey)) {
          return json({ error: "invalid_license_key" }, 400);
        }
        const existingRes = await fbFetch(env, `/licenses/${encodeURIComponent(licenseKey)}.json`);
        if (!existingRes.ok) return json({ error: "db_error" }, 502);
        const existing = (await existingRes.json()) || {};

        const legacyAction = legacyKeyActionMatch ? legacyKeyActionMatch[2] : "";
        let nextRecord;
        if (path === "/admin/license/revoke" || legacyAction === "revoke") {
          nextRecord = { ...existing, active: false, revokedAt: Date.now() };
        } else if (path === "/admin/license/reset-device" || legacyAction === "reset-device" || body.resetDevice === true) {
          nextRecord = {
            ...existing,
            active: body.active !== undefined ? body.active !== false : existing.active !== false,
            deviceId: "",
            publicKey: "",
            sfoSha256: "",
            resetAt: Date.now()
          };
        } else {
          const expMs = normalizeExpiryMs(body.expiresAt);
          const inferredProduct = body.product
            ? String(body.product).trim().toLowerCase()
            : detectLicenseProduct(existing, licenseKey);
          nextRecord = {
            ...existing,
            product: inferredProduct === "ps4" ? "ps4" : "android",
            itemId: body.itemId || existing.itemId || (inferredProduct === "ps4" ? "gtstore_ps4_pkg" : "gtstore_cliente_apk"),
            active: legacyAction === "reactivate" ? true : body.active !== false,
            ...(body.customerName ? { customerName: String(body.customerName).trim() } : {}),
            ...(body.customerEmail ? { customerEmail: String(body.customerEmail).trim() } : {}),
            ...(body.whatsapp ? { whatsapp: String(body.whatsapp).trim() } : {}),
            ...(body.orderId ? { orderId: String(body.orderId).trim() } : {}),
            ...(body.note ? { note: String(body.note).trim() } : {}),
            ...(expMs > 0 ? { expiresAt: expMs } : {}),
            createdAt: existing.createdAt || Date.now(),
            updatedAt: Date.now()
          };
        }

        const writeRes = await fbFetch(env, `/licenses/${encodeURIComponent(licenseKey)}.json`, {
          method: "PUT",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(nextRecord)
        });
        if (!writeRes.ok) return json({ error: "db_write_failed" }, 502);
        await caches.default.delete(new Request(`${CACHE_ORIGIN}/__cache/lic_${encodeURIComponent(licenseKey)}.json`));
        return json({
          ok: true,
          licenseKey,
          product: nextRecord.product || detectLicenseProduct(nextRecord, licenseKey),
          active: nextRecord.active === true
        });
      }

      return json({ error: "not_found" }, 404);
    }

    // ---- PS4 LICENSE ACTIVATION (PER CONSOLE) -------------------------------------------------
    if (request.method === "POST" && path === "/ps4/activate") {
      const ps4Key = request.headers.get("X-GtStore-Key") || "";
      if (env.PS4_CLIENT_KEY && !safeEqual(ps4Key, env.PS4_CLIENT_KEY)) {
        return json({ error: "unauthorized" }, 401);
      }

      let body;
      try {
        body = await request.json();
      } catch {
        return json({ error: "invalid_json" }, 400);
      }

      const rawKey = String(body.key || body.licenseKey || "").trim();
      const deviceId = String(body.deviceId || request.headers.get("X-Device-Id") || "").trim();
      const sfoSha256 = String(body.sfoSha256 || request.headers.get("X-Sfo-Sha256") || "").trim().toLowerCase();

      if (!/^[a-zA-Z0-9_-]{6,64}$/.test(rawKey) || !/^[a-zA-Z0-9._:-]{6,128}$/.test(deviceId)) {
        return json({ error: "invalid_params", message: "Chave ou identificador do console inválido." }, 400);
      }

      if (rawKey.toUpperCase().startsWith("GT-")) {
        return json({
          error: "wrong_product_license",
          message: "Chave incompatível com este PS4. Adquira uma licença PKG PS4 em loja.gontijotech.com.br."
        }, 403);
      }

      const fetched = await fetchLicenseRecord(env, rawKey, true);
      if (!fetched.ok) return json({ error: "db_error" }, 502);
      const { key: actualKey, etag, lic } = fetched;

      if (!lic) {
        return json({ error: "license_not_found", message: "Licença não encontrada." }, 403);
      }
      if (lic.active !== true) {
        return json({ error: "revoked", message: "Licença desativada ou revogada." }, 403);
      }
      if (isLicenseExpired(lic)) {
        return json({ error: "license_expired", message: "Licença expirada." }, 403);
      }
      if (detectLicenseProduct(lic, actualKey) !== "ps4") {
        return json({
          error: "wrong_product_license",
          message: "Chave incompatível com este PS4. Adquira uma licença PKG PS4 em loja.gontijotech.com.br."
        }, 403);
      }
      if (lic.deviceId && !safeEqual(lic.deviceId, deviceId)) {
        return json({
          error: "already_bound",
          message: "Esta licença já está vinculada a outro console PS4."
        }, 403);
      }

      if (!lic.deviceId) {
        const nextRecord = {
          ...lic,
          product: "ps4",
          deviceId,
          activatedAt: lic.activatedAt || Date.now(),
          ...(sfoSha256 ? { sfoSha256 } : {}),
          updatedAt: Date.now()
        };
        const putHeaders = { "Content-Type": "application/json" };
        if (etag) putHeaders["If-Match"] = etag;
        const bindRes = await fbFetch(env, `/licenses/${encodeURIComponent(actualKey)}.json`, {
          method: "PUT",
          headers: putHeaders,
          body: JSON.stringify(nextRecord)
        });
        if (bindRes.status === 412) {
          return json({
            error: "already_bound",
            message: "Esta licença acabou de ser vinculada a outro console PS4."
          }, 409);
        }
        if (!bindRes.ok) {
          return json({ error: "db_bind_failed" }, 502);
        }
        ctx.waitUntil(
          caches.default.delete(new Request(`${CACHE_ORIGIN}/__cache/lic_${encodeURIComponent(actualKey)}.json`))
        );
      }

      const now = Math.floor(Date.now() / 1000);
      const secret = getSigningSecret(env);
      const sessionToken = await signHmac(
        { kind: "ps4", sub: actualKey, deviceId, iat: now, exp: now + PS4_SESSION_TTL_SEC },
        secret
      );
      return json({
        ok: true,
        product: "ps4",
        deviceId,
        licenseKey: actualKey,
        sessionToken,
        message: "Licença vitalícia ativada neste console!"
      });
    }

    // ---- ANDROID LICENSE ACTIVATION (HARDWARE KEYSTORE ECDSA) --------------------------------
    if (request.method === "POST" && path === "/android/activate") {
      let body;
      try {
        body = await request.json();
      } catch {
        return json({ error: "invalid_json" }, 400);
      }
      const rawKey = String(body.licenseKey || "").trim();
      const deviceId = String(body.deviceId || "").trim();
      const publicKey = String(body.publicKey || "").trim();
      const tsStr = String(body.ts || "").trim();
      const sigB64 = String(body.sig || "").trim();
      const apkSha256 = String(body.apkSha256 || "").trim().toLowerCase();

      if (!/^[a-zA-Z0-9_-]{6,64}$/.test(rawKey) || !/^[a-zA-Z0-9._:-]{6,128}$/.test(deviceId)) {
        return json({ error: "invalid_params" }, 400);
      }
      if (rawKey.toUpperCase().startsWith("PS4-")) {
        return json({ error: "wrong_product_license", message: "Esta chave é exclusiva para o PKG do PS4." }, 403);
      }
      if (!publicKey || publicKey.length > 512) {
        return json({ error: "invalid_public_key" }, 400);
      }
      const proofValid = await verifyAndroidKeystoreSig(
        publicKey,
        "POST",
        "/android/activate",
        tsStr,
        `${rawKey}:${deviceId}`,
        sigB64
      );
      if (!proofValid) {
        return json({ error: "invalid_signature" }, 403);
      }

      const fetched = await fetchLicenseRecord(env, rawKey, true);
      if (!fetched.ok) return json({ error: "db_error" }, 502);
      const { key: licenseKey, etag, lic } = fetched;
      if (!lic || lic.active !== true) {
        return json({ error: "license_inactive" }, 403);
      }
      if (isLicenseExpired(lic)) {
        return json({ error: "license_expired" }, 403);
      }
      if (detectLicenseProduct(lic, licenseKey) !== "android") {
        return json({ error: "wrong_product_license", message: "Esta chave é exclusiva para o PKG do PS4." }, 403);
      }
      if (env.ANDROID_APK_SHA256 && (!apkSha256 || !safeEqual(apkSha256, String(env.ANDROID_APK_SHA256).trim().toLowerCase()))) {
        return json({ error: "apk_tampered" }, 403);
      }
      if (lic.deviceId && !safeEqual(lic.deviceId, deviceId)) {
        return json({ error: "device_mismatch" }, 403);
      }
      if (lic.deviceId && lic.publicKey && !safeEqual(lic.publicKey, publicKey)) {
        return json({ error: "key_mismatch" }, 403);
      }
      if (!lic.deviceId || !lic.publicKey) {
        const nextRecord = {
          ...lic,
          product: "android",
          deviceId,
          publicKey,
          activatedAt: lic.activatedAt || Date.now(),
          ...(apkSha256 ? { lastApkSha256: apkSha256 } : {})
        };
        const putHeaders = { "Content-Type": "application/json" };
        if (etag) putHeaders["If-Match"] = etag;
        const bindRes = await fbFetch(env, `/licenses/${encodeURIComponent(licenseKey)}.json`, {
          method: "PUT",
          headers: putHeaders,
          body: JSON.stringify(nextRecord)
        });
        if (bindRes.status === 412) {
          return json({ error: "already_activated" }, 409);
        }
        if (!bindRes.ok) {
          return json({ error: "db_bind_failed" }, 502);
        }
        ctx.waitUntil(
          caches.default.delete(new Request(`${CACHE_ORIGIN}/__cache/lic_${encodeURIComponent(licenseKey)}.json`))
        );
      }

      const now = Math.floor(Date.now() / 1000);
      const token = await signHmac(
        { kind: "android", sub: licenseKey, deviceId, iat: now, exp: now + TOKEN_TTL_SEC },
        env.HMAC_SECRET
      );
      return json({
        ok: true,
        token,
        expiresIn: TOKEN_TTL_SEC,
        expiresAt: now + TOKEN_TTL_SEC,
        licenseExpiresAt: normalizeExpiryMs(lic.expiresAt),
        hardwareBound: true
      });
    }

    // ---- AUTHENTICATED CLIENT ROUTES ---------------------------------------------------------
    const client = await authorizeClient(request, env, ctx, path);
    if (!client) {
      return json({ error: "unauthorized" }, 401);
    }

    if (request.method === "GET" && path === "/ps4/status") {
      if (client.kind !== "ps4") {
        return json({ error: "forbidden" }, 403);
      }
      const devId = client.deviceId || (request.headers.get("X-Device-Id") || "").trim();
      const auth = request.headers.get("Authorization") || "";
      const bearer = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";

      const [sess, trial] = await Promise.all([
        bearer && devId
          ? checkPs4SessionStatus(env, ctx, bearer, devId, true)
          : Promise.resolve({ licensed: false, revoked: false, wrongProduct: false, licenseKey: "" }),
        devId
          ? getPs4TrialRecord(env, devId, false)
          : Promise.resolve({ ok: true, downloadsUsed: 0 })
      ]);

      return json({
        ok: true,
        licensed: sess.licensed,
        revoked: sess.revoked,
        wrongProduct: sess.wrongProduct,
        trialUsed: Math.min(PS4_TRIAL_MAX, trial.downloadsUsed || 0),
        trialMax: PS4_TRIAL_MAX,
        quotaUsed: trial.downloadsUsed || 0,
        licenseKey: sess.licensed ? sess.licenseKey : null,
        error: sess.revoked ? "revoked" : (sess.wrongProduct ? "wrong_product_license" : "")
      });
    }

    if (request.method === "POST" && path === "/ps4/trial-consume") {
      if (client.kind !== "ps4") {
        return json({ error: "forbidden" }, 403);
      }
      let body = {};
      try {
        body = await request.json();
      } catch {
        body = {};
      }
      const devId = String(body.deviceId || client.deviceId || "").trim();
      const catalogIndex = String(body.catalogIndex || "").trim();
      const cusa = String(body.cusa || "").trim();

      const trial = await getPs4TrialRecord(env, devId, true);
      if (!trial.ok) return json({ error: "db_error" }, 502);
      if (trial.downloadsUsed >= PS4_TRIAL_MAX) {
        return json({
          error: "trial_quota_reached",
          trialUsed: trial.downloadsUsed,
          trialMax: PS4_TRIAL_MAX
        }, 403);
      }

      const nextUsed = Math.min(PS4_TRIAL_MAX, trial.downloadsUsed + 1);
      const history = Array.isArray(trial.record && trial.record.history)
        ? trial.record.history.slice(-15)
        : [];
      history.push({ index: catalogIndex, cusa, at: Date.now() });

      const putHeaders = { "Content-Type": "application/json" };
      if (trial.etag) putHeaders["If-Match"] = trial.etag;
      const writeRes = await fbFetch(env, `/ps4_trials/${trial.safeDev}.json`, {
        method: "PUT",
        headers: putHeaders,
        body: JSON.stringify({
          deviceId: devId,
          downloadsUsed: nextUsed,
          lastIndex: catalogIndex,
          lastCusa: cusa,
          history,
          updatedAt: Date.now()
        })
      });
      if (!writeRes.ok && writeRes.status !== 412) {
        return json({ error: "db_write_failed" }, 502);
      }
      return json({
        ok: true,
        trialUsed: nextUsed,
        quotaUsed: nextUsed,
        trialMax: PS4_TRIAL_MAX
      });
    }

    if (request.method === "GET" && path === "/android/session") {
      return json({
        ok: true,
        kind: client.kind,
        licenseKey: client.payload ? client.payload.sub : null,
        expiresAt: client.payload ? client.payload.exp : null,
        licenseExpiresAt: client.licenseExpiresAt || 0,
        hardwareBound: Boolean(client.hardwareBound)
      });
    }

    if (request.method === "POST" && path === "/android/refresh") {
      if (client.kind !== "android" || !client.payload) {
        return json({ error: "forbidden" }, 403);
      }
      const now = Math.floor(Date.now() / 1000);
      const token = await signHmac(
        { kind: "android", sub: client.payload.sub, deviceId: client.payload.deviceId, iat: now, exp: now + TOKEN_TTL_SEC },
        env.HMAC_SECRET
      );
      return json({
        ok: true,
        token,
        expiresIn: TOKEN_TTL_SEC,
        expiresAt: now + TOKEN_TTL_SEC,
        licenseExpiresAt: client.licenseExpiresAt || 0,
        hardwareBound: Boolean(client.hardwareBound)
      });
    }

    if (request.method === "GET" && (path === "/catalog" || path === "/packages.json")) {
      const cache = caches.default;
      const cached = await cache.match(catalogCacheKey);
      if (cached) {
        const cachedEtag = cached.headers.get("ETag") || "";
        if (matchesIfNoneMatch(request, cachedEtag)) {
          return new Response(null, {
            status: 304,
            headers: {
              "ETag": cachedEtag,
              "Cache-Control": `public, max-age=${CATALOG_CACHE_TTL_SEC}`,
              "X-Cache": "HIT-304"
            }
          });
        }
        const hit = new Response(cached.body, cached);
        hit.headers.set("X-Cache", "HIT");
        return hit;
      }

      const upstream = await fbFetch(env, "/packages.json");
      if (!upstream.ok) return json({ error: "upstream_error" }, 502);
      const rawText = await upstream.text();
      const bodyText = isTrialReq
        ? filterTrialCatalogJson(rawText, stripUrls)
        : (stripUrls ? sanitizeCatalogJson(rawText) : rawText);
      const etag = await sha256Etag(bodyText);

      const resp = new Response(bodyText, {
        status: 200,
        headers: {
          "Content-Type": "application/json; charset=utf-8",
          "Cache-Control": `public, max-age=${CATALOG_CACHE_TTL_SEC}`,
          "ETag": etag,
          "X-Cache": "MISS"
        }
      });
      ctx.waitUntil(cache.put(catalogCacheKey, resp.clone()));

      if (matchesIfNoneMatch(request, etag)) {
        return new Response(null, {
          status: 304,
          headers: {
            "ETag": etag,
            "Cache-Control": `public, max-age=${CATALOG_CACHE_TTL_SEC}`,
            "X-Cache": "MISS-304"
          }
        });
      }
      return resp;
    }

    const pkgMatch = path.match(/^\/(?:pkg|packages)\/([a-zA-Z0-9_-]{1,32})(?:\.json)?$/);
    if (request.method === "GET" && pkgMatch) {
      if (client.kind === "ps4" && (!client.licensed || isTrialReq)) {
        const trial = await getPs4TrialRecord(env, client.deviceId, false);
        if (trial.ok && trial.downloadsUsed >= PS4_TRIAL_MAX) {
          return json({
            error: "trial_quota_reached",
            quotaReached: true,
            trialUsed: trial.downloadsUsed,
            trialMax: PS4_TRIAL_MAX,
            message: "Limite de 5 downloads do modo teste atingido. Adquira sua licença vitalícia em loja.gontijotech.com.br."
          }, 403);
        }
      }

      const idx = pkgMatch[1];
      const upstream = await fbFetch(env, `/packages/${idx}.json`);
      if (!upstream.ok) return json({ error: "upstream_error" }, 502);
      const text = await upstream.text();
      if (!text || text.trim() === "null") {
        return json({ error: "not_found" }, 404);
      }
      return new Response(text, {
        status: 200,
        headers: { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store" }
      });
    }

    const renewMatch = path.match(/^\/renew\/([a-zA-Z0-9_-]{1,32})$/) ||
                       (request.method === "PATCH" ? path.match(/^\/packages\/([a-zA-Z0-9_-]{1,32})\.json$/) : null);
    if ((request.method === "POST" || request.method === "PATCH") && renewMatch) {
      const idx = renewMatch[1];
      let body;
      try {
        body = await request.json();
      } catch {
        return json({ error: "invalid_json" }, 400);
      }
      const nextUrl = String(body.url || "").trim();
      if (!isAllowedPkgUrl(nextUrl)) {
        return json({ error: "disallowed_url" }, 400);
      }

      const existingRes = await fbFetch(env, `/packages/${idx}.json`);
      if (!existingRes.ok) return json({ error: "upstream_error" }, 502);
      const existing = await existingRes.json();
      if (!existing || typeof existing !== "object") {
        return json({ error: "pkg_not_found" }, 404);
      }
      if (body.cusa && existing.cusa && String(body.cusa).toUpperCase() !== String(existing.cusa).toUpperCase()) {
        return json({ error: "cusa_mismatch" }, 409);
      }
      if (body.fileName && existing.fileName && String(body.fileName).trim() !== String(existing.fileName).trim()) {
        return json({ error: "filename_mismatch" }, 409);
      }

      const patchRes = await fbFetch(env, `/packages/${idx}.json`, {
        method: "PATCH",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ url: nextUrl })
      });
      if (!patchRes.ok) return json({ error: "patch_failed" }, 502);
      if (!stripUrls) {
        ctx.waitUntil(purgeCatalogEdgeCaches());
      }
      return json({ ok: true, idx });
    }

    return json({ error: "not_found" }, 404);
  }
};
