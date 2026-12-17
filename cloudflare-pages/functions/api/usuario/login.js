import {
  fetchCustomerLicensesByPhone,
  getUserKvKey,
  jsonResponse,
  normalizeWhatsapp,
  signUserSessionToken,
  verifyPasswordDigest
} from "../../lib/gtstore.js";

const RATE_LIMIT_WINDOW_SEC = 15 * 60; // 15 minutos
const MAX_FAILED_ATTEMPTS = 8;

async function isRateLimited(env, key) {
  if (!env?.PIX_KV || !key) return false;
  const raw = await env.PIX_KV.get(key).catch(() => null);
  const count = Number.parseInt(String(raw || "0"), 10);
  return Number.isFinite(count) && count >= MAX_FAILED_ATTEMPTS;
}

async function recordFailedAttempt(env, key) {
  if (!env?.PIX_KV || !key) return;
  const raw = await env.PIX_KV.get(key).catch(() => null);
  const next = (Number.parseInt(String(raw || "0"), 10) || 0) + 1;
  await env.PIX_KV.put(key, String(next), { expirationTtl: RATE_LIMIT_WINDOW_SEC }).catch(() => {});
}

async function clearFailedAttempts(env, key) {
  if (!env?.PIX_KV || !key) return;
  await env.PIX_KV.delete(key).catch(() => {});
}

export async function onRequestPost({ request, env }) {
  try {
    let body = null;
    try {
      body = await request.json();
    } catch {
      return jsonResponse({ error: "Corpo JSON inválido." }, 400);
    }

    const rawPhone = String(body?.telefone || body?.whatsapp || body?.phone || "").trim();
    const rawPassword = typeof body?.senha === "string"
      ? body.senha
      : (typeof body?.password === "string" ? body.password : "");

    const normalizedPhone = normalizeWhatsapp(rawPhone);
    if (!normalizedPhone || !rawPassword) {
      return jsonResponse(
        { error: "Informe seu telefone com DDD e a senha cadastrada na compra." },
        400
      );
    }

    const clientIp = String(request.headers.get("CF-Connecting-IP") || "unknown")
      .replace(/[^a-zA-Z0-9.:_-]/g, "")
      .slice(0, 64);
    const ipLimitKey = `rl:login_ip:${clientIp}`;
    const phoneLimitKey = `rl:login_phone:${normalizedPhone}`;

    if ((await isRateLimited(env, ipLimitKey)) || (await isRateLimited(env, phoneLimitKey))) {
      return jsonResponse(
        { error: "Muitas tentativas incorretas. Aguarde 15 minutos e tente novamente." },
        429
      );
    }

    const kvKey = getUserKvKey(normalizedPhone);
    const userRecord = env?.PIX_KV
      ? await env.PIX_KV.get(kvKey, "json").catch(() => null)
      : null;

    let authenticated = false;
    const customerName = userRecord?.customerName || "";

    if (userRecord && userRecord.passwordSalt && userRecord.passwordHash) {
      authenticated = await verifyPasswordDigest(
        rawPassword,
        userRecord.passwordSalt,
        userRecord.passwordHash
      );
    }

    if (!authenticated) {
      await Promise.all([
        recordFailedAttempt(env, ipLimitKey),
        recordFailedAttempt(env, phoneLimitKey)
      ]);
      return jsonResponse(
        { error: "Telefone ou senha incorretos, ou nenhuma conta ativa encontrada para este número." },
        401
      );
    }

    await clearFailedAttempts(env, phoneLimitKey);

    const fetchedData = await fetchCustomerLicensesByPhone(env, normalizedPhone);
    const finalName = fetchedData.customerName || customerName || "Cliente GtStore";
    const session = await signUserSessionToken(env, {
      phone: normalizedPhone,
      customerName: finalName
    });

    return jsonResponse({
      ok: true,
      token: session.token,
      expiresIn: session.expiresIn,
      expiresAt: session.expiresAt,
      user: {
        phone: normalizedPhone,
        customerName: finalName
      },
      licenses: fetchedData.licenses,
      apkDownloadUrl: fetchedData.apkDownloadUrl,
      pkgDownloadUrl: fetchedData.pkgDownloadUrl
    });
  } catch (error) {
    return jsonResponse(
      { error: error?.message || "Erro interno ao realizar login." },
      500
    );
  }
}
