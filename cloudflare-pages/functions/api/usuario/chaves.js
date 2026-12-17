import {
  fetchCustomerLicensesByPhone,
  jsonResponse,
  verifyUserSessionToken
} from "../../lib/gtstore.js";

export async function onRequestGet({ request, env }) {
  try {
    const authHeader = String(request.headers.get("Authorization") || "").trim();
    const token = authHeader.startsWith("Bearer ") ? authHeader.slice(7).trim() : "";
    if (!token) {
      return jsonResponse({ error: "Sessão ausente. Faça login com seu telefone." }, 401);
    }

    const session = await verifyUserSessionToken(env, token);
    if (!session || !session.sub) {
      return jsonResponse({ error: "Sessão expirada ou inválida. Faça login novamente." }, 401);
    }

    const fetched = await fetchCustomerLicensesByPhone(env, session.sub);
    return jsonResponse({
      ok: true,
      user: {
        phone: session.sub,
        customerName: fetched.customerName || session.name || "Cliente GtStore"
      },
      licenses: fetched.licenses,
      apkDownloadUrl: fetched.apkDownloadUrl,
      pkgDownloadUrl: fetched.pkgDownloadUrl
    });
  } catch (error) {
    return jsonResponse(
      { error: error?.message || "Erro ao consultar suas chaves." },
      500
    );
  }
}
