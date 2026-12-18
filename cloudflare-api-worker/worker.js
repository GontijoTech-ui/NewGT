// GtStore API Worker (Cloudflare Workers) — Worker Único (api.gontijotech.com.br)
// - Trilha Legada (X-GtStore-Key sem licença): estritamente Modo Teste (catálogo <= 6 GiB, máx. 5 downloads, fail-closed)
// - Trilha PS4 Vitalícia (/ps4/activate, /ps4/status, /ps4/refresh): chaves PS4-* vinculadas ao console + Bearer HMAC
// - Trilha Android Vitalícia (/android/activate, /android/session, /android/refresh): chaves GT-* + ECDSA P-256 Keystore
// - Trilha Admin (/admin/*): X-Admin-Key + opcional X-Admin-2FA (TOTP RFC 6238 ou estático)
//
// Variáveis / Secrets no Cloudflare:
// - FIREBASE_URL          (ex: https://gtstore-ps4-default-rtdb.firebaseio.com)
// - FIREBASE_CLIENT_EMAIL
// - FIREBASE_PRIVATE_KEY
// - PS4_CLIENT_KEY        (chave fixa do PKG PS4 enviada em X-GtStore-Key)
// - HMAC_SECRET           (segredo HMAC-SHA256 das sessões PS4 e tokens Android)
// - ADMIN_KEY             (chave administrativa X-Admin-Key)
// - ADMIN_TOTP_SECRET     (opcional: segredo Base32 RFC 6238 TOTP para X-Admin-2FA)
// - ADMIN_2FA             (opcional: segredo estático X-Admin-2FA quando configurado)
// - ANDROID_APK_SHA256    (opcional: SHA-256 esperado do APK Android)
// - STRIP_CATALOG_URLS    (opcional: "false" para legado; padrão "true" remove URLs de /catalog)

const WORKER_VERSION = "ps4-license-v5";
const CATALOG_CACHE_TTL_SEC = 300;        // 5 minutos de cache na Edge
const LICENSE_CACHE_TTL_SEC = 120;        // 2 minutos para propagar revogações
const TOKEN_TTL_SEC = 60 * 60 * 24 * 7;   // 7 dias por sessão Android
const PS4_SESSION_TTL_SEC = 60 * 60 * 24 * 365; // 1 ano por sessão PS4 vinculada ao console
const PS4_TRIAL_MAX = 5;                  // Máximo de 5 downloads no Modo Teste PS4
const PS4_TRIAL_MAX_BYTES = 6 * 1024 * 1024 * 1024; // 6 GiB para catálogo do Modo Teste
const CACHE_ORIGIN = "https://api.gontijotech.com.br";
const DEVICE_ID_REGEX = /^[a-zA-Z0-9._:-]{4,128}$/;

const ALLOWED_HOSTER_PATTERNS = [
  "filekeeper", "fkcdn", "fetchio", "dlproxy",
  "vikingfile", "vik1ng", "omni",
  "akira", "akirabox",
  "mocha", "matchaup", "zeppla",
  "gontijotech.com.br",
  "r2.dev"
];

let cachedGoogleToken = { token: "", exp: 0 };

function envTrim(env, key) {
  return String((env && env[key]) || "").trim();
}

function json(data, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "X-Content-Type-Options": "nosniff",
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

function normalizeRequestPath(pathname) {
  const cleaned = String(pathname || "/").replace(/\/+$/, "") || "/";
  if (cleaned.startsWith("/api/")) {
    const stripped = cleaned.slice(4);
    if (
      stripped === "/health" ||
      stripped.startsWith("/ps4/") ||
      stripped.startsWith("/android/") ||
      stripped.startsWith("/admin/") ||
      stripped === "/catalog" ||
      stripped === "/packages.json" ||
      stripped.startsWith("/pkg/") ||
      stripped.startsWith("/packages/") ||
      stripped.startsWith("/renew/")
    ) {
      return stripped;
    }
  }
  return cleaned;
}

function b64urlEncode(bytes) {
  let bin = "";
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function b64urlDecode(str) {
  const clean = String(str || "").trim().replace(/\s+/g, "").replace(/-/g, "+").replace(/_/g, "/");
  const pad = clean.length % 4 === 0 ? "" : "=".repeat(4 - (clean.length % 4));
  const bin = atob(clean + pad);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

async function generateTotpCodeForStep(base32Secret, stepCounter) {
  const clean = String(base32Secret || "").trim().replace(/[\s=]/g, "").toUpperCase();
  if (!clean) return null;

  const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
  let buffer = 0;
  let bitsLeft = 0;
  const bytes = [];

  for (const ch of clean) {
    const idx = alphabet.indexOf(ch);
    if (idx < 0) return null;
    buffer = (buffer << 5) | idx;
    bitsLeft += 5;
    if (bitsLeft >= 8) {
      bitsLeft -= 8;
      bytes.push((buffer >>> bitsLeft) & 0xff);
    }
  }
  if (!bytes.length) return null;

  const counterBytes = new Uint8Array(8);
  const view = new DataView(counterBytes.buffer);
  view.setUint32(0, Math.floor(stepCounter / 0x100000000), false);
  view.setUint32(4, stepCounter >>> 0, false);

  const key = await crypto.subtle.importKey(
    "raw",
    new Uint8Array(bytes),
    { name: "HMAC", hash: "SHA-1" },
    false,
    ["sign"]
  );
  const sig = new Uint8Array(await crypto.subtle.sign("HMAC", key, counterBytes));
  const offset = sig[sig.length - 1] & 0x0f;
  const binary =
    ((sig[offset] & 0x7f) << 24) |
    ((sig[offset + 1] & 0xff) << 16) |
    ((sig[offset + 2] & 0xff) << 8) |
    (sig[offset + 3] & 0xff);
  return String(binary % 1_000_000).padStart(6, "0");
}

async function verifyTotpCode(base32Secret, candidateCode) {
  const code = String(candidateCode || "").trim();
  if (!/^\d{6}$/.test(code)) return false;
  const nowStep = Math.floor(Date.now() / 1000 / 30);
  for (const delta of [-1, 0, 1]) {
    const expected = await generateTotpCodeForStep(base32Secret, nowStep + delta);
    if (expected && safeEqual(code, expected)) return true;
  }
  return false;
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
  const { optimized } = optimizeCatalogIcons(parsed);
  if (Array.isArray(optimized)) {
    return JSON.stringify(optimized.map((it) => (it ? stripPkgSecrets(it) : null)));
  }
  if (optimized && typeof optimized === "object") {
    const out = {};
    for (const [k, v] of Object.entries(optimized)) {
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

function selectTrialCatalogEntries(parsed) {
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
    it,
    bytes: parsePkgSizeBytes(it)
  }));

  const light = withSizes.filter((x) => x.bytes > 0 && x.bytes <= PS4_TRIAL_MAX_BYTES);
  if (light.length >= 10) {
    return light;
  }
  withSizes.sort((a, b) => {
    const ba = a.bytes > 0 ? a.bytes : Number.MAX_SAFE_INTEGER;
    const bb = b.bytes > 0 ? b.bytes : Number.MAX_SAFE_INTEGER;
    return ba - bb;
  });
  return withSizes.slice(0, 24);
}

function isBaseGameCatalogItem(item) {
  if (!item || typeof item !== "object") return false;
  const rawType = String(item.type || item.kind || "").trim().toUpperCase();
  const rawCategory = String(item.category || "").trim().toLowerCase();

  if (rawType === "GAME" || rawType === "BASE" || rawType === "BASE_GAME") {
    return true;
  }
  if (
    rawType === "UPDATE" ||
    rawType === "PATCH" ||
    rawType === "DLC" ||
    rawType === "ADDON" ||
    rawType === "AC" ||
    rawType === "GP"
  ) {
    return false;
  }
  if (rawCategory) {
    if (
      rawCategory === "gp" ||
      rawCategory === "ac" ||
      rawCategory.startsWith("gp") ||
      rawCategory.startsWith("ac")
    ) {
      return false;
    }
    if (rawCategory === "gd" || rawCategory.startsWith("gd")) {
      return true;
    }
  }
  return !rawType;
}

function extractCleanBaseGameName(item) {
  const raw = String(item?.gameName || item?.title || item?.name || "").trim();
  if (!raw) return "";
  let cleaned = raw
    .replace(/[\u0000-\u001F\u007F]/g, " ")
    .replace(/\.pkg$/i, "")
    .replace(/[\[(]\s*CUSA\d{5}[^\])]*[\])]/gi, " ")
    .replace(/\bCUSA\d{5}\b/gi, " ")
    .replace(/\s+/g, " ")
    .replace(/^[\s\-–—:|]+|[\s\-–—:|]+$/g, "")
    .trim();
  if (!cleaned) return "";
  return cleaned.slice(0, 140);
}

function normalizeGameSortKey(name) {
  return String(name || "")
    .normalize("NFD")
    .replace(/[\u0300-\u036f]/g, "")
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, " ")
    .trim();
}

