export const PRODUCTS = {
  gtstore_ps4_pkg: {
    itemId: "gtstore_ps4_pkg",
    product: "ps4",
    prefix: "PS4",
    title: "PKG PS4 — Licença Vitalícia",
    priceCents: 1999,
    description: "Exclusiva para 1 console PS4 — desbloqueia toda a biblioteca de jogos, updates e DLCs sem limite de downloads."
  },
  gtstore_cliente_apk: {
    itemId: "gtstore_cliente_apk",
    product: "android",
    prefix: "GT",
    title: "APK Android — Licença Vitalícia",
    priceCents: 4999,
    description: "Exclusiva para 1 aparelho Android — catálogo completo e envio direto para o PS4 na rede local."
  }
};

export const DEFAULT_WORKER_URL = "https://api.gontijotech.com.br";
export const DEFAULT_APK_URL = "https://drive.google.com/file/d/1jWwX0c519JyUBIGW9G_FPMjP9WNV2LoE/view?usp=drivesdk";
export const DEFAULT_PKG_URL = "https://drive.google.com/file/d/1LQjaLCEYzyq7r8UZZHJlPXIhynlKjMzd/view?usp=drivesdk";

const INFINITEPAY_CHECKOUT_URL = "https://api.infinitepay.io/invoices/public/checkout/links";
const INFINITEPAY_CHECK_URL = "https://api.infinitepay.io/invoices/public/checkout/payment_check";

export function jsonResponse(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store, no-cache, must-revalidate",
      "X-Content-Type-Options": "nosniff"
    }
  });
}

export function sanitizeHttpsUrl(raw, fallback) {
  const value = String(raw || "").trim();
  if (!value) return fallback;
  try {
    const parsed = new URL(value);
    if (parsed.protocol === "https:") {
      return parsed.toString().replace(/\/$/, "");
    }
  } catch {
    // Ignora URL inválida e usa fallback seguro
  }
  return fallback;
}

export function formatBrlFromCents(cents) {
  return (cents / 100).toLocaleString("pt-BR", {
    style: "currency",
    currency: "BRL"
  });
}

export function getCatalogProducts(env) {
  const ps4Override = Number.parseInt(String(env?.PS4_PRICE_CENTS || ""), 10);
  const apkOverride = Number.parseInt(String(env?.APK_PRICE_CENTS || ""), 10);

  const ps4PriceCents = Number.isFinite(ps4Override) && ps4Override >= 100
    ? ps4Override
    : PRODUCTS.gtstore_ps4_pkg.priceCents;

  const apkPriceCents = Number.isFinite(apkOverride) && apkOverride >= 100
    ? apkOverride
    : PRODUCTS.gtstore_cliente_apk.priceCents;

  return {
    gtstore_ps4_pkg: {
      ...PRODUCTS.gtstore_ps4_pkg,
      priceCents: ps4PriceCents,
      priceFormatted: formatBrlFromCents(ps4PriceCents)
    },
    gtstore_cliente_apk: {
      ...PRODUCTS.gtstore_cliente_apk,
      priceCents: apkPriceCents,
      priceFormatted: formatBrlFromCents(apkPriceCents)
    }
  };
}

export function getProductById(env, rawItemId) {
  const catalog = getCatalogProducts(env);
  const itemId = String(rawItemId || "").trim();
  return catalog[itemId] || null;
}

export function getProductConfig(env) {
  const catalog = getCatalogProducts(env);
  const workerUrl = sanitizeHttpsUrl(env?.GTSTORE_WORKER_URL, DEFAULT_WORKER_URL);
  const apkDownloadUrl = sanitizeHttpsUrl(env?.APK_DOWNLOAD_URL, DEFAULT_APK_URL);
  const pkgDownloadUrl = sanitizeHttpsUrl(env?.PKG_DOWNLOAD_URL, DEFAULT_PKG_URL);
  const supportWhatsapp = String(env?.SUPPORT_WHATSAPP || "").replace(/\D/g, "").slice(0, 15);
  const publicBaseUrl = sanitizeHttpsUrl(env?.PUBLIC_BASE_URL, "");

  return {
    products: catalog,
    workerUrl,
    apkDownloadUrl,
    pkgDownloadUrl,
    supportWhatsapp,
    publicBaseUrl
  };
}

