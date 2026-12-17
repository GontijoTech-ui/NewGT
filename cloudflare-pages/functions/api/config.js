import { getProductConfig, jsonResponse } from "../lib/gtstore.js";

export async function onRequestGet({ env }) {
  const cfg = getProductConfig(env);
  return jsonResponse({
    products: cfg.products,
    pkgDownloadUrl: cfg.pkgDownloadUrl,
    supportSchedule: "Horário comercial, 7 dias por semana",
    supportWhatsapp: cfg.supportWhatsapp
  });
}
