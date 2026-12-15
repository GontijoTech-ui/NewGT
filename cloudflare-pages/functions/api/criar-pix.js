import {
  createInfinitePayLink,
  getProductConfig,
  jsonResponse,
  normalizeCustomerName,
  normalizeWhatsapp,
  resolvePublicOrigin
} from "../lib/gtstore.js";

export async function onRequestPost({ request, env }) {
  try {
    if (!env?.PIX_KV) {
      return jsonResponse(
        { error: "Armazenamento PIX_KV não vinculado no Cloudflare Pages." },
        500
      );
    }

    let body = null;
    try {
      body = await request.json();
    } catch {
      return jsonResponse({ error: "Corpo JSON inválido." }, 400);
    }

    const cfg = getProductConfig(env);
    const requestedItem = String(body?.itemId || cfg.itemId).trim();
    if (requestedItem !== cfg.itemId) {
      return jsonResponse({ error: "Produto inválido." }, 400);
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

    const orderNsu = crypto.randomUUID();
    const origin = resolvePublicOrigin(request, env);
    const redirectUrl = `${origin}/retorno.html?order_nsu=${encodeURIComponent(orderNsu)}`;
    const webhookUrl = `${origin}/api/webhook`;

    const checkoutUrl = await createInfinitePayLink(env, {
      orderNsu,
      amountCents: cfg.priceCents,
      redirectUrl,
      webhookUrl,
      description: `GTStore Cliente APK - Licenca Vitalicia (${customerName})`
    });

    const pedido = {
      orderNsu,
      status: "PENDENTE",
      itemId: cfg.itemId,
      amountCents: cfg.priceCents,
      customerName,
      whatsapp,
      checkoutUrl,
      createdAt: Date.now()
    };

    await env.PIX_KV.put(orderNsu, JSON.stringify(pedido), {
      expirationTtl: 7200
    });

    return jsonResponse({
      orderNsu,
      checkoutUrl,
      amountCents: cfg.priceCents,
      priceFormatted: cfg.priceFormatted
    });
  } catch (error) {
    return jsonResponse(
      { error: error?.message || "Erro interno ao iniciar pagamento Pix." },
      500
    );
  }
}
