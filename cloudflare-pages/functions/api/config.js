import { getProductConfig, jsonResponse } from "../lib/gtstore.js";

export async function onRequestGet({ env }) {
  const cfg = getProductConfig(env);
  return jsonResponse({
    itemId: cfg.itemId,
    planName: cfg.planName,
    priceCents: cfg.priceCents,
    priceFormatted: cfg.priceFormatted,
    support24h: true,
    supportWhatsapp: cfg.supportWhatsapp,
    freePkgUrl: cfg.freePkgUrl
  });
}