function buildCatalogSummary(parsed) {
  const entries = [];
  if (Array.isArray(parsed)) {
    for (const it of parsed) {
      if (it && typeof it === "object") entries.push(it);
    }
  } else if (parsed && typeof parsed === "object") {
    for (const v of Object.values(parsed)) {
      if (v && typeof v === "object") entries.push(v);
    }
  }

  const uniqueGames = new Map();
  for (const item of entries) {
    if (!isBaseGameCatalogItem(item)) continue;
    const cleanName = extractCleanBaseGameName(item);
    if (!cleanName) continue;
    const key = normalizeGameSortKey(cleanName);
    if (!key) continue;
    const prev = uniqueGames.get(key);
    if (!prev || cleanName.length < prev.length) {
      uniqueGames.set(key, cleanName);
    }
  }

  const games = Array.from(uniqueGames.values()).sort((a, b) =>
    a.localeCompare(b, "pt-BR", { sensitivity: "base" })
  );

  return {
    totalItems: entries.length,
    totalGames: games.length,
    games,
    updatedAt: Date.now()
  };
}

function optimizeCatalogIcons(parsed) {
  if (!parsed || typeof parsed !== "object") {
    return { optimized: parsed, iconsKept: 0, iconsStripped: 0 };
  }

  const isArr = Array.isArray(parsed);
  const entries = isArr
    ? parsed.map((it, idx) => [idx, it])
    : Object.entries(parsed);

  // Escolhe 1 única versão Game Base vencedora por jogo para manter a capa (preferindo versão elegível ao Modo Teste se houver)
  const winnerByGameKey = new Map();
  for (const [entryKey, item] of entries) {
    if (!item || typeof item !== "object") continue;
    if (!isBaseGameCatalogItem(item)) continue;
    const icon = typeof item.iconUrl === "string" ? item.iconUrl.trim() : "";
    if (!icon) continue;

    const gameKey = normalizeGameSortKey(extractCleanBaseGameName(item));
    if (!gameKey) continue;

    const bytes = parsePkgSizeBytes(item);
    const trialEligible = bytes > 0 && bytes <= PS4_TRIAL_MAX_BYTES;
    const prev = winnerByGameKey.get(gameKey);
    if (!prev || (!prev.trialEligible && trialEligible)) {
      winnerByGameKey.set(gameKey, { entryKey, trialEligible });
    }
  }

  let iconsKept = 0;
  let iconsStripped = 0;

  const processItem = (entryKey, item) => {
    if (!item || typeof item !== "object") return item;
    const hasIcon = typeof item.iconUrl === "string" && item.iconUrl.trim().length > 0;

    if (!isBaseGameCatalogItem(item)) {
      if (hasIcon) iconsStripped++;
      return hasIcon ? { ...item, iconUrl: "" } : item;
    }

    if (!hasIcon) return item;

    const gameKey = normalizeGameSortKey(extractCleanBaseGameName(item));
    if (!gameKey) {
      iconsKept++;
      return item;
    }

    const winner = winnerByGameKey.get(gameKey);
    if (winner && winner.entryKey === entryKey) {
      iconsKept++;
      return item;
    }

    iconsStripped++;
    return { ...item, iconUrl: "" };
  };

  if (isArr) {
    const optimized = parsed.map((it, idx) => processItem(idx, it));
    return { optimized, iconsKept, iconsStripped };
  }

  const optimized = {};
  for (const [k, v] of entries) {
    optimized[k] = processItem(k, v);
  }
  return { optimized, iconsKept, iconsStripped };
}

function filterTrialCatalogJson(rawText, stripUrls) {
  const parsed = JSON.parse(rawText);
  const selected = selectTrialCatalogEntries(parsed);
  if (Array.isArray(parsed)) {
    const { optimized } = optimizeCatalogIcons(selected.map((x) => x.it));
    return JSON.stringify(optimized.map((it) => (stripUrls ? stripPkgSecrets(it) : it)));
  }
  const rawOut = {};
  for (const x of selected) {
    rawOut[x.k] = x.it;
  }
  const { optimized } = optimizeCatalogIcons(rawOut);
  const out = {};
  for (const [k, it] of Object.entries(optimized)) {
    out[k] = stripUrls ? stripPkgSecrets(it) : it;
  }
  return JSON.stringify(out);
}

