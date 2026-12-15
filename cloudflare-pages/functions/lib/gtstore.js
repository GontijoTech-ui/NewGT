export const DEFAULT_PRICE_CENTS = 4990;
export const DEFAULT_WORKER_URL = "https://api.gontijotech.com.br";
export const DEFAULT_APK_URL = "https://drive.google.com/file/d/1tgDN_nZfXSWsqyCcBd-CY6ZtqECHah_O/view?usp=drivesdk";
export const FREE_PKG_GITHUB_URL = "https://drive.google.com/file/d/1dHMzcpacnq2b3wdt2_HUuxKADUyd8Bmg/view?usp=drivesdk";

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

export function getProductConfig(env) {
  const rawPrice = Number.parseInt(String(env?.PRODUCT_PRICE_CENTS || ""), 10);
  const priceCents = Number.isFinite(rawPrice) && rawPrice >= 100 ? rawPrice : DEFAULT_PRICE_CENTS;
  const workerUrl = sanitizeHttpsUrl(env?.GTSTORE_WORKER_URL, DEFAULT_WORKER_URL);
  const apkDownloadUrl = sanitizeHttpsUrl(env?.APK_DOWNLOAD_URL, DEFAULT_APK_URL);
  const supportWhatsapp = String(env?.SUPPORT_WHATSAPP || "").replace(/\D/g, "").slice(0, 15);
  const publicBaseUrl = sanitizeHttpsUrl(env?.PUBLIC_BASE_URL, "");
  const freePkgUrl = sanitizeHttpsUrl(env?.FREE_PKG_URL, FREE_PKG_GITHUB_URL);

  return {
    itemId: "gtstore_cliente_apk",
    planName: "GTStore Cliente APK — Vitalício",
    priceCents,
    priceFormatted: formatBrlFromCents(priceCents),
    workerUrl,
    apkDownloadUrl,
    supportWhatsapp,
    publicBaseUrl,
    freePkgUrl
  };
}

export function formatBrlFromCents(cents) {
  return (cents / 100).toLocaleString("pt-BR", {
    style: "currency",
    currency: "BRL"
  });
}

export function normalizeCustomerName(raw) {
  return String(raw || "")
    .replace(/[\u0000-\u001F\u007F<>]/g, " ")
    .replace(/\s+/g, " ")
    .trim()
    .slice(0, 80);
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
    throw new Error("INFINITEPAY_HANDLE não configurado nas variáveis do Cloudflare Pages.");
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
    throw new Error("GTSTORE_ADMIN_KEY não configurada nas variáveis do Cloudflare Pages.");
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
  return String(obj.key || obj.licenseKey || obj.id || "").trim();
}

async function findExistingLicenseByOrderId(workerUrl, headers, orderNsu) {
  try {
    const resp = await fetch(`${workerUrl}/admin/licenses`, {
      method: "GET",
      headers
    });
    if (!resp.ok) return "";
    const payload = await resp.json();
    const list = Array.isArray(payload)
      ? payload
      : Array.isArray(payload?.licenses)
        ? payload.licenses
        : Array.isArray(payload?.items)
          ? payload.items
          : Array.isArray(payload?.data)
            ? payload.data
            : [];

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

  // Proteção contra concorrência entre webhook e retorno: reaproveita chave se já existir para este order_nsu
  const existingKey = await findExistingLicenseByOrderId(cfg.workerUrl, headers, pedido.orderNsu);
  if (existingKey) {
    return {
      licenseKey: existingKey,
      orderId: pedido.orderNsu,
      plan: "Vitalício",
      support24h: true,
      apkDownloadUrl: cfg.apkDownloadUrl,
      supportWhatsapp: cfg.supportWhatsapp,
      receiptUrl: receiptUrl || "",
      issuedAt: Date.now()
    };
  }

  const noteParts = [
    "Compra Loja Pix InfinitePay",
    "Plano Vitalicio R$ 49,90",
    pedido.customerName,
    pedido.whatsapp ? `WA: ${pedido.whatsapp}` : "",
    transactionNsu ? `NSU: ${transactionNsu}` : ""
  ].filter(Boolean);

  const createPayload = {
    customerName: pedido.customerName,
    whatsapp: pedido.whatsapp,
    orderId: pedido.orderNsu,
    note: noteParts.join(" | "),
    active: true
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
  const licenseKey = extractLicenseKeyFromObject(target);
  if (!licenseKey) {
    throw new Error("Worker GTSTORE não retornou a chave de licença criada.");
  }

  return {
    licenseKey,
    orderId: pedido.orderNsu,
    plan: "Vitalício",
    support24h: true,
    apkDownloadUrl: cfg.apkDownloadUrl,
    supportWhatsapp: cfg.supportWhatsapp,
    receiptUrl: receiptUrl || "",
    issuedAt: Date.now()
  };
}
