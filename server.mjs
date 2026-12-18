import http from "node:http";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import worker from "./cloudflare-pages/worker.js";

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const PUBLIC_DIR = path.join(__dirname, "cloudflare-pages", "public");
const WRANGLER_PATH = path.join(__dirname, "cloudflare-pages", "wrangler.toml");

const MIME_TYPES = {
  ".html": "text/html; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".js": "application/javascript; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".jpg": "image/jpeg",
  ".jpeg": "image/jpeg",
  ".webp": "image/webp",
  ".ico": "image/x-icon",
  ".txt": "text/plain; charset=utf-8"
};

function loadWranglerVars() {
  const vars = {};
  try {
    const content = fs.readFileSync(WRANGLER_PATH, "utf8");
    let inVars = false;
    for (const rawLine of content.split(/\r?\n/)) {
      const line = rawLine.trim();
      if (!line || line.startsWith("#")) continue;
      if (line.startsWith("[")) {
        inVars = line === "[vars]";
        continue;
      }
      if (!inVars) continue;
      const match = line.match(/^([A-Z0-9_]+)\s*=\s*"([^"]*)"$/);
      if (match) {
        vars[match[1]] = match[2];
      }
    }
  } catch {
    // Ignore missing wrangler.toml
  }
  return vars;
}

function createMemoryKv() {
  const store = new Map();
  return {
    async get(key, type) {
      const entry = store.get(key);
      if (!entry) return null;
      if (entry.expiresAt && Date.now() > entry.expiresAt) {
        store.delete(key);
        return null;
      }
      if (type === "json") {
        try {
          return JSON.parse(entry.value);
        } catch {
          return null;
        }
      }
      return entry.value;
    },
    async put(key, value, options) {
      const ttl = Number(options?.expirationTtl || 0);
      const expiresAt = ttl > 0 ? Date.now() + ttl * 1000 : 0;
      store.set(key, { value: String(value), expiresAt });
    },
    async delete(key) {
      store.delete(key);
    }
  };
}

const memoryKv = createMemoryKv();

function buildEnv() {
  return {
    ...loadWranglerVars(),
    ...process.env,
    PIX_KV: memoryKv
  };
}

function resolveStaticPath(pathname) {
  let cleanPath = decodeURIComponent(pathname.split("?")[0]);
  if (cleanPath === "/" || cleanPath === "") {
    cleanPath = "/index.html";
  }
  const resolved = path.resolve(PUBLIC_DIR, `.${cleanPath}`);
  if (resolved !== PUBLIC_DIR && !resolved.startsWith(PUBLIC_DIR + path.sep)) {
    return null;
  }
  if (fs.existsSync(resolved) && fs.statSync(resolved).isFile()) {
    return resolved;
  }
  if (!path.extname(resolved) && fs.existsSync(`${resolved}.html`)) {
    return `${resolved}.html`;
  }
  return null;
}

function readRequestBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on("data", (chunk) => chunks.push(chunk));
    req.on("end", () => resolve(Buffer.concat(chunks)));
    req.on("error", reject);
  });
}

const server = http.createServer(async (req, res) => {
  try {
    const host = req.headers.host || "localhost:3000";
    const fullUrl = new URL(req.url || "/", `http://${host}`);

    if (fullUrl.pathname === "/prompt-video-gtstore.txt") {
      const promptPath = path.join(__dirname, "prompt-video-gtstore.txt");
      if (fs.existsSync(promptPath)) {
        res.statusCode = 200;
        res.setHeader("Content-Type", "text/plain; charset=utf-8");
        res.setHeader("Content-Disposition", 'attachment; filename="prompt-video-gtstore.txt"');
        res.setHeader("Cache-Control", "no-store");
        fs.createReadStream(promptPath).pipe(res);
        return;
      }
    }

    if (fullUrl.pathname.startsWith("/api/")) {
      const method = (req.method || "GET").toUpperCase();
      const body = method === "GET" || method === "HEAD" ? undefined : await readRequestBody(req);
      const headers = new Headers();
      for (const [k, v] of Object.entries(req.headers)) {
        if (typeof v === "string") headers.set(k, v);
        else if (Array.isArray(v)) headers.set(k, v.join(", "));
      }
      const webReq = new Request(fullUrl.toString(), {
        method,
        headers,
        body: body && body.length > 0 ? body : undefined
      });
      const webRes = await worker.fetch(webReq, buildEnv(), { waitUntil() {} });
      res.statusCode = webRes.status;
      webRes.headers.forEach((value, key) => {
        res.setHeader(key, value);
      });
      const buf = Buffer.from(await webRes.arrayBuffer());
      res.end(buf);
      return;
    }

    const filePath = resolveStaticPath(fullUrl.pathname);
    if (!filePath) {
      res.statusCode = 404;
      res.setHeader("Content-Type", "text/plain; charset=utf-8");
      res.end("Not Found");
      return;
    }

    const ext = path.extname(filePath).toLowerCase();
    res.statusCode = 200;
    res.setHeader("Content-Type", MIME_TYPES[ext] || "application/octet-stream");
    res.setHeader("Cache-Control", "no-store");
    fs.createReadStream(filePath).pipe(res);
  } catch (err) {
    res.statusCode = 500;
    res.setHeader("Content-Type", "application/json; charset=utf-8");
    res.end(JSON.stringify({ error: err?.message || "Erro interno no servidor local." }));
  }
});

const PORT = Number(process.env.PORT || 3000);
server.listen(PORT, "0.0.0.0", () => {
  console.log(`GTSTORE dev server listening on http://0.0.0.0:${PORT}`);
});
