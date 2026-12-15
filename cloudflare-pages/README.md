# GTSTORE Web — `loja.gontijotech.com.br`

Portal oficial de divulgação da **GTStore PKG Gratuita** (`GtsPkg`) e venda com liberação automática do **GTStore Cliente APK (R$ 49,90 Vitalício + Suporte 24h)** via **InfinitePay Pix** no seu Worker `gtstore` com Static Assets.

## 1. Como configurar no painel do Worker `gtstore` (Cloudflare)

Se o painel mostrar *"Variables/Bindings cannot be added to a Worker that only has static assets"*, isso ocorre apenas enquanto ainda não foi feito o deploy com o script `worker.js`. Siga esta ordem:

1. Faça o **Push to GitHub** deste repositório pelo AI Studio.
2. Primeiro crie o KV Namespace:
   - No menu lateral esquerdo do Cloudflare -> **Storage & Databases** -> **KV** -> **Create a namespace** -> nome: `GTSTORE_PIX_KV`.
3. Volte em **Workers & Pages** -> **`gtstore`** -> **Settings** -> **Builds**:
   - Em **Git repository**, clique no botão **GitHub** e selecione este repositório.
   - Em **Root directory** (ou Path / Build configuration), informe: `cloudflare-pages`.
   - Deixe o **Build command** vazio (ou padrão `npx wrangler deploy`, conforme aparecer na tela de Workers Builds) e salve para disparar o **primeiro deploy**.
4. Assim que esse deploy terminar, a tela de **Settings** do `gtstore` passará a aceitar **Bindings** e **Runtime variables and secrets**:
   - Em **Settings -> Bindings**: clique em **Add** -> **KV Namespace** -> Variable name: `PIX_KV` -> selecione `GTSTORE_PIX_KV`.
   - Em **Settings -> Runtime variables and secrets**, adicione como **Secret**:
     - `INFINITEPAY_HANDLE`: sua InfiniteTag PJ (sem o símbolo `$`)
     - `INFINITEPAY_TOKEN`: sua API Key gerada em Configurações do Checkout na InfinitePay (`inchk_...`)
     - `GTSTORE_ADMIN_KEY`: a mesma `X-Admin-Key` secreta do Worker `api.gontijotech.com.br`
     - `SUPPORT_WHATSAPP`: seu WhatsApp só com números e DDI (ex.: `5531999999999`)
     - *(Opcionais, apenas se `/admin/*` do Worker `api.gontijotech.com.br` exigir)*: `CF_ACCESS_CLIENT_ID`, `CF_ACCESS_CLIENT_SECRET`, `ADMIN_TOTP_SECRET`

## 2. Rotas Disponíveis

- `GET /api/config`: retorna preço e metadados públicos da vitrine (sem segredos).
- `POST /api/criar-pix`: valida Nome e WhatsApp, fixa o valor no servidor (`4990` centavos) e cria link da InfinitePay com retorno para `/retorno.html` e webhook em `/api/webhook`.
- `POST /api/webhook`: recebe notificação da InfinitePay, realiza `payment_check`, valida valor e cria a licença automaticamente em `POST https://api.gontijotech.com.br/admin/licenses`.
- `GET /api/status?id=<order_nsu>`: retorna `PENDENTE` ou `PAGO` com a chave gerada para o cliente copiar e baixar o APK.