function collectTrialKeyTokens(entries) {
  const keys = new Set();
  for (const { k, it } of entries) {
    if (k) keys.add(String(k));
    const safeK = sanitizeFirebaseKey(k);
    if (safeK) keys.add(safeK);
    if (it && typeof it === "object") {
      if (it.id !== undefined && it.id !== null && String(it.id).trim() !== "") {
        keys.add(String(it.id).trim());
      }
      if (it.catalogIndex !== undefined && it.catalogIndex !== null && String(it.catalogIndex).trim() !== "") {
        keys.add(String(it.catalogIndex).trim());
      }
      if (it.packageKey) {
        keys.add(String(it.packageKey).trim());
        keys.add(sanitizeFirebaseKey(it.packageKey));
      }
      if (it.stableId) {
        keys.add(String(it.stableId).trim());
        keys.add(sanitizeFirebaseKey(it.stableId));
      }
    }
  }
  return keys;
}

async function getTrialEligibleKeySet(env, ctx) {
  const cache = caches.default;
  const cacheKey = new Request(`${CACHE_ORIGIN}/__cache/trial_eligible_keys.json`);
  const cached = await cache.match(cacheKey);
  if (cached) {
    try {
      const list = await cached.json();
      if (Array.isArray(list)) {
        return { ok: true, keys: new Set(list) };
      }
    } catch {
      // ignora cache corrompido
    }
  }

  const upstream = await fbFetch(env, "/packages.json");
  if (!upstream.ok) return { ok: false, keys: new Set() };
  const rawText = await upstream.text();
  let parsed;
  try {
    parsed = JSON.parse(rawText);
  } catch {
    return { ok: false, keys: new Set() };
  }
  const selected = selectTrialCatalogEntries(parsed);
  const keySet = collectTrialKeyTokens(selected);
  const cacheResp = new Response(JSON.stringify(Array.from(keySet)), {
    headers: {
      "Content-Type": "application/json",
      "Cache-Control": `public, max-age=${CATALOG_CACHE_TTL_SEC}`
    }
  });
  ctx.waitUntil(cache.put(cacheKey, cacheResp));
  return { ok: true, keys: keySet };
}

function isResolvedPackageInTrialSet(trialKeys, requestedIdx, resolvedKey, item) {
  const candidates = [
    String(requestedIdx || "").trim(),
    sanitizeFirebaseKey(requestedIdx || ""),
    String(resolvedKey || "").trim(),
    sanitizeFirebaseKey(resolvedKey || "")
  ];
  if (item && typeof item === "object") {
    if (item.id !== undefined && item.id !== null) candidates.push(String(item.id).trim());
    if (item.catalogIndex !== undefined && item.catalogIndex !== null) candidates.push(String(item.catalogIndex).trim());
    if (item.packageKey) {
      candidates.push(String(item.packageKey).trim());
      candidates.push(sanitizeFirebaseKey(item.packageKey));
    }
    if (item.stableId) {
      candidates.push(String(item.stableId).trim());
      candidates.push(sanitizeFirebaseKey(item.stableId));
    }
  }
  return candidates.some((c) => c && trialKeys.has(c));
}

class WorkerConfigError extends Error {
  constructor(code, publicMessage, status = 500) {
    super(code);
    this.name = "WorkerConfigError";
    this.code = code;
    this.publicMessage = publicMessage;
    this.status = status;
  }
}

function resolveFirebaseConfig(env) {
  let rawUrl =
    envTrim(env, "FIREBASE_URL") ||
    envTrim(env, "FIREBASE_DATABASE_URL") ||
    envTrim(env, "FIREBASE_DB_URL") ||
    envTrim(env, "RTDB_URL");

  let clientEmail =
    envTrim(env, "FIREBASE_CLIENT_EMAIL") ||
    envTrim(env, "GOOGLE_CLIENT_EMAIL") ||
    envTrim(env, "FIREBASE_SA_EMAIL");

  let privateKey =
    envTrim(env, "FIREBASE_PRIVATE_KEY") ||
    envTrim(env, "GOOGLE_PRIVATE_KEY") ||
    envTrim(env, "FIREBASE_SA_KEY");

  const saJsonRaw =
    envTrim(env, "FIREBASE_SERVICE_ACCOUNT") ||
    envTrim(env, "FIREBASE_SERVICE_ACCOUNT_JSON") ||
    envTrim(env, "GOOGLE_SERVICE_ACCOUNT") ||
    (privateKey.startsWith("{") ? privateKey : "");

  if (saJsonRaw && saJsonRaw.startsWith("{")) {
    try {
      const sa = JSON.parse(saJsonRaw);
      if (sa && typeof sa === "object") {
        if (!clientEmail && sa.client_email) clientEmail = String(sa.client_email).trim();
        if (sa.private_key) privateKey = String(sa.private_key).trim();
        if (!rawUrl && sa.databaseURL) rawUrl = String(sa.databaseURL).trim();
      }
    } catch {
      // ignora JSON inválido e segue validação abaixo
    }
  }

  const legacySecret =
    envTrim(env, "FIREBASE_SECRET") ||
    envTrim(env, "FIREBASE_DATABASE_SECRET") ||
    envTrim(env, "FIREBASE_DB_SECRET") ||
    envTrim(env, "FIREBASE_AUTH");

  if (!rawUrl) {
    throw new WorkerConfigError(
      "firebase_missing_url",
      "Variável FIREBASE_URL não configurada no Cloudflare Worker.",
      500
    );
  }
  if (!/^https?:\/\//i.test(rawUrl)) {
    rawUrl = `https://${rawUrl}`;
  }
  let baseUrl;
  try {
    const parsedUrl = new URL(rawUrl);
    if (parsedUrl.protocol !== "https:" && parsedUrl.protocol !== "http:") {
      throw new Error("bad_protocol");
    }
    baseUrl = parsedUrl.toString().replace(/\/+$/, "");
  } catch {
    throw new WorkerConfigError(
      "firebase_invalid_url",
      "Variável FIREBASE_URL inválida no Cloudflare Worker.",
      500
    );
  }

  if (clientEmail && privateKey) {
    return { mode: "service_account", baseUrl, clientEmail, privateKey, legacySecret: "" };
  }
  if (legacySecret) {
    return { mode: "legacy_secret", baseUrl, clientEmail: "", privateKey: "", legacySecret };
  }

  const missing = [];
  if (!clientEmail) missing.push("FIREBASE_CLIENT_EMAIL");
  if (!privateKey) missing.push("FIREBASE_PRIVATE_KEY");
  throw new WorkerConfigError(
    `firebase_missing_${missing.join("_").toLowerCase()}`,
    `Credenciais do Firebase ausentes no Cloudflare Worker: ${missing.join(", ")}.`,
    500
  );
}

