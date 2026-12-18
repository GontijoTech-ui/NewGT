import { onRequestGet as handleConfigGet } from "./functions/api/config.js";
import { onRequestGet as handleCatalogoGet } from "./functions/api/catalogo.js";
import { onRequestPost as handleCriarPixPost } from "./functions/api/criar-pix.js";
import { onRequestPost as handleWebhookPost } from "./functions/api/webhook.js";
import { onRequestGet as handleStatusGet } from "./functions/api/status.js";
import { onRequestPost as handleUsuarioLoginPost } from "./functions/api/usuario/login.js";
import { onRequestGet as handleUsuarioChavesGet } from "./functions/api/usuario/chaves.js";
import { jsonResponse } from "./functions/lib/gtstore.js";

export default {
  async fetch(request, env, ctx) {
    const url = new URL(request.url);
    const path = url.pathname;
    const method = request.method.toUpperCase();

    if (path === "/api/config") {
      if (method !== "GET") {
        return jsonResponse({ error: "Method Not Allowed" }, 405);
      }
      return handleConfigGet({ request, env, ctx });
    }

    if (path === "/api/catalogo") {
      if (method !== "GET") {
        return jsonResponse({ error: "Method Not Allowed" }, 405);
      }
      return handleCatalogoGet({ request, env, ctx });
    }

    if (path === "/api/criar-pix") {
      if (method !== "POST") {
        return jsonResponse({ error: "Method Not Allowed" }, 405);
      }
      return handleCriarPixPost({ request, env, ctx });
    }

    if (path === "/api/webhook") {
      if (method !== "POST") {
        return jsonResponse({ error: "Method Not Allowed" }, 405);
      }
      return handleWebhookPost({ request, env, ctx });
    }

    if (path === "/api/status") {
      if (method !== "GET") {
        return jsonResponse({ error: "Method Not Allowed" }, 405);
      }
      return handleStatusGet({ request, env, ctx });
    }

    if (path === "/api/usuario/login") {
      if (method !== "POST") {
        return jsonResponse({ error: "Method Not Allowed" }, 405);
      }
      return handleUsuarioLoginPost({ request, env, ctx });
    }

    if (path === "/api/usuario/chaves") {
      if (method !== "GET") {
        return jsonResponse({ error: "Method Not Allowed" }, 405);
      }
      return handleUsuarioChavesGet({ request, env, ctx });
    }

    if (path.startsWith("/api/")) {
      return jsonResponse({ error: "Endpoint não encontrado." }, 404);
    }

    if (env?.ASSETS) {
      return env.ASSETS.fetch(request);
    }

    return new Response("Not Found", { status: 404 });
  }
};
