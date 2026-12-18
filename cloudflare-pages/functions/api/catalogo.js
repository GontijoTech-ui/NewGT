import { fetchCatalogSummaryFromWorker, jsonResponse } from "../lib/gtstore.js";

const CATALOG_KV_CACHE_KEY = "catalog_summary_cache_v1";
const CATALOG_KV_TTL_SEC = 300; // 5 minutos

function cachedJsonResponse(payload) {
  return new Response(JSON.stringify(payload), {
    status: 200,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "public, max-age=120, s-maxage=300",
      "X-Content-Type-Options": "nosniff"
    }
  });
}

export async function onRequestGet({ env }) {
  try {
    if (env?.PIX_KV) {
      const cached = await env.PIX_KV.get(CATALOG_KV_CACHE_KEY, "json").catch(() => null);
      if (
        cached &&
        typeof cached === "object" &&
        typeof cached.totalItems === "number" &&
        Array.isArray(cached.games)
      ) {
        return cachedJsonResponse({
          ok: true,
          totalItems: cached.totalItems,
          totalGames: cached.games.length,
          games: cached.games,
          updatedAt: Number(cached.updatedAt || 0) || Date.now()
        });
      }
    }

    const summary = await fetchCatalogSummaryFromWorker(env);

    if (env?.PIX_KV) {
      await env.PIX_KV.put(CATALOG_KV_CACHE_KEY, JSON.stringify(summary), {
        expirationTtl: CATALOG_KV_TTL_SEC
      }).catch(() => {});
    }

    return cachedJsonResponse({
      ok: true,
      ...summary
    });
  } catch {
    return jsonResponse(
      {
        ok: false,
        error: "Catálogo temporariamente indisponível. Tente novamente em instantes."
      },
      503
    );
  }
}