export function generateLicenseKey(itemId) {
  const prod = PRODUCTS[itemId] || PRODUCTS.gtstore_ps4_pkg;
  const alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  const randBlock = (len) => {
    const arr = new Uint8Array(len);
    crypto.getRandomValues(arr);
    return Array.from(arr, (b) => alphabet[b % alphabet.length]).join("");
  };
  return `${prod.prefix}-${randBlock(4)}-${randBlock(4)}-${randBlock(4)}`;
}

export function normalizeCustomerName(raw) {
  return String(raw || "")
    .replace(/[\u0000-\u001F\u007F<>]/g, " ")
    .replace(/\s+/g, " ")
    .trim()
    .slice(0, 80);
}

export function normalizeCustomerEmail(raw) {
  const cleaned = String(raw || "").trim().toLowerCase().slice(0, 120);
  if (!cleaned) return "";
  if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(cleaned)) return "";
  return cleaned;
}

export function normalizeWhatsapp(raw) {
  const digits = String(raw || "").replace(/\D/g, "");
  if (digits.length < 10 || digits.length > 15) return "";
  if ((digits.length === 10 || digits.length === 11) && !digits.startsWith("55")) {
    return `55${digits}`;
  }
  return digits;
}

export function isValidOrderNsu(value) {
  return /^[a-zA-Z0-9-]{8,80}$/.test(String(value || "").trim());
}

export function resolvePublicOrigin(request, env) {
  const configured = sanitizeHttpsUrl(env?.PUBLIC_BASE_URL, "");
  if (configured) return configured;
  return new URL(request.url).origin;
}

export async function createInfinitePayLink(env, { orderNsu, amountCents, redirectUrl, webhookUrl, description }) {
  const handle = String(env?.INFINITEPAY_HANDLE || "").trim().replace(/^\$/, "");
  if (!handle) {
    throw new Error("INFINITEPAY_HANDLE não configurado nas variáveis do Cloudflare.");
  }

  const headers = {
    "Content-Type": "application/json; charset=utf-8",
    Accept: "application/json"
  };
  const token = String(env?.INFINITEPAY_TOKEN || "").trim();
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }

  const payload = {
    handle,
    order_nsu: orderNsu,
    redirect_url: redirectUrl,
    webhook_url: webhookUrl,
    items: [
      {
        quantity: 1,
        price: amountCents,
        description
      }
    ]
  };

  const response = await fetch(INFINITEPAY_CHECKOUT_URL, {
    method: "POST",
    headers,
    body: JSON.stringify(payload)
  });

  const text = await response.text();
  let data = null;
  try {
    data = text ? JSON.parse(text) : null;
  } catch {
    data = null;
  }

  if (!response.ok) {
    const detail = data?.message || data?.error || text.slice(0, 160) || `HTTP ${response.status}`;
    throw new Error(`Falha ao gerar checkout InfinitePay: ${detail}`);
  }

  const checkoutUrl = data?.url || data?.checkout_url || data?.link || "";
  if (!checkoutUrl || !checkoutUrl.startsWith("https://")) {
    throw new Error("InfinitePay não retornou uma URL de checkout válida.");
  }

  return checkoutUrl;
}

export async function verifyInfinitePayPayment(env, { orderNsu, transactionNsu, slug }) {
  const handle = String(env?.INFINITEPAY_HANDLE || "").trim().replace(/^\$/, "");
  if (!handle) {
    throw new Error("INFINITEPAY_HANDLE não configurado.");
  }

  const headers = {
    "Content-Type": "application/json; charset=utf-8",
    Accept: "application/json"
  };
  const token = String(env?.INFINITEPAY_TOKEN || "").trim();
  if (token) {
    headers.Authorization = `Bearer ${token}`;
  }

  const response = await fetch(INFINITEPAY_CHECK_URL, {
    method: "POST",
    headers,
    body: JSON.stringify({
      handle,
      order_nsu: orderNsu,
      transaction_nsu: transactionNsu,
      slug
    })
  });

  const text = await response.text();
  let data = null;
  try {
    data = text ? JSON.parse(text) : null;
  } catch {
    data = null;
  }

  if (!response.ok || !data) {
    return { ok: false, paid: false, paidAmount: 0, raw: data || text };
  }

  const paid = data.paid === true;
  const paidAmount = Number(data.paid_amount ?? data.amount ?? 0);
  return { ok: true, paid, paidAmount, raw: data };
}