async function importServicePrivateKey(pem) {
  let raw = String(pem || "").trim();
  if (raw.endsWith(",")) {
    raw = raw.slice(0, -1).trim();
  }
  if ((raw.startsWith('"') && raw.endsWith('"')) || (raw.startsWith("'") && raw.endsWith("'"))) {
    raw = raw.slice(1, -1).trim();
  }
  if (!raw.includes("BEGIN") && /^[A-Za-z0-9+/=\s]+$/.test(raw)) {
    try {
      const maybeDecoded = atob(raw.replace(/\s+/g, ""));
      if (maybeDecoded.includes("BEGIN") && maybeDecoded.includes("PRIVATE KEY")) {
        raw = maybeDecoded;
      }
    } catch {
      // segue como base64 DER direto
    }
  }
  const cleanB64 = raw
    .replace(/\\r/g, "")
    .replace(/\\n/g, "\n")
    .replace(/-----BEGIN [A-Z ]*PRIVATE KEY-----/g, "")
    .replace(/-----END [A-Z ]*PRIVATE KEY-----/g, "")
    .replace(/\s+/g, "");

  if (!cleanB64 || !/^[A-Za-z0-9+/=]+$/.test(cleanB64)) {
    throw new WorkerConfigError(
      "firebase_invalid_private_key",
      "FIREBASE_PRIVATE_KEY inválida no Cloudflare Worker (verifique quebras de linha, aspas ou formato PEM PKCS#8).",
      500
    );
  }

  try {
    const bin = atob(cleanB64);
    const der = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) der[i] = bin.charCodeAt(i);
    return await crypto.subtle.importKey(
      "pkcs8",
      der.buffer,
      { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
      false,
      ["sign"]
    );
  } catch {
    throw new WorkerConfigError(
      "firebase_invalid_private_key",
      "FIREBASE_PRIVATE_KEY rejeitada ao importar chave PKCS#8 no Cloudflare Worker.",
      500
    );
  }
}

async function getFirebaseAccessToken(cfg) {
  const now = Math.floor(Date.now() / 1000);
  if (cachedGoogleToken.token && cachedGoogleToken.exp - 300 > now) {
    return cachedGoogleToken.token;
  }

  const enc = new TextEncoder();
  const headerB64 = b64urlEncode(enc.encode(JSON.stringify({ alg: "RS256", typ: "JWT" })));
  const claimB64 = b64urlEncode(
    enc.encode(
      JSON.stringify({
        iss: cfg.clientEmail,
        scope: "https://www.googleapis.com/auth/firebase.database https://www.googleapis.com/auth/userinfo.email",
        aud: "https://oauth2.googleapis.com/token",
        iat: now,
        exp: now + 3600
      })
    )
  );
  const signingInput = `${headerB64}.${claimB64}`;
  const key = await importServicePrivateKey(cfg.privateKey);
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
    throw new WorkerConfigError(
      `firebase_oauth_${res.status}`,
      `Falha ao autenticar Service Account no Google OAuth (HTTP ${res.status}). Confira FIREBASE_CLIENT_EMAIL e FIREBASE_PRIVATE_KEY.`,
      502
    );
  }
  const data = await res.json();
  if (!data || !data.access_token) {
    throw new WorkerConfigError(
      "firebase_oauth_no_token",
      "Google OAuth não retornou access_token para o Firebase.",
      502
    );
  }
  cachedGoogleToken = {
    token: data.access_token,
    exp: now + (Number(data.expires_in) || 3600)
  };
  return cachedGoogleToken.token;
}

async function fbFetch(env, path, init = {}) {
  const cfg = resolveFirebaseConfig(env);
  const headers = new Headers(init.headers || {});
  if (cfg.mode === "legacy_secret") {
    const sep = path.includes("?") ? "&" : "?";
    return fetch(`${cfg.baseUrl}${path}${sep}auth=${encodeURIComponent(cfg.legacySecret)}`, {
      ...init,
      headers
    });
  }
  const token = await getFirebaseAccessToken(cfg);
  headers.set("Authorization", `Bearer ${token}`);
  return fetch(`${cfg.baseUrl}${path}`, { ...init, headers });
}

function getSigningSecret(env) {
  return envTrim(env, "HMAC_SECRET") || envTrim(env, "PS4_CLIENT_KEY");
}

