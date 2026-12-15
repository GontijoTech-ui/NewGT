(() => {
  const STORAGE_ORDER_KEY = "gtstore_last_order_nsu";
  const POLL_INTERVAL_MS = 3000;
  const MAX_POLL_MS = 15 * 60 * 1000;

  function isSafeHttpsUrl(raw) {
    if (!raw || typeof raw !== "string") return false;
    try {
      const parsed = new URL(raw.trim());
      return parsed.protocol === "https:";
    } catch {
      return false;
    }
  }

  function formatWhatsappInput(value) {
    const digits = String(value || "").replace(/\D/g, "").slice(0, 13);
    if (digits.length <= 2) return digits;
    if (digits.length <= 7) return `(${digits.slice(0, 2)}) ${digits.slice(2)}`;
    if (digits.length <= 11) {
      return `(${digits.slice(0, 2)}) ${digits.slice(2, 7)}-${digits.slice(7)}`;
    }
    return `+${digits.slice(0, 2)} (${digits.slice(2, 4)}) ${digits.slice(4, 9)}-${digits.slice(9)}`;
  }

  function buildSupportWhatsappUrl(whatsappDigits, text) {
    const cleanDigits = String(whatsappDigits || "").replace(/\D/g, "");
    if (!cleanDigits) return "";
    const msg = encodeURIComponent(text);
    return `https://wa.me/${cleanDigits}?text=${msg}`;
  }

  async function loadPublicConfig() {
    try {
      const resp = await fetch("/api/config", { cache: "no-store" });
      if (!resp.ok) return null;
      return await resp.json();
    } catch {
      return null;
    }
  }

  function applyPublicConfigToDom(cfg) {
    if (!cfg) return;
    if (cfg.priceFormatted) {
      document.querySelectorAll("[data-price-display]").forEach((el) => {
        el.textContent = cfg.priceFormatted;
      });
      const payBtn = document.getElementById("btn-gerar-pix");
      if (payBtn && !payBtn.disabled) {
        payBtn.textContent = `Pagar ${cfg.priceFormatted} via Pix (InfinitePay)`;
      }
    }

    if (isSafeHttpsUrl(cfg.freePkgUrl)) {
      const freeBtn = document.getElementById("btn-free-pkg");
      if (freeBtn) freeBtn.href = cfg.freePkgUrl;
    }

    const supportLink = document.getElementById("footer-support-link");
    if (supportLink && cfg.supportWhatsapp) {
      const waUrl = buildSupportWhatsappUrl(
        cfg.supportWhatsapp,
        "Olá! Preciso de ajuda com o Suporte 24h da GTSTORE."
      );
      if (isSafeHttpsUrl(waUrl)) {
        supportLink.href = waUrl;
        supportLink.target = "_blank";
        supportLink.rel = "noopener noreferrer";
        supportLink.classList.remove("hidden");
      }
    }
  }

  // ========================================================
  // PÁGINA PRINCIPAL (INDEX.HTML)
  // ========================================================
  function initLandingPage(publicCfg) {
    const form = document.getElementById("checkout-form");
    if (!form) return;

    const nameInput = document.getElementById("customer-name");
    const whatsappInput = document.getElementById("customer-whatsapp");
    const submitBtn = document.getElementById("btn-gerar-pix");
    const errorBox = document.getElementById("checkout-error");
    const redirectBox = document.getElementById("checkout-redirect-box");
    const manualLink = document.getElementById("checkout-manual-link");
    const statusLink = document.getElementById("checkout-status-link");

    const resumeBanner = document.getElementById("resume-order-banner");
    const resumeOrderId = document.getElementById("resume-order-id");
    const resumeOrderLink = document.getElementById("resume-order-link");
    const clearSavedOrderBtn = document.getElementById("btn-clear-saved-order");

    const savedOrder = localStorage.getItem(STORAGE_ORDER_KEY);
    if (savedOrder && resumeBanner && resumeOrderId && resumeOrderLink) {
      resumeOrderId.textContent = savedOrder;
      resumeOrderLink.href = `/retorno.html?order_nsu=${encodeURIComponent(savedOrder)}`;
      resumeBanner.classList.remove("hidden");
    }

    if (clearSavedOrderBtn && resumeBanner) {
      clearSavedOrderBtn.addEventListener("click", () => {
        localStorage.removeItem(STORAGE_ORDER_KEY);
        resumeBanner.classList.add("hidden");
      });
    }

    if (whatsappInput) {
      whatsappInput.addEventListener("input", () => {
        whatsappInput.value = formatWhatsappInput(whatsappInput.value);
      });
    }

    function showFormError(msg) {
      if (!errorBox) return;
      errorBox.textContent = msg;
      errorBox.classList.remove("hidden");
    }

    function hideFormError() {
      if (!errorBox) return;
      errorBox.textContent = "";
      errorBox.classList.add("hidden");
    }

    form.addEventListener("submit", async (event) => {
      event.preventDefault();
      hideFormError();

      const customerName = String(nameInput?.value || "").trim();
      const rawWhatsapp = String(whatsappInput?.value || "").trim();
      const digits = rawWhatsapp.replace(/\D/g, "");

      if (customerName.length < 2) {
        showFormError("Digite seu nome completo para vincular à licença.");
        nameInput?.focus();
        return;
      }

      if (digits.length < 10 || digits.length > 15) {
        showFormError("Informe um WhatsApp válido com DDD (ex.: (31) 99999-9999).");
        whatsappInput?.focus();
        return;
      }

      const defaultBtnLabel = publicCfg?.priceFormatted
        ? `Pagar ${publicCfg.priceFormatted} via Pix (InfinitePay)`
        : "Pagar R$ 49,90 via Pix (InfinitePay)";

      submitBtn.disabled = true;
      submitBtn.textContent = "Gerando cobrança Pix InfinitePay...";

      try {
        const resp = await fetch("/api/criar-pix", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            itemId: "gtstore_cliente_apk",
            customerName,
            whatsapp: digits
          })
        });

        const data = await resp.json().catch(() => ({}));
        if (!resp.ok) {
          throw new Error(data?.error || `Erro ao iniciar pagamento (HTTP ${resp.status}).`);
        }

        if (!data?.orderNsu || !isSafeHttpsUrl(data?.checkoutUrl)) {
          throw new Error("Resposta inválida do servidor de pagamento.");
        }

        localStorage.setItem(STORAGE_ORDER_KEY, data.orderNsu);

        if (manualLink && statusLink && redirectBox) {
          manualLink.href = data.checkoutUrl;
          statusLink.href = `/retorno.html?order_nsu=${encodeURIComponent(data.orderNsu)}`;
          redirectBox.classList.remove("hidden");
        }

        window.location.assign(data.checkoutUrl);
      } catch (err) {
        showFormError(err?.message || "Falha de comunicação ao gerar o Pix.");
        submitBtn.disabled = false;
        submitBtn.textContent = defaultBtnLabel;
      }
    });
  }

  // ========================================================
  // PÁGINA DE RETORNO E LIBERAÇÃO (RETORNO.HTML)
  // ========================================================
  function initReturnPage(publicCfg) {
    const pendingBox = document.getElementById("state-pending");
    const paidBox = document.getElementById("state-paid");
    const errorBox = document.getElementById("state-error");
    if (!pendingBox || !paidBox || !errorBox) return;

    const params = new URLSearchParams(window.location.search);
    const orderNsu = (
      params.get("order_nsu") ||
      params.get("id") ||
      localStorage.getItem(STORAGE_ORDER_KEY) ||
      ""
    ).trim();
    const transactionNsu = (params.get("transaction_nsu") || "").trim();
    const slug = (params.get("slug") || params.get("invoice_slug") || "").trim();

    const pendingOrderIdEl = document.getElementById("pending-order-id");
    const pendingStatusEl = document.getElementById("pending-status-text");
    const checkNowBtn = document.getElementById("btn-check-now");

    const licenseKeyEl = document.getElementById("license-key-display");
    const paidCustomerEl = document.getElementById("paid-customer-name");
    const paidOrderIdEl = document.getElementById("paid-order-id");
    const copyBtn = document.getElementById("btn-copy-key");
    const copyFeedbackEl = document.getElementById("copy-feedback");
    const downloadBtn = document.getElementById("btn-download-apk");
    const supportPaidBtn = document.getElementById("btn-support-paid");

    const errorTitleEl = document.getElementById("error-title");
    const errorMsgEl = document.getElementById("error-message");
    const errorOrderIdEl = document.getElementById("error-order-id");
    const retryBtn = document.getElementById("btn-retry-poll");
    const supportErrorBtn = document.getElementById("btn-support-error");

    function showOnly(target) {
      pendingBox.classList.add("hidden");
      paidBox.classList.add("hidden");
      errorBox.classList.add("hidden");
      target.classList.remove("hidden");
    }

    function showErrorState(title, message, allowRetry) {
      errorTitleEl.textContent = title;
      errorMsgEl.textContent = message;
      errorOrderIdEl.textContent = orderNsu || "Não informado";
      if (allowRetry) {
        retryBtn.classList.remove("hidden");
      } else {
        retryBtn.classList.add("hidden");
      }
      if (publicCfg?.supportWhatsapp) {
        const waUrl = buildSupportWhatsappUrl(
          publicCfg.supportWhatsapp,
          `Olá! Preciso de ajuda com meu pedido GTSTORE (${orderNsu || "sem ID"}).`
        );
        if (isSafeHttpsUrl(waUrl)) {
          supportErrorBtn.href = waUrl;
          supportErrorBtn.classList.remove("hidden");
        }
      }
      showOnly(errorBox);
    }

    if (!orderNsu) {
      showErrorState(
        "Nenhum pedido informado",
        "Não encontramos um código de pedido na URL nem no navegador. Gere um novo pagamento na loja.",
        false
      );
      return;
    }

    localStorage.setItem(STORAGE_ORDER_KEY, orderNsu);
    pendingOrderIdEl.textContent = orderNsu;

    let pollTimer = null;
    let pollStartedAt = Date.now();
    let inFlight = false;

    function stopPolling() {
      if (pollTimer) {
        clearInterval(pollTimer);
        pollTimer = null;
      }
    }

    function renderPaidState(data) {
      stopPolling();
      const lib = data?.liberacao || {};
      const licenseKey = String(lib.licenseKey || "").trim();

      licenseKeyEl.textContent = licenseKey || "GERADA";
      paidCustomerEl.textContent = data?.customerName || "Cliente GTSTORE";
      paidOrderIdEl.textContent = orderNsu;

      if (isSafeHttpsUrl(lib.apkDownloadUrl)) {
        downloadBtn.href = lib.apkDownloadUrl;
        downloadBtn.classList.remove("hidden");
      } else {
        downloadBtn.classList.add("hidden");
      }

      const supportDigits = lib.supportWhatsapp || publicCfg?.supportWhatsapp || "";
      if (supportDigits) {
        const waUrl = buildSupportWhatsappUrl(
          supportDigits,
          `Olá Suporte 24h! Acabei de adquirir a licença vitalícia GTSTORE. Pedido: ${orderNsu} | Chave: ${licenseKey}`
        );
        if (isSafeHttpsUrl(waUrl)) {
          supportPaidBtn.href = waUrl;
          supportPaidBtn.classList.remove("hidden");
        }
      }

      copyBtn.onclick = async () => {
        if (!licenseKey) return;
        try {
          await navigator.clipboard.writeText(licenseKey);
          copyFeedbackEl.classList.remove("hidden");
          setTimeout(() => copyFeedbackEl.classList.add("hidden"), 3500);
        } catch {
          copyFeedbackEl.textContent = "Selecione o código acima e copie manualmente.";
          copyFeedbackEl.classList.remove("hidden");
        }
      };

      showOnly(paidBox);
    }

    async function checkStatusOnce() {
      if (inFlight) return;
      if (Date.now() - pollStartedAt > MAX_POLL_MS) {
        stopPolling();
        showErrorState(
          "Tempo limite de espera atingido",
          "O pagamento ainda não foi confirmado dentro de 15 minutos. Se você já concluiu o Pix, clique em tentar novamente ou fale com o Suporte 24h.",
          true
        );
        return;
      }

      inFlight = true;
      if (checkNowBtn) checkNowBtn.disabled = true;

      try {
        const query = new URLSearchParams({ id: orderNsu });
        if (transactionNsu) query.set("transaction_nsu", transactionNsu);
        if (slug) query.set("slug", slug);

        const resp = await fetch(`/api/status?${query.toString()}`, {
          cache: "no-store"
        });
        const data = await resp.json().catch(() => ({}));

        if (resp.status === 404 || data?.status === "NAO_ENCONTRADO") {
          stopPolling();
          localStorage.removeItem(STORAGE_ORDER_KEY);
          showErrorState(
            "Pedido não encontrado ou expirado",
            "Este pedido não foi localizado no armazenamento temporário. Se você realizou o Pix, entre em contato com o Suporte 24h.",
            false
          );
          return;
        }

        if (!resp.ok) {
          pendingStatusEl.textContent = data?.error || "Tentando novamente em instantes...";
          return;
        }

        if (data?.status === "PAGO" && data?.liberacao?.licenseKey) {
          renderPaidState(data);
          return;
        }

        pendingStatusEl.textContent = "Aguardando confirmação automática da InfinitePay...";
      } catch {
        pendingStatusEl.textContent = "Oscilação de conexão — verificando novamente...";
      } finally {
        inFlight = false;
        if (checkNowBtn) checkNowBtn.disabled = false;
      }
    }

    function startPolling() {
      stopPolling();
      pollStartedAt = Date.now();
      showOnly(pendingBox);
      checkStatusOnce();
      pollTimer = setInterval(checkStatusOnce, POLL_INTERVAL_MS);
    }

    checkNowBtn?.addEventListener("click", checkStatusOnce);
    retryBtn?.addEventListener("click", startPolling);

    startPolling();
  }

  document.addEventListener("DOMContentLoaded", async () => {
    const publicCfg = await loadPublicConfig();
    applyPublicConfigToDom(publicCfg);
    initLandingPage(publicCfg);
    initReturnPage(publicCfg);
  });
})();
