import {
  createInfinitePayLink,
  createPasswordDigest,
  getProductById,
  jsonResponse,
  normalizeCustomerEmail,
  normalizeCustomerName,
  normalizeWhatsapp,
  resolvePublicOrigin,
  validateCustomerPassword
} from "../lib/gtstore.js";

export async function onRequestPost({ request, env }) {
  try {
    if (!env?.PIX_KV) {
      return jsonResponse(
        { error: "Armazenamento PIX_KV não vinculado no Cloudflare." },
        500
      );
    }

    let body = null;
    try {
      body = await request.json();
    } catch {
      return jsonResponse({ error: "Corpo JSON inválido." }, 400);
    }

    const requestedItemId = String(body?.itemId || "").trim();
    const prod = getProductById(env, requestedItemId);
    if (!prod) {
      return jsonResponse(
        { error: "Plano inválido. Escolha PKG PS4 (gtstore_ps4_pkg) ou APK Android (gtstore_cliente_apk)." },
        400
      );
    }

    const customerName = normalizeCustomerName(body?.customerName);
    if (customerName.length < 2) {
      return jsonResponse(
        { error: "Informe seu nome completo (mínimo 2 caracteres)." },
        400
      );
    }

    const whatsapp = normalizeWhatsapp(body?.whatsapp);
    if (!whatsapp) {
      return jsonResponse(
        { error: "Informe um número de WhatsApp válido com DDD." },
        400
      );
    }

    const rawPassword = typeof body?.password === "string"
      ? body.password
      : (typeof body?.senha === "string" ? body.senha : "");
    const passwordCheck = validateCustomerPassword(rawPassword, whatsapp);
    if (!passwordCheck.ok) {
      return jsonResponse({ error: passwordCheck.error }, 400);
    }

    const rawEmail = String(body?.customerEmail || body?.email || "").trim();
    const customerEmail = normalizeCustomerEmail(rawEmail);
    if (rawEmail && !customerEmail) {
      return jsonResponse(
        { error: "Informe um e-mail válido ou deixe o campo em branco." },
        400
      );
    }

    const passwordDigest = await createPasswordDigest(passwordCheck.password);

    const orderNsu = crypto.randomUUID();
    const origin = resolvePublicOrigin(request, env);
    const redirectUrl = `${origin}/retorno.html?order_nsu=${encodeURIComponent(orderNsu)}`;
    const webhookUrl = `${origin}/api/webhook`;

    const checkoutUrl = await createInfinitePayLink(env, {
      orderNsu,
      amountCents: prod.priceCents,
      redirectUrl,
      webhookUrl,
      description: `${prod.title} (${customerName})`
    });

    // A senha nunca é salva em texto puro; apenas o hash PBKDF2+salt fica vinculado ao pedido pendente
    // e só é promovido para a conta do cliente após a confirmação real do pagamento na InfinitePay.
    const pedido = {
      orderNsu,
      status: "PENDENTE",
      itemId: prod.itemId,
      product: prod.product,
      planTitle: prod.title,
      priceCents: prod.priceCents,
      amountCents: prod.priceCents,
      customerName,
      customerEmail,
      whatsapp,
      passwordSalt: passwordDigest.salt,
      passwordHash: passwordDigest.hash,
      checkoutUrl,
      createdAt: Date.now()
    };

    await env.PIX_KV.put(orderNsu, JSON.stringify(pedido), {
      expirationTtl: 7200
    });

    return jsonResponse({
      orderNsu,
      checkoutUrl,
      itemId: prod.itemId,
      product: prod.product,
      planTitle: prod.title,
      amountCents: prod.priceCents,
      priceFormatted: prod.priceFormatted
    });
  } catch (error) {
    return jsonResponse(
      { error: error?.message || "Erro interno ao iniciar pagamento Pix." },
      500
    );
  }
}
