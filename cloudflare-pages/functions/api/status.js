import {
  getProductConfig,
  isValidOrderNsu,
  jsonResponse,
  provisionGtStoreLicense,
  upsertCustomerAccountFromPurchase,
  verifyInfinitePayPayment
} from "../lib/gtstore.js";

function enrichLiberacaoUrls(env, pedido, liberacao) {
  const cfg = getProductConfig(env);
  const prod = String(liberacao?.product || pedido?.product || "").toLowerCase();
  const isPs4 = prod === "ps4";
  return {
    ...liberacao,
    apkDownloadUrl: isPs4 ? "" : (liberacao?.apkDownloadUrl || cfg.apkDownloadUrl),
    pkgDownloadUrl: isPs4 ? (liberacao?.pkgDownloadUrl || cfg.pkgDownloadUrl) : "",
    downloadUrl: liberacao?.downloadUrl || (isPs4 ? cfg.pkgDownloadUrl : cfg.apkDownloadUrl)
  };
}

export async function onRequestGet({ request, env }) {
  try {
    if (!env?.PIX_KV) {
      return jsonResponse({ error: "PIX_KV não configurado." }, 500);
    }

    const url = new URL(request.url);
    const orderNsu = String(url.searchParams.get("id") || url.searchParams.get("order_nsu") || "").trim();
    if (!isValidOrderNsu(orderNsu)) {
      return jsonResponse({ status: "INVALIDO", error: "Identificador de pedido inválido." }, 400);
    }

    const pedido = await env.PIX_KV.get(orderNsu, "json");
    if (!pedido) {
      return jsonResponse({ status: "NAO_ENCONTRADO" }, 404);
    }

    if (pedido.status === "PAGO" && pedido.liberacao?.licenseKey) {
      const liberacao = enrichLiberacaoUrls(env, pedido, pedido.liberacao);
      return jsonResponse({
        status: "PAGO",
        orderNsu,
        itemId: pedido.itemId || liberacao.itemId,
        product: pedido.product || liberacao.product,
        planTitle: pedido.planTitle || liberacao.planTitle,
        customerName: pedido.customerName,
        amountCents: pedido.amountCents,
        liberacao
      });
    }

    // Contingência idempotente: caso o cliente retorne via redirect_url com transaction_nsu + slug
    // antes da entrega do webhook, valida diretamente na InfinitePay após breve janela de graça.
    const txNsu = String(url.searchParams.get("transaction_nsu") || "").trim();
    const slug = String(url.searchParams.get("slug") || url.searchParams.get("invoice_slug") || "").trim();
    const elapsedMs = Date.now() - Number(pedido.createdAt || 0);

    if (txNsu && slug && elapsedMs >= 2500) {
      const check = await verifyInfinitePayPayment(env, {
        orderNsu,
        transactionNsu: txNsu,
        slug
      });

      const expectedAmount = Number(pedido.amountCents || pedido.priceCents || 0);
      const amountValid = !check.paidAmount || !expectedAmount || check.paidAmount >= expectedAmount;

      if (check.ok && check.paid && amountValid) {
        const liberacao = await provisionGtStoreLicense(env, pedido, {
          transactionNsu: txNsu
        });

        const updatedOrder = {
          ...pedido,
          status: "PAGO",
          transactionNsu: txNsu,
          slug,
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

        return jsonResponse({
          status: "PAGO",
          orderNsu,
          itemId: pedido.itemId || liberacao.itemId,
          product: pedido.product || liberacao.product,
          planTitle: pedido.planTitle || liberacao.planTitle,
          customerName: pedido.customerName,
          amountCents: pedido.amountCents,
          liberacao
        });
      }
    }

    return jsonResponse({
      status: "PENDENTE",
      orderNsu,
      itemId: pedido.itemId,
      product: pedido.product,
      planTitle: pedido.planTitle,
      customerName: pedido.customerName,
      amountCents: pedido.amountCents,
      createdAt: pedido.createdAt
    });
  } catch (error) {
    return jsonResponse(
      { error: error?.message || "Erro ao consultar status do pedido." },
      500
    );
  }
}
