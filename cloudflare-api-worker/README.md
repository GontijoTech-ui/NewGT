# GTSTORE API Worker — `api.gontijotech.com.br`

Código do Cloudflare Worker da API separado em diretório próprio para permitir deploy automático a cada push no GitHub (assim como `cloudflare-pages/` para `loja.gontijotech.com.br`).

## Como ativar o deploy automático no push

1. Confira o nome exato do seu Worker da API no painel do Cloudflare (**Workers & Pages**) e, se for diferente de `gtstore-api`, ajuste a linha `name = "..."` em `cloudflare-api-worker/wrangler.toml`.
2. No painel do seu Worker da API (`api.gontijotech.com.br`):
   - Vá em **Settings -> Builds -> Git repository**, conecte este repositório GitHub (`GontijoTech-ui/NewGT`).
   - Em **Root directory**, informe: `cloudflare-api-worker`.
   - Em **Deploy command**, mantenha `npx wrangler deploy`.
3. Em **Settings -> Variables and Secrets**, garanta os secrets:
   - `FIREBASE_URL`
   - `FIREBASE_CLIENT_EMAIL`
   - `FIREBASE_PRIVATE_KEY`
   - `PS4_CLIENT_KEY`
   - `HMAC_SECRET`
   - `ADMIN_KEY`
   - *(Opcionais)*: `ADMIN_2FA`, `ANDROID_APK_SHA256`, `STRIP_CATALOG_URLS`
