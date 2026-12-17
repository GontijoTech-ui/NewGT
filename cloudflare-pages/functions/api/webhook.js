import {
  isValidOrderNsu,
  jsonResponse,
  provisionGtStoreLicense,
  sanitizeHttpsUrl,
  upsertCustomerAccountFromPurchase,
  verifyInfinitePayPayment
} from "../lib/gtstore.js";

export async function onRequestPost({ request, env }) {
  try {
    if (!env?.PIX_KV) {
      return jsonResponse({ error: "PIX_KV não configurado." }, 500);
    }

    let payload = null;
    try {
      payload = await request.json();
    } catch {
      return jsonResponse({ error: "Payload JSON inválido." }, 400);
    }

    const orderNsu = String(payload?.order_nsu || "").trim();
    const transactionNsu = String(payload?.transaction_nsu || "").trim();
    const slug = String(payload?.invoice_slug || payload?.slug || "").trim();
    const receiptUrl = sanitizeHttpsUrl(payload?.receipt_url, "");

    if (!isValidOrderNsu(orderNsu) || !transactionNsu || !slug) {
      return jsonResponse(
        { error: "Campos obrigatórios ausentes (order_nsu, transaction_nsu, invoice_slug)." },
        400
      );
    }

    const pedido = await env.PIX_KV.get(orderNsu, "json");
    if (!pedido) {
      return jsonResponse({ error: "Pedido não encontrado." }, 404);
    }

    if (pedido.status === "PAGO" && pedido.liberacao?.licenseKey) {
      await upsertCustomerAccountFromPurchase(env, pedido, pedido.liberacao).catch(() => {});
      return jsonResponse({ received: true, alreadyProcessed: true });
    }

    const check = await verifyInfinitePayPayment(env, {
      orderNsu,
      transactionNsu,
      slug
    });

    if (!check.ok || !check.paid) {
      return jsonResponse(
        { received: false, error: "Pagamento ainda não confirmado pela InfinitePay." },
        400
      );
    }

    const expectedAmount = Number(pedido.amountCents || 0);
    if (check.paidAmount > 0 && expectedAmount > 0 && check.paidAmount < expectedAmount) {
      return jsonResponse(
        { received: false, error: "Valor pago inferior ao valor do pedido." },
        400
      );
    }

    const liberacao = await provisionGtStoreLicense(env, pedido, {
      transactionNsu,
      receiptUrl
    });

    const updatedOrder = {
      ...pedido,
      status: "PAGO",
      transactionNsu,
      slug,
      receiptUrl,
      paidAmount: check.paidAmount || expectedAmount,
      paidAt: Date.now(),
      liberacao
    };

    await upsertCustomerAccountFromPurchase(env, updatedOrder, liberacao);
    delete updatedOrder.passwordSalt;
    delete updatedOrder.passwordHash;

    await env.PIX_KV.put(orderNsu, JSON.stringify(updatedOrder), {
      expirationTtl: 86400
    });

    return jsonResponse({ received: true });
  } catch (error) {
    return jsonResponse(
      { error: error?.message || "Erro ao processar webhook InfinitePay." },
      500
    );
  }
}
