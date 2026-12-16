# GTSTORE API Worker — `api.gontijotech.com.br`

Código do Cloudflare Worker da API separado em diretório próprio para deploy automático no push do GitHub.

## Como garantir que o deploy atualize `api.gontijotech.com.br`

1. Abra o painel do Cloudflare (**Workers & Pages**) e clique no Worker que possui o domínio `api.gontijotech.com.br`.
2. Confira o **nome exato** desse Worker (no topo do painel ou em **Settings -> General -> Name**).
   - Se o nome for diferente de `gtstore-api`, ajuste `name = "..."` em `cloudflare-api-worker/wrangler.toml` (caso contrário o deploy falha ou sobe em outro Worker sem o domínio `api.gontijotech.com.br`).
3. Em **Settings -> Builds -> Git repository**, conecte `GontijoTech-ui/NewGT` com:
   - **Path / Root directory**: `cloudflare-api-worker`
   - **Deploy command**: `npx wrangler deploy`
4. Em **Settings -> Variables and Secrets**, confira os secrets obrigatórios:
   - `FIREBASE_URL`
   - `FIREBASE_CLIENT_EMAIL`
   - `FIREBASE_PRIVATE_KEY`
   - `PS4_CLIENT_KEY`
   - `HMAC_SECRET`
   - `ADMIN_KEY`
   - *(Opcionais)*: `ADMIN_TOTP_SECRET`, `ADMIN_2FA`, `ANDROID_APK_SHA256`, `STRIP_CATALOG_URLS`
5. Após o deploy, abra `https://api.gontijotech.com.br/health` no navegador e confirme se aparece `"version": "ps4-license-v4"` e `"ps4_activate"`, `"ps4_refresh"` e `"ps4_trial_strict"` em `features`.

## Separação de trilhas no Worker único

- **Trilha Legada (`X-GtStore-Key` sem licença Bearer PS4):** restrita estritamente ao **Modo Teste** (catálogo leve de jogos base até 6 GiB, máximo de 5 downloads por `X-Device-Id`, bloqueio *fail-closed* sem `X-Device-Id` e bloqueio de pacotes fora do catálogo teste em `/pkg/:idx` e `/renew/:idx`).
- **Trilha PS4 Vitalícia (`/ps4/activate`, `/ps4/status`, `/ps4/refresh`):** ativa chaves `PS4-*` em `/licenses/{key}` vinculadas ao console (`deviceId`), retorna sessão Bearer HMAC e libera catálogo completo sem limite. Rejeita chaves `GT-*` do Android.
- **Trilha Android Vitalícia (`/android/activate`, `/android/session`, `/android/refresh`):** ativa chaves `GT-*` com assinatura ECDSA P-256 do Keystore do `GtStoreClient` e libera catálogo completo. Rejeita chaves `PS4-*`.