async function signHmac(payloadObj, secret) {
  if (!secret) throw new Error("missing_hmac_secret");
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

function sanitizeCatalogKeys(packagesObj) {
  if (!packagesObj || typeof packagesObj !== "object" || Array.isArray(packagesObj)) {
    return packagesObj;
  }
  const clean = {};
  for (const [k, v] of Object.entries(packagesObj)) {
    if (!v || typeof v !== "object") continue;
    const safeKey = sanitizeFirebaseKey(k);
    if (!safeKey) continue;
    clean[safeKey] = v;
  }
  return clean;
}

async function resolvePackageEntry(env, rawIdx) {
  const directCandidates = [];
  const trimmed = String(rawIdx || "").trim();
  if (trimmed) directCandidates.push(trimmed);
  const sanitized = sanitizeFirebaseKey(trimmed);
  if (sanitized && sanitized !== trimmed) directCandidates.push(sanitized);

  for (const key of directCandidates) {
    if (/[.#$\[\]\/]/.test(key)) continue;
    const res = await fbFetch(env, `/packages/${encodeURIComponent(key)}.json`);
    if (!res.ok) return { ok: false, key, item: null, rawText: "" };
    const text = await res.text();
    if (text && text.trim() !== "null") {
      try {
        const parsed = JSON.parse(text);
        if (parsed && typeof parsed === "object") {
          return { ok: true, key, item: parsed, rawText: text };
        }
      } catch {
        // segue para fallback
      }
    }
  }

  // Fallback: busca por id / catalogIndex / packageKey / stableId quando /packages usa chave estável
  const allRes = await fbFetch(env, "/packages.json");
  if (!allRes.ok) return { ok: false, key: sanitized || trimmed, item: null, rawText: "" };
  const all = await allRes.json().catch(() => null);
  if (Array.isArray(all)) {
    for (let i = 0; i < all.length; i++) {
      const it = all[i];
      if (!it || typeof it !== "object") continue;
      if (
        String(i) === trimmed ||
        String(it.id ?? "") === trimmed ||
        String(it.catalogIndex ?? "") === trimmed ||
        String(it.packageKey || "") === trimmed ||
        String(it.stableId || "") === trimmed
      ) {
        return { ok: true, key: String(i), item: it, rawText: JSON.stringify(it) };
      }
    }
  } else if (all && typeof all === "object") {
    for (const [k, it] of Object.entries(all)) {
      if (!it || typeof it !== "object") continue;
      if (
        k === trimmed ||
        k === sanitized ||
        String(it.id ?? "") === trimmed ||
        String(it.catalogIndex ?? "") === trimmed ||
        String(it.packageKey || "") === trimmed ||
        String(it.stableId || "") === trimmed ||
        sanitizeFirebaseKey(it.packageKey || "") === sanitized
      ) {
        return { ok: true, key: k, item: it, rawText: JSON.stringify(it) };
      }
    }
  }
  return { ok: true, key: sanitized || trimmed, item: null, rawText: "" };
}

async function fetchLicenseRecord(env, rawKey, withEtag = false) {
  const candidates = [];
  const trimmed = String(rawKey || "").trim();
  if (trimmed) candidates.push(trimmed);
  const upper = trimmed.toUpperCase();
  if (upper && !candidates.includes(upper)) candidates.push(upper);
  const lower = trimmed.toLowerCase();
  if (lower && !candidates.includes(lower)) candidates.push(lower);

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
  return { ok: true, key: upper || trimmed, etag: "", lic: null };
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

async function checkPs4SessionStatus(env, ctx, token, deviceId, bypassCache = false, failClosedOnDbError = false) {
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
      if (failClosedOnDbError) {
        return { licensed: false, revoked: false, wrongProduct: false, dbError: true, licenseKey: payload.sub };
      }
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
    caches.default.delete(new Request(`${CACHE_ORIGIN}/__cache/catalog_full_trial.json`)),
    caches.default.delete(new Request(`${CACHE_ORIGIN}/__cache/trial_eligible_keys.json`)),
    caches.default.delete(new Request(`${CACHE_ORIGIN}/__cache/catalog_summary.json`))
  ]);
}

function buildPs4RevokedResponse(client) {
  if (client.wrongProduct) {
    return json({
      error: "wrong_product_license",
      revoked: false,
      wrongProduct: true,
      message: "Chave incompatível com este PS4. Adquira uma licença PKG PS4 em loja.gontijotech.com.br."
    }, 403);
  }
  return json({
    error: "license_revoked",
    revoked: true,
    message: "Sua licença PS4 foi revogada, redefinida ou expirou. Reative ou use o Modo Teste."
  }, 401);
}

async function enforcePs4TrialQuota(env, client) {
  if (!DEVICE_ID_REGEX.test(client.deviceId || "")) {
    return json({
      error: "trial_device_required",
      message: "Identificador do console (X-Device-Id) obrigatório no Modo Teste."
    }, 403);
  }

  const trial = await getPs4TrialRecord(env, client.deviceId, false);
  if (!trial.ok) {
    return json({ error: "db_error", message: "Não foi possível validar a cota do Modo Teste." }, 502);
  }
  if (trial.downloadsUsed >= PS4_TRIAL_MAX) {
    return json({
      error: "trial_quota_reached",
      quotaReached: true,
      trialUsed: trial.downloadsUsed,
      trialMax: PS4_TRIAL_MAX,
      message: "Limite de 5 downloads do modo teste atingido. Adquira sua licença vitalícia em loja.gontijotech.com.br."
    }, 403);
  }
  return null;
}

async function enforcePs4TrialPackageEligibility(env, ctx, requestedIdx, resolvedEntry) {
  const eligible = await getTrialEligibleKeySet(env, ctx);
  if (!eligible.ok) {
    return json({ error: "upstream_error" }, 502);
  }
  if (!isResolvedPackageInTrialSet(eligible.keys, requestedIdx, resolvedEntry.key, resolvedEntry.item)) {
    return json({
      error: "trial_package_restricted",
      trialOnly: true,
      message: "Este título exige licença vitalícia PS4. Adquira em loja.gontijotech.com.br."
    }, 403);
  }
  return null;
}

async function authorizeClient(request, env, ctx, path) {
  // 1) Trilha PS4 PKG:
  //    - Somente X-GtStore-Key (sem Bearer válido) => Modo Teste (estritamente catálogo leve + 5 downloads)
  //    - X-GtStore-Key + Bearer PS4 válido => Licença Vitalícia PS4 (catálogo completo sem limite)
  const configuredPs4Key = envTrim(env, "PS4_CLIENT_KEY");
  const ps4Key = String(request.headers.get("X-GtStore-Key") || "").trim();
  if (configuredPs4Key && safeEqual(ps4Key, configuredPs4Key)) {
    const devId = (request.headers.get("X-Device-Id") || "").trim();
    const auth = request.headers.get("Authorization") || "";
    const bearer = auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
    const hadBearer = Boolean(bearer);
    let licensed = false;
    let licenseKey = "";
    let revoked = false;
    let wrongProduct = false;

    let dbError = false;

    if (bearer) {
      if (!devId) {
        revoked = true;
      } else {
        const bypassCache = path === "/ps4/status" || path === "/ps4/refresh";
        const failClosed = path === "/ps4/refresh";
        const st = await checkPs4SessionStatus(env, ctx, bearer, devId, bypassCache, failClosed);
        licensed = st.licensed;
        licenseKey = st.licenseKey;
        revoked = st.revoked;
        wrongProduct = st.wrongProduct;
        dbError = Boolean(st.dbError);
      }
    }

    return {
      kind: "ps4",
      mode: licensed ? "licensed" : "trial",
      deviceId: devId,
      licensed,
      licenseKey,
      revoked,
      wrongProduct,
      dbError,
      hadBearer
    };
  }

  // 2) Fallback PS4 quando PS4_CLIENT_KEY não foi configurada, exigindo Bearer PS4 válido + X-Device-Id
  const auth = request.headers.get("Authorization") || "";
  if (!configuredPs4Key && auth.startsWith("Bearer ")) {
    const devId = (request.headers.get("X-Device-Id") || "").trim();
    const bearer = auth.slice(7).trim();
    if (devId && bearer) {
      const bypassCache = path === "/ps4/status" || path === "/ps4/refresh";
      const failClosed = path === "/ps4/refresh";
      const st = await checkPs4SessionStatus(env, ctx, bearer, devId, bypassCache, failClosed);
      if (st.licensed) {
        return {
          kind: "ps4",
          mode: "licensed",
          deviceId: devId,
          licensed: true,
          licenseKey: st.licenseKey,
          revoked: false,
          wrongProduct: false,
          dbError: false,
          hadBearer: true
        };
      }
    }
  }

  // 3) Trilha Android GtStoreClient: Bearer HMAC + Device Binding + ECDSA P-256 Proof-of-Possession
  const hmacSecret = envTrim(env, "HMAC_SECRET");
  if (auth.startsWith("Bearer ") && hmacSecret) {
    const token = auth.slice(7).trim();
    const payload = await verifyHmac(token, hmacSecret);
    if (!payload || !payload.deviceId || !payload.sub) return null;
    if (payload.kind === "ps4") return null;
    const reqDev = (request.headers.get("X-Device-Id") || "").trim();
    if (!reqDev || !safeEqual(payload.deviceId, reqDev)) {
      return null;
    }
    const bypassCache = path === "/android/refresh";
    const licInfo = await isAndroidLicenseStillActive(env, ctx, payload.sub, payload.deviceId, bypassCache);
    if (!licInfo || !licInfo.publicKey) return null;

    const tsStr = (request.headers.get("X-Device-Ts") || "").trim();
    const sigB64 = (request.headers.get("X-Device-Sig") || "").trim();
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
      mode: "licensed",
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

async function handleRequest(request, env, ctx, reqState) {
    const url = new URL(request.url);
    const path = normalizeRequestPath(url.pathname);
    const stripUrls = String(env.STRIP_CATALOG_URLS || "true").toLowerCase() !== "false";
    const modeHeader = (request.headers.get("X-GtStore-Mode") || "").trim().toLowerCase();
    const isTrialReq = url.searchParams.get("mode") === "trial" || modeHeader === "trial";

    if (request.method === "GET" && path === "/health") {
      return json({
        ok: true,
        service: "gtstore-api",
        version: WORKER_VERSION,
        features: [
          "ps4_activate",
          "ps4_status",
          "ps4_refresh",
          "ps4_trial_strict",
          "android_ecdsa",
          "admin_catalog",
          "catalog_summary"
        ]
      });
    }

    // ---- ADMIN ROUTES ------------------------------------------------------------------------
    if (path.startsWith("/admin/")) {
      const configuredAdminKey = envTrim(env, "ADMIN_KEY");
      const adminKey = String(request.headers.get("X-Admin-Key") || "").trim();
      if (!configuredAdminKey || !safeEqual(adminKey, configuredAdminKey)) {
        return json({ error: "unauthorized" }, 401);
      }

      const totpSecret = envTrim(env, "ADMIN_TOTP_SECRET");
      const staticTwoFa = envTrim(env, "ADMIN_2FA");
      if (totpSecret || staticTwoFa) {
        const twoFa = String(request.headers.get("X-Admin-2FA") || "").trim();
        let twoFaOk = false;
        if (totpSecret && (await verifyTotpCode(totpSecret, twoFa))) {
          twoFaOk = true;
        }
        if (!twoFaOk && staticTwoFa) {
          if (safeEqual(twoFa, staticTwoFa) || (await verifyTotpCode(staticTwoFa, twoFa))) {
            twoFaOk = true;
          }
        }
        if (!twoFaOk) {
          return json({ error: "unauthorized_2fa" }, 401);
        }
      }
      reqState.adminAuthed = true;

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
        const rawIncoming = body && typeof body === "object" && body.packages !== undefined
          ? body.packages
          : body;
        if (!rawIncoming || typeof rawIncoming !== "object") {
          return json({ error: "invalid_catalog" }, 400);
        }

        const incomingPackages = Array.isArray(rawIncoming)
          ? rawIncoming
          : sanitizeCatalogKeys(rawIncoming);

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

        const iconOpt = optimizeCatalogIcons(finalPackages);
        finalPackages = iconOpt.optimized;

        const writeRes = await fbFetch(env, "/packages.json", {
          method: "PUT",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify(finalPackages)
        });
        if (!writeRes.ok) return json({ error: "db_write_failed" }, 502);

        const summary = buildCatalogSummary(finalPackages);
        try {
          await fbFetch(env, "/catalog_summary.json", {
            method: "PUT",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify(summary)
          });
        } catch {
          // Não bloqueia sincronização principal; /admin/catalog-summary possui fallback automático
        }

        await purgeCatalogEdgeCaches();
        return json({
          ok: true,
          count: summary.totalItems,
          totalGames: summary.totalGames,
          iconsKept: iconOpt.iconsKept,
          iconsStripped: iconOpt.iconsStripped
        });
      }

      if (request.method === "GET" && path === "/admin/catalog-summary") {
        const forceRefresh = url.searchParams.get("refresh") === "1";
        const cache = caches.default;
        const summaryCacheKey = new Request(`${CACHE_ORIGIN}/__cache/catalog_summary.json`);

        if (!forceRefresh) {
          const cached = await cache.match(summaryCacheKey);
          if (cached) return cached;
        }

        let summary = null;
        if (!forceRefresh) {
          const summaryRes = await fbFetch(env, "/catalog_summary.json");
          if (summaryRes.ok) {
            const parsedSummary = await summaryRes.json().catch(() => null);
            if (
              parsedSummary &&
              typeof parsedSummary === "object" &&
              typeof parsedSummary.totalItems === "number" &&
              Array.isArray(parsedSummary.games)
            ) {
              summary = {
                totalItems: Math.max(0, Math.floor(parsedSummary.totalItems)),
                totalGames: parsedSummary.games.length,
                games: parsedSummary.games
                  .map((g) => String(g || "").trim())
                  .filter(Boolean),
                updatedAt: Number(parsedSummary.updatedAt || 0) || Date.now()
              };
            }
          }
        }

        if (!summary) {
          const upstream = await fbFetch(env, "/packages.json");
          if (!upstream.ok) return json({ error: "upstream_error" }, 502);
          const packages = await upstream.json().catch(() => null);
          if (!packages || typeof packages !== "object") {
            summary = { totalItems: 0, totalGames: 0, games: [], updatedAt: Date.now() };
          } else {
            summary = buildCatalogSummary(packages);
            ctx.waitUntil(
              fbFetch(env, "/catalog_summary.json", {
                method: "PUT",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(summary)
              }).catch(() => {})
            );
          }
        }

        const resp = new Response(JSON.stringify({ ok: true, ...summary }), {
          status: 200,
          headers: {
            "Content-Type": "application/json; charset=utf-8",
            "Cache-Control": `public, max-age=${CATALOG_CACHE_TTL_SEC}`
          }
        });
        ctx.waitUntil(cache.put(summaryCacheKey, resp.clone()));
        return resp;
      }

      if (request.method === "GET" && path === "/admin/licenses") {
        const res = await fbFetch(env, "/licenses.json");
        if (!res.ok) {
          return json({
            error: `firebase_rtdb_${res.status}`,
            message: `Firebase RTDB retornou HTTP ${res.status} ao ler /licenses.json.`
          }, 502);
        }
        let list;
        try {
          list = (await res.json()) || {};
        } catch {
          return json({
            error: "firebase_invalid_json",
            message: "FIREBASE_URL não retornou JSON válido ao ler /licenses.json."
          }, 502);
        }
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
        if (/^(ps4|gt)-/i.test(licenseKey)) {
          licenseKey = licenseKey.toUpperCase();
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
          key: licenseKey,
          product: nextRecord.product || detectLicenseProduct(nextRecord, licenseKey),
          active: nextRecord.active === true,
          license: { key: licenseKey, ...nextRecord }
        });
      }

      return json({ error: "not_found" }, 404);
    }

    // ---- PS4 LICENSE ACTIVATION (PER CONSOLE) -------------------------------------------------
    if (request.method === "POST" && (path === "/ps4/activate" || path === "/ps4/license/activate")) {
      const configuredPs4Key = envTrim(env, "PS4_CLIENT_KEY");
      const ps4Key = String(request.headers.get("X-GtStore-Key") || "").trim();
      if (configuredPs4Key && !safeEqual(ps4Key, configuredPs4Key)) {
        return json({ error: "unauthorized", message: "Chave do cliente PS4 inválida." }, 401);
      }

      let body;
      try {
        body = await request.json();
      } catch {
        return json({ error: "invalid_json" }, 400);
      }

      const rawKey = String(body.key || body.licenseKey || body.license || "").trim().replace(/\s+/g, "");
      const deviceId = String(body.deviceId || body.consoleId || request.headers.get("X-Device-Id") || "").trim();
      const sfoSha256 = String(body.sfoSha256 || request.headers.get("X-Sfo-Sha256") || "").trim().toLowerCase();

      if (!/^[a-zA-Z0-9_-]{6,64}$/.test(rawKey) || !DEVICE_ID_REGEX.test(deviceId)) {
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
          itemId: lic.itemId || "gtstore_ps4_pkg",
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

      const secret = getSigningSecret(env);
      if (!secret) {
        return json({ error: "server_misconfigured", message: "HMAC_SECRET não configurado no Worker." }, 500);
      }
      const now = Math.floor(Date.now() / 1000);
      const sessionToken = await signHmac(
        { kind: "ps4", sub: actualKey, deviceId, iat: now, exp: now + PS4_SESSION_TTL_SEC },
        secret
      );
      return json({
        ok: true,
        product: "ps4",
        mode: "licensed",
        deviceId,
        licenseKey: actualKey,
        sessionToken,
        token: sessionToken,
        expiresIn: PS4_SESSION_TTL_SEC,
        expiresAt: now + PS4_SESSION_TTL_SEC,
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
      const rawKey = String(body.licenseKey || body.key || "").trim().replace(/\s+/g, "");
      const deviceId = String(body.deviceId || request.headers.get("X-Device-Id") || "").trim();
      const publicKey = String(body.publicKey || "").trim();
      const tsStr = String(body.ts || request.headers.get("X-Device-Ts") || "").trim();
      const sigB64 = String(body.sig || request.headers.get("X-Device-Sig") || "").trim();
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
      try {
        await importEcPublicKey(publicKey);
      } catch {
        return json({ error: "invalid_public_key" }, 400);
      }
      // Se o cliente enviar prova de posse (ts + sig) na ativação, valida estritamente;
      // versões do GtStoreClient que enviam apenas licenseKey + deviceId + publicKey na ativação
      // continuam protegidas pelo ECDSA P-256 obrigatório em todas as rotas autenticadas seguintes.
      if (tsStr || sigB64) {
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
      const expectedApkHash = envTrim(env, "ANDROID_APK_SHA256").toLowerCase();
      if (expectedApkHash && (!apkSha256 || !safeEqual(apkSha256, expectedApkHash))) {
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
          itemId: lic.itemId || "gtstore_cliente_apk",
          deviceId,
          publicKey,
          activatedAt: lic.activatedAt || Date.now(),
          ...(apkSha256 ? { lastApkSha256: apkSha256 } : {}),
          updatedAt: Date.now()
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

      const hmacSecret = envTrim(env, "HMAC_SECRET");
      if (!hmacSecret) {
        return json({ error: "server_misconfigured" }, 500);
      }
      const now = Math.floor(Date.now() / 1000);
      const token = await signHmac(
        { kind: "android", sub: licenseKey, deviceId, iat: now, exp: now + TOKEN_TTL_SEC },
        hmacSecret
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
          : Promise.resolve({ licensed: false, revoked: Boolean(bearer && !devId), wrongProduct: false, licenseKey: "" }),
        devId
          ? getPs4TrialRecord(env, devId, false)
          : Promise.resolve({ ok: true, downloadsUsed: 0 })
      ]);

      return json({
        ok: true,
        mode: sess.licensed ? "licensed" : "trial",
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

    if (request.method === "POST" && path === "/ps4/refresh") {
      if (client.kind !== "ps4") {
        return json({ error: "forbidden" }, 403);
      }
      if (client.dbError) {
        return json({ error: "db_error" }, 502);
      }
      if (!client.licensed || !client.licenseKey || !client.deviceId) {
        return buildPs4RevokedResponse(client);
      }
      const secret = getSigningSecret(env);
      if (!secret) return json({ error: "server_misconfigured" }, 500);
      const now = Math.floor(Date.now() / 1000);
      const sessionToken = await signHmac(
        { kind: "ps4", sub: client.licenseKey, deviceId: client.deviceId, iat: now, exp: now + PS4_SESSION_TTL_SEC },
        secret
      );
      return json({
        ok: true,
        product: "ps4",
        mode: "licensed",
        deviceId: client.deviceId,
        licenseKey: client.licenseKey,
        sessionToken,
        token: sessionToken,
        expiresIn: PS4_SESSION_TTL_SEC,
        expiresAt: now + PS4_SESSION_TTL_SEC
      });
    }

    if (request.method === "POST" && path === "/ps4/trial-consume") {
      if (client.kind !== "ps4") {
        return json({ error: "forbidden" }, 403);
      }
      if (client.licensed) {
        return json({
          ok: true,
          licensed: true,
          trialUsed: 0,
          quotaUsed: 0,
          trialMax: PS4_TRIAL_MAX
        });
      }
      let body = {};
      try {
        body = await request.json();
      } catch {
        body = {};
      }
      const bodyDevId = String(body.deviceId || "").trim();
      if (client.deviceId && bodyDevId && !safeEqual(client.deviceId, bodyDevId)) {
        return json({ error: "device_mismatch", message: "Identificador do console divergente." }, 403);
      }
      const devId = client.deviceId || bodyDevId;
      if (!DEVICE_ID_REGEX.test(devId)) {
        return json({ error: "trial_device_required", message: "Identificador do console inválido." }, 400);
      }
      const catalogIndex = String(body.catalogIndex || "").trim();
      const cusa = String(body.cusa || "").trim();

      for (let attempt = 0; attempt < 2; attempt++) {
        const trial = await getPs4TrialRecord(env, devId, true);
        if (!trial.ok) return json({ error: "db_error" }, 502);
        if (trial.downloadsUsed >= PS4_TRIAL_MAX) {
          return json({
            error: "trial_quota_reached",
            quotaReached: true,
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
        if (writeRes.status === 412 && attempt === 0) {
          continue;
        }
        if (!writeRes.ok) {
          return json({ error: "db_write_failed" }, writeRes.status === 412 ? 409 : 502);
        }
        return json({
          ok: true,
          trialUsed: nextUsed,
          quotaUsed: nextUsed,
          trialMax: PS4_TRIAL_MAX
        });
      }
      return json({ error: "db_conflict" }, 409);
    }

    if (request.method === "GET" && path === "/android/session") {
      if (client.kind !== "android" || !client.payload) {
        return json({ error: "forbidden" }, 403);
      }
      return json({
        ok: true,
        kind: client.kind,
        licenseKey: client.payload.sub,
        expiresAt: client.payload.exp,
        licenseExpiresAt: client.licenseExpiresAt || 0,
        hardwareBound: Boolean(client.hardwareBound)
      });
    }

    if (request.method === "POST" && path === "/android/refresh") {
      if (client.kind !== "android" || !client.payload) {
        return json({ error: "forbidden" }, 403);
      }
      const hmacSecret = envTrim(env, "HMAC_SECRET");
      if (!hmacSecret) return json({ error: "server_misconfigured" }, 500);
      const now = Math.floor(Date.now() / 1000);
      const token = await signHmac(
        { kind: "android", sub: client.payload.sub, deviceId: client.payload.deviceId, iat: now, exp: now + TOKEN_TTL_SEC },
        hmacSecret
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

    // Imposição estrita: PS4 sem licença vitalícia ativa fica SEMPRE preso ao Modo Teste
    const isPs4Unlicensed = client.kind === "ps4" && !client.licensed;
    if (isPs4Unlicensed && client.hadBearer && !isTrialReq) {
      return buildPs4RevokedResponse(client);
    }
    const effectiveTrialMode = isTrialReq || isPs4Unlicensed;

    if (request.method === "GET" && (path === "/catalog" || path === "/packages.json")) {
      const catalogCacheKey = new Request(
        `${CACHE_ORIGIN}/__cache/catalog_${stripUrls ? "public" : "full"}_${effectiveTrialMode ? "trial" : "all"}.json`
      );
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
              "X-Cache": "HIT-304",
              "X-GtStore-Mode": effectiveTrialMode ? "trial" : "full"
            }
          });
        }
        const hit = new Response(cached.body, cached);
        hit.headers.set("X-Cache", "HIT");
        hit.headers.set("X-GtStore-Mode", effectiveTrialMode ? "trial" : "full");
        return hit;
      }

      const upstream = await fbFetch(env, "/packages.json");
      if (!upstream.ok) return json({ error: "upstream_error" }, 502);
      const rawText = await upstream.text();
      const bodyText = effectiveTrialMode
        ? filterTrialCatalogJson(rawText, stripUrls)
        : (stripUrls ? sanitizeCatalogJson(rawText) : rawText);
      const etag = await sha256Etag(bodyText);

      const resp = new Response(bodyText, {
        status: 200,
        headers: {
          "Content-Type": "application/json; charset=utf-8",
          "Cache-Control": `public, max-age=${CATALOG_CACHE_TTL_SEC}`,
          "ETag": etag,
          "X-Cache": "MISS",
          "X-GtStore-Mode": effectiveTrialMode ? "trial" : "full"
        }
      });
      ctx.waitUntil(cache.put(catalogCacheKey, resp.clone()));

      if (matchesIfNoneMatch(request, etag)) {
        return new Response(null, {
          status: 304,
          headers: {
            "ETag": etag,
            "Cache-Control": `public, max-age=${CATALOG_CACHE_TTL_SEC}`,
            "X-Cache": "MISS-304",
            "X-GtStore-Mode": effectiveTrialMode ? "trial" : "full"
          }
        });
      }
      return resp;
    }

    const pkgMatch = path.match(/^\/(?:pkg|packages)\/([a-zA-Z0-9._-]{1,128})(?:\.json)?$/);
    if (request.method === "GET" && pkgMatch) {
      const idx = pkgMatch[1];

      if (client.kind === "ps4" && effectiveTrialMode) {
        const quotaGuard = await enforcePs4TrialQuota(env, client);
        if (quotaGuard) return quotaGuard;
      }

      const resolved = await resolvePackageEntry(env, idx);
      if (!resolved.ok) return json({ error: "upstream_error" }, 502);
      if (!resolved.item) {
        return json({ error: "not_found" }, 404);
      }

      if (client.kind === "ps4" && effectiveTrialMode) {
        const eligibleGuard = await enforcePs4TrialPackageEligibility(env, ctx, idx, resolved);
        if (eligibleGuard) return eligibleGuard;
      }

      return new Response(resolved.rawText || JSON.stringify(resolved.item), {
        status: 200,
        headers: {
          "Content-Type": "application/json; charset=utf-8",
          "Cache-Control": "no-store",
          "X-GtStore-Mode": effectiveTrialMode ? "trial" : "full"
        }
      });
    }

    const renewMatch = path.match(/^\/renew\/([a-zA-Z0-9._-]{1,128})$/) ||
                       (request.method === "PATCH" ? path.match(/^\/packages\/([a-zA-Z0-9._-]{1,128})\.json$/) : null);
    if ((request.method === "POST" || request.method === "PATCH") && renewMatch) {
      const idx = renewMatch[1];

      if (client.kind === "ps4" && effectiveTrialMode) {
        const quotaGuard = await enforcePs4TrialQuota(env, client);
        if (quotaGuard) return quotaGuard;
      }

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

      const resolved = await resolvePackageEntry(env, idx);
      if (!resolved.ok) return json({ error: "upstream_error" }, 502);
      const existing = resolved.item;
      if (!existing || typeof existing !== "object") {
        return json({ error: "pkg_not_found" }, 404);
      }

      if (client.kind === "ps4" && effectiveTrialMode) {
        const eligibleGuard = await enforcePs4TrialPackageEligibility(env, ctx, idx, resolved);
        if (eligibleGuard) return eligibleGuard;
      }

      if (body.cusa && existing.cusa && String(body.cusa).toUpperCase() !== String(existing.cusa).toUpperCase()) {
        return json({ error: "cusa_mismatch" }, 409);
      }
      if (body.fileName && existing.fileName && String(body.fileName).trim() !== String(existing.fileName).trim()) {
        return json({ error: "filename_mismatch" }, 409);
      }

      const patchRes = await fbFetch(env, `/packages/${encodeURIComponent(resolved.key)}.json`, {
        method: "PATCH",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ url: nextUrl, urlUpdatedAt: Date.now() })
      });
      if (!patchRes.ok) return json({ error: "patch_failed" }, 502);
      if (!stripUrls) {
        ctx.waitUntil(purgeCatalogEdgeCaches());
      }
      return json({ ok: true, idx: resolved.key });
    }

    return json({ error: "not_found" }, 404);
}

export default {
  async fetch(request, env, ctx) {
    const reqState = { adminAuthed: false };
    try {
      return await handleRequest(request, env, ctx, reqState);
    } catch (err) {
      if (err instanceof WorkerConfigError) {
        if (reqState.adminAuthed) {
          return json({ error: err.code, message: err.publicMessage }, err.status || 500);
        }
        return json({
          error: "service_unavailable",
          message: "Serviço temporariamente indisponível."
        }, 503);
      }
      console.error("gtstore_worker_unhandled", err && err.name ? err.name : "Error");
      return json({
        error: "worker_internal_error",
        message: "Erro interno ao processar requisição no Worker."
      }, 500);
    }
  }
};