async function generateTotpCode(base32Secret) {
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

  const counter = Math.floor(Date.now() / 1000 / 30);
  const counterBytes = new Uint8Array(8);
  const view = new DataView(counterBytes.buffer);
  view.setUint32(0, Math.floor(counter / 0x100000000), false);
  view.setUint32(4, counter >>> 0, false);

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

async function buildWorkerAdminHeaders(env) {
  const adminKey = String(env?.GTSTORE_ADMIN_KEY || "").trim();
  if (!adminKey) {
    throw new Error("GTSTORE_ADMIN_KEY não configurada nas variáveis do Cloudflare.");
  }

  const headers = {
    Accept: "application/json",
    "Content-Type": "application/json; charset=utf-8",
    "X-Admin-Key": adminKey
  };

  const cfId = String(env?.CF_ACCESS_CLIENT_ID || "").trim();
  const cfSecret = String(env?.CF_ACCESS_CLIENT_SECRET || "").trim();
  if (cfId && cfSecret) {
    headers["CF-Access-Client-Id"] = cfId;
    headers["CF-Access-Client-Secret"] = cfSecret;
  }

  const totpSecret = String(env?.ADMIN_TOTP_SECRET || "").trim();
  if (totpSecret) {
    const code = await generateTotpCode(totpSecret);
    if (code) {
      headers["X-Admin-2FA"] = code;
    }
  }

  return headers;
}

function extractLicenseKeyFromObject(obj) {
  if (!obj || typeof obj !== "object") return "";
  return String(obj.licenseKey || obj.key || obj.id || "").trim();
}

function normalizeLicensesCollection(payload) {
  if (Array.isArray(payload)) {
    return payload.filter((item) => item && typeof item === "object");
  }
  const source = payload?.licenses ?? payload?.items ?? payload?.data ?? null;
  if (Array.isArray(source)) {
    return source.filter((item) => item && typeof item === "object");
  }
  if (source && typeof source === "object") {
    return Object.entries(source)
      .filter(([, item]) => item && typeof item === "object")
      .map(([key, item]) => ({ ...item, key: item.key || item.licenseKey || key }));
  }
  return [];
}

async function findExistingLicenseByOrderId(workerUrl, headers, orderNsu) {
  try {
    const resp = await fetch(`${workerUrl}/admin/licenses`, {
      method: "GET",
      headers
    });
    if (!resp.ok) return "";
    const payload = await resp.json();
    const list = normalizeLicensesCollection(payload);

    const match = list.find((item) => {
      const itemOrder = String(item?.orderId || item?.order || "").trim();
      const itemNote = String(item?.note || "");
      return itemOrder === orderNsu || itemNote.includes(orderNsu);
    });
    return extractLicenseKeyFromObject(match);
  } catch {
    return "";
  }
}

export async function provisionGtStoreLicense(env, pedido, { transactionNsu = "", receiptUrl = "" } = {}) {
  const cfg = getProductConfig(env);
  const headers = await buildWorkerAdminHeaders(env);

  const prod =
    getProductById(env, pedido.itemId) ||
    (pedido.product === "android" ? cfg.products.gtstore_cliente_apk : cfg.products.gtstore_ps4_pkg);

  const buildResult = (licenseKey) => ({
    licenseKey,
    orderId: pedido.orderNsu,
    itemId: prod.itemId,
    product: prod.product,
    planTitle: prod.title,
    amountCents: pedido.amountCents || prod.priceCents,
    priceFormatted: formatBrlFromCents(pedido.amountCents || prod.priceCents),
    apkDownloadUrl: prod.product === "android" ? cfg.apkDownloadUrl : "",
    pkgDownloadUrl: prod.product === "ps4" ? cfg.pkgDownloadUrl : "",
    downloadUrl: prod.product === "ps4" ? cfg.pkgDownloadUrl : cfg.apkDownloadUrl,
    supportWhatsapp: cfg.supportWhatsapp,
    receiptUrl: receiptUrl || "",
    issuedAt: Date.now()
  });

  // Proteção contra concorrência entre webhook e retorno: reaproveita chave se já existir para este order_nsu
  const existingKey = await findExistingLicenseByOrderId(cfg.workerUrl, headers, pedido.orderNsu);
  if (existingKey) {
    return buildResult(existingKey);
  }

  const licenseKey = generateLicenseKey(prod.itemId);
  const noteParts = [
    "Compra Loja Pix InfinitePay",
    `${prod.title} (${prod.priceFormatted})`,
    pedido.customerName,
    pedido.whatsapp ? `WA: ${pedido.whatsapp}` : "",
    pedido.customerEmail ? `Email: ${pedido.customerEmail}` : "",
    transactionNsu ? `NSU: ${transactionNsu}` : ""
  ].filter(Boolean);

  const createPayload = {
    licenseKey,
    key: licenseKey,
    active: true,
    product: prod.product,
    itemId: prod.itemId,
    orderId: pedido.orderNsu,
    customerName: pedido.customerName,
    customerEmail: pedido.customerEmail || "",
    whatsapp: pedido.whatsapp || "",
    deviceId: "",
    note: noteParts.join(" | "),
    createdAt: Date.now()
  };

  const resp = await fetch(`${cfg.workerUrl}/admin/licenses`, {
    method: "POST",
    headers,
    body: JSON.stringify(createPayload)
  });

  const text = await resp.text();
  let data = null;
  try {
    data = text ? JSON.parse(text) : null;
  } catch {
    data = null;
  }

  if (!resp.ok) {
    const detail = data?.error || data?.message || text.slice(0, 140) || `HTTP ${resp.status}`;
    throw new Error(`Falha ao emitir licença no Worker GTSTORE: ${detail}`);
  }

  const target = data?.license || data?.data || data;
  const confirmedKey = extractLicenseKeyFromObject(target) || licenseKey;
  return buildResult(confirmedKey);
}

// ============================================================================
// ÁREA DO USUÁRIO — AUTENTICAÇÃO POR TELEFONE + SESSÃO HMAC + CONSULTA DE CHAVES
// ============================================================================

const USER_SESSION_TTL_SEC = 60 * 60 * 2; // 2 horas
const PBKDF2_ITERATIONS = 100000;

function b64urlEncodeBytes(bytes) {
  let bin = "";
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

function b64urlDecodeBytes(str) {
  const clean = String(str || "");
  const pad = clean.length % 4 === 0 ? "" : "=".repeat(4 - (clean.length % 4));
  const bin = atob(clean.replace(/-/g, "+").replace(/_/g, "/") + pad);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

export function safeEqualStrings(a, b) {
  if (typeof a !== "string" || typeof b !== "string") return false;
  const enc = new TextEncoder();
  const ba = enc.encode(a);
  const bb = enc.encode(b);
  if (ba.length !== bb.length || ba.length === 0) return false;
  let diff = 0;
  for (let i = 0; i < ba.length; i++) diff |= ba[i] ^ bb[i];
  return diff === 0;
}

async function derivePasswordHash(passwordPlain, saltB64) {
  const enc = new TextEncoder();
  const keyMaterial = await crypto.subtle.importKey(
    "raw",
    enc.encode(String(passwordPlain)),
    "PBKDF2",
    false,
    ["deriveBits"]
  );
  const saltBytes = b64urlDecodeBytes(saltB64);
  const bits = await crypto.subtle.deriveBits(
    {
      name: "PBKDF2",
      hash: "SHA-256",
      salt: saltBytes,
      iterations: PBKDF2_ITERATIONS
    },
    keyMaterial,
    256
  );
  return b64urlEncodeBytes(new Uint8Array(bits));
}

export async function createPasswordDigest(passwordPlain) {
  const salt = new Uint8Array(16);
  crypto.getRandomValues(salt);
  const saltB64 = b64urlEncodeBytes(salt);
  const hashB64 = await derivePasswordHash(passwordPlain, saltB64);
  return { salt: saltB64, hash: hashB64 };
}

export async function verifyPasswordDigest(passwordPlain, saltB64, expectedHashB64) {
  if (!passwordPlain || !saltB64 || !expectedHashB64) return false;
  try {
    const computed = await derivePasswordHash(passwordPlain, saltB64);
    return safeEqualStrings(computed, expectedHashB64);
  } catch {
    return false;
  }
}

function getUserSessionSecret(env) {
  return String(env?.USER_SESSION_SECRET || env?.GTSTORE_ADMIN_KEY || "").trim();
}

export async function signUserSessionToken(env, { phone, customerName = "" }) {
  const secret = getUserSessionSecret(env);
  if (!secret) {
    throw new Error("Segredo de sessão não configurado no servidor.");
  }
  const now = Math.floor(Date.now() / 1000);
  const payload = {
    kind: "customer",
    sub: phone,
    name: normalizeCustomerName(customerName),
    iat: now,
    exp: now + USER_SESSION_TTL_SEC
  };
  const enc = new TextEncoder();
  const payloadB64 = b64urlEncodeBytes(enc.encode(JSON.stringify(payload)));
  const key = await crypto.subtle.importKey(
    "raw",
    enc.encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  const sig = new Uint8Array(await crypto.subtle.sign("HMAC", key, enc.encode(payloadB64)));
  return {
    token: `${payloadB64}.${b64urlEncodeBytes(sig)}`,
    expiresIn: USER_SESSION_TTL_SEC,
    expiresAt: payload.exp
  };
}

export async function verifyUserSessionToken(env, token) {
  const secret = getUserSessionSecret(env);
  if (!secret || !token) return null;
  const parts = String(token).trim().split(".");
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
    const valid = await crypto.subtle.verify(
      "HMAC",
      key,
      b64urlDecodeBytes(sigB64),
      enc.encode(payloadB64)
    );
    if (!valid) return null;
    const payload = JSON.parse(new TextDecoder().decode(b64urlDecodeBytes(payloadB64)));
    if (
      !payload ||
      payload.kind !== "customer" ||
      !payload.sub ||
      typeof payload.exp !== "number" ||
      Date.now() / 1000 > payload.exp
    ) {
      return null;
    }
    return payload;
  } catch {
    return null;
  }
}

export function getUserKvKey(normalizedPhone) {
  return `user:${normalizedPhone}`;
}

export function validateCustomerPassword(rawPassword, normalizedPhone = "") {
  if (typeof rawPassword !== "string") {
    return { ok: false, error: "Crie uma senha com pelo menos 6 caracteres." };
  }
  if (rawPassword.length < 6) {
    return { ok: false, error: "A senha deve ter pelo menos 6 caracteres." };
  }
  if (rawPassword.length > 128) {
    return { ok: false, error: "A senha deve ter no máximo 128 caracteres." };
  }
  if (/^\s+$/.test(rawPassword)) {
    return { ok: false, error: "A senha não pode conter apenas espaços." };
  }

  const passDigits = rawPassword.replace(/\D/g, "");
  const phoneDigits = String(normalizedPhone || "").replace(/\D/g, "");
  if (passDigits && phoneDigits) {
    const localPhone =
      phoneDigits.startsWith("55") && phoneDigits.length >= 12
        ? phoneDigits.slice(2)
        : phoneDigits;
    const onlyPhoneChars = /^[0-9+\s().-]+$/.test(rawPassword.trim());
    if (
      onlyPhoneChars &&
      (passDigits === phoneDigits || passDigits === localPhone || `55${passDigits}` === phoneDigits)
    ) {
      return {
        ok: false,
        error: "Por segurança, a senha não pode ser igual ao seu número de telefone."
      };
    }
  }

  return { ok: true, password: rawPassword };
}

/**
 * Garante o cadastro do cliente no PIX_KV após a confirmação da compra, preservando a senha criada
 * pelo cliente (hash PBKDF2-SHA256) sem jamais usar o telefone como senha nem sobrescrever contas existentes.
 */
export async function upsertCustomerAccountFromPurchase(env, pedido, liberacao = null) {
  if (!env?.PIX_KV) return null;
  const phone = normalizeWhatsapp(pedido?.whatsapp);
  if (!phone) return null;

  const kvKey = getUserKvKey(phone);
  const existing = (await env.PIX_KV.get(kvKey, "json").catch(() => null)) || null;
  const now = Date.now();
  const customerName = normalizeCustomerName(pedido?.customerName || existing?.customerName || "");
  const customerEmail = normalizeCustomerEmail(pedido?.customerEmail || existing?.customerEmail || "");

  // Preserva credencial já existente; em contas novas, usa exclusivamente o hash da senha criada pelo cliente
  const passwordSalt = existing?.passwordSalt || pedido?.passwordSalt || "";
  const passwordHash = existing?.passwordHash || pedido?.passwordHash || "";

  const knownLicenses = Array.isArray(existing?.licenses) ? [...existing.licenses] : [];
  if (liberacao?.licenseKey) {
    const idx = knownLicenses.findIndex((item) => item?.licenseKey === liberacao.licenseKey);
    const entry = {
      licenseKey: liberacao.licenseKey,
      product: liberacao.product || pedido?.product || "ps4",
      itemId: liberacao.itemId || pedido?.itemId || "gtstore_ps4_pkg",
      planTitle: liberacao.planTitle || pedido?.planTitle || "",
      orderId: liberacao.orderId || pedido?.orderNsu || "",
      createdAt: liberacao.issuedAt || now
    };
    if (idx >= 0) {
      knownLicenses[idx] = { ...knownLicenses[idx], ...entry };
    } else {
      knownLicenses.unshift(entry);
    }
  }

  const record = {
    phone,
    customerName,
    customerEmail,
    passwordSalt,
    passwordHash,
    licenses: knownLicenses.slice(0, 50),
    createdAt: existing?.createdAt || now,
    updatedAt: now
  };

  await env.PIX_KV.put(kvKey, JSON.stringify(record));
  return record;
}

function extractPhoneCandidatesFromLicense(item) {
  const candidates = [];
  const direct = normalizeWhatsapp(item?.whatsapp || item?.phone || item?.telefone);
  if (direct) candidates.push(direct);

  const note = String(item?.note || "");
  const waMatch = note.match(/WA:\s*([0-9+\s()-]{10,20})/i);
  if (waMatch && waMatch[1]) {
    const fromNote = normalizeWhatsapp(waMatch[1]);
    if (fromNote && !candidates.includes(fromNote)) {
      candidates.push(fromNote);
    }
  }
  return candidates;
}

function resolveLicenseProduct(item, key) {
  const prod = String(item?.product || "").trim().toLowerCase();
  if (prod === "ps4" || prod === "android") return prod;
  const itemId = String(item?.itemId || "").trim().toLowerCase();
  if (itemId.includes("ps4")) return "ps4";
  if (itemId.includes("apk") || itemId.includes("android") || itemId.includes("cliente")) return "android";
  return String(key || "").trim().toUpperCase().startsWith("GT-") ? "android" : "ps4";
}

/**
 * Consulta as licenças vinculadas exclusivamente ao telefone autenticado (combinando Worker API + cache KV do cliente).
 */
export async function fetchCustomerLicensesByPhone(env, normalizedPhone) {
  const cfg = getProductConfig(env);
  const byKey = new Map();
  let resolvedName = "";

  // 1) Busca fonte oficial no Worker da API (/admin/licenses) filtrando estritamente pelo telefone do usuário
  try {
    const headers = await buildWorkerAdminHeaders(env);
    const resp = await fetch(`${cfg.workerUrl}/admin/licenses`, {
      method: "GET",
      headers
    });
    if (resp.ok) {
      const payload = await resp.json().catch(() => null);
      const list = normalizeLicensesCollection(payload);
      for (const item of list) {
        const key = extractLicenseKeyFromObject(item);
        if (!key) continue;
        const phones = extractPhoneCandidatesFromLicense(item);
        if (!phones.includes(normalizedPhone)) continue;

        const product = resolveLicenseProduct(item, key);
        const isPs4 = product === "ps4";
        const active = item.active !== false;
        const bound = Boolean(String(item.deviceId || item.boundDeviceId || "").trim());
        if (!resolvedName && item.customerName) {
          resolvedName = normalizeCustomerName(item.customerName);
        }

        byKey.set(key, {
          licenseKey: key,
          product,
          planTitle: isPs4 ? PRODUCTS.gtstore_ps4_pkg.title : PRODUCTS.gtstore_cliente_apk.title,
          active,
          bound,
          statusLabel: !active ? "Revogada" : (bound ? "Ativa · Vinculada" : "Ativa · Livre"),
          orderId: String(item.orderId || "").trim(),
          createdAt: Number(item.createdAt || 0) || 0,
          downloadUrl: isPs4 ? cfg.pkgDownloadUrl : cfg.apkDownloadUrl,
          downloadLabel: isPs4 ? "Baixar PKG PS4" : "Baixar APK Android"
        });
      }
    }
  } catch {
    // Fallback silencioso para registros em PIX_KV caso API esteja temporariamente indisponível
  }

  // 2) Complementa com licenças salvas no registro do cliente em PIX_KV (caso a API oscile)
  if (env?.PIX_KV) {
    const userRec = await env.PIX_KV.get(getUserKvKey(normalizedPhone), "json").catch(() => null);
    if (userRec) {
      if (!resolvedName && userRec.customerName) {
        resolvedName = normalizeCustomerName(userRec.customerName);
      }
      if (Array.isArray(userRec.licenses)) {
        for (const lic of userRec.licenses) {
          const key = String(lic?.licenseKey || "").trim();
          if (!key || byKey.has(key)) continue;
          const product = resolveLicenseProduct(lic, key);
          const isPs4 = product === "ps4";
          byKey.set(key, {
            licenseKey: key,
            product,
            planTitle: lic.planTitle || (isPs4 ? PRODUCTS.gtstore_ps4_pkg.title : PRODUCTS.gtstore_cliente_apk.title),
            active: true,
            bound: false,
            statusLabel: "Ativa",
            orderId: String(lic.orderId || "").trim(),
            createdAt: Number(lic.createdAt || 0) || 0,
            downloadUrl: isPs4 ? cfg.pkgDownloadUrl : cfg.apkDownloadUrl,
            downloadLabel: isPs4 ? "Baixar PKG PS4" : "Baixar APK Android"
          });
        }
      }
    }
  }

  const licenses = Array.from(byKey.values()).sort((a, b) => (b.createdAt || 0) - (a.createdAt || 0));
  return {
    customerName: resolvedName,
    licenses,
    apkDownloadUrl: cfg.apkDownloadUrl,
    pkgDownloadUrl: cfg.pkgDownloadUrl
  };
}

/**
 * Consulta o resumo leve do catálogo no Worker da API (somente total de itens cadastrados + nomes dos Game Base).
 */
export async function fetchCatalogSummaryFromWorker(env) {
  const cfg = getProductConfig(env);
  const headers = await buildWorkerAdminHeaders(env);

  const resp = await fetch(`${cfg.workerUrl}/admin/catalog-summary`, {
    method: "GET",
    headers
  });

  if (!resp.ok) {
    throw new Error(`Worker retornou HTTP ${resp.status}`);
  }

  const data = await resp.json().catch(() => null);
  if (!data || typeof data !== "object" || !Array.isArray(data.games)) {
    throw new Error("Resposta inválida do resumo de catálogo.");
  }

  const games = data.games
    .map((name) => String(name || "").replace(/[\u0000-\u001F\u007F]/g, " ").trim().slice(0, 140))
    .filter(Boolean);

  const totalItems = Math.max(
    games.length,
    Number.isFinite(Number(data.totalItems)) ? Math.floor(Number(data.totalItems)) : games.length
  );

  return {
    totalItems,
    totalGames: games.length,
    games,
    updatedAt: Number(data.updatedAt || 0) || Date.now()
  };
}


