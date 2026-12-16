(() => {
  const STORAGE_ORDER_KEY = "gtstore_last_order_nsu";
  const POLL_INTERVAL_MS = 3000;
  const MAX_POLL_MS = 15 * 60 * 1000;

  const DEFAULT_PRODUCTS = {
    gtstore_ps4_pkg: {
      itemId: "gtstore_ps4_pkg",
      product: "ps4",
      prefix: "PS4",
      title: "PKG PS4 — Licença Vitalícia",
      priceCents: 1999,
      priceFormatted: "R$ 19,99",
      description: "Exclusiva para 1 console PS4 — desbloqueia toda a biblioteca de jogos, updates e DLCs sem limite de downloads."
    },
    gtstore_cliente_apk: {
      itemId: "gtstore_cliente_apk",
      product: "android",
      prefix: "GT",
      title: "APK Android — Licença Vitalícia",
      priceCents: 4999,
      priceFormatted: "R$ 49,99",
      description: "Exclusiva para 1 aparelho Android — catálogo completo e envio direto para o PS4 na rede local."
    }
  };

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

  function mergeProducts(publicCfg) {
    const serverProducts = publicCfg?.products || {};
    return {
      gtstore_ps4_pkg: {
        ...DEFAULT_PRODUCTS.gtstore_ps4_pkg,
        ...(serverProducts.gtstore_ps4_pkg || {})
      },
      gtstore_cliente_apk: {
        ...DEFAULT_PRODUCTS.gtstore_cliente_apk,
        ...(serverProducts.gtstore_cliente_apk || {})
      }
    };
  }

  function applyPublicConfigToDom(publicCfg, products) {
    Object.values(products).forEach((prod) => {
      document.querySelectorAll(`[data-price-item="${prod.itemId}"]`).forEach((el) => {
        if (prod.priceFormatted) el.textContent = prod.priceFormatted;
      });
    });

    const navSupportLink = document.getElementById("nav-support-link");
    if (navSupportLink && publicCfg?.supportWhatsapp) {
      const waUrl = buildSupportWhatsappUrl(
        publicCfg.supportWhatsapp,
        "Olá! Preciso de ajuda com a GtStore."
      );
      if (isSafeHttpsUrl(waUrl)) {
        navSupportLink.href = waUrl;
        navSupportLink.target = "_blank";
        navSupportLink.rel = "noopener noreferrer";
        navSupportLink.classList.remove("hidden");
      }
    }
  }

  // ========================================================
  // PÁGINA PRINCIPAL (INDEX.HTML)
  // ========================================================
  function initLandingPage(products) {
    const form = document.getElementById("checkout-form");
    if (!form) return;

    const heroCtaBtn = document.getElementById("btn-hero-cta");
    const plansSection = document.getElementById("etapa-planos");
    const cardPs4 = document.getElementById("card-plan-ps4");
    const cardAndroid = document.getElementById("card-plan-android");
    const selectedItemInput = document.getElementById("selected-item-id");

    const summaryBadge = document.getElementById("summary-product-badge");
    const summaryTitle = document.getElementById("summary-plan-title");
    const summaryDesc = document.getElementById("summary-plan-desc");
    const summaryScope = document.getElementById("summary-device-scope");
    const summaryPrefix = document.getElementById("summary-prefix");
    const summaryPrice = document.getElementById("summary-price");

    const nameInput = document.getElementById("customer-name");
    const whatsappInput = document.getElementById("customer-whatsapp");
    const emailInput = document.getElementById("customer-email");
    const submitBtn = document.getElementById("btn-gerar-pix");
    const errorBox = document.getElementById("checkout-error");
    const redirectBox = document.getElementById("checkout-redirect-box");
    const manualLink = document.getElementById("checkout-manual-link");
    const statusLink = document.getElementById("checkout-status-link");

    const resumeBanner = document.getElementById("resume-order-banner");
    const resumeOrderId = document.getElementById("resume-order-id");
    const resumeOrderLink = document.getElementById("resume-order-link");
    const clearSavedOrderBtn = document.getElementById("btn-clear-saved-order");

    let currentItemId = "gtstore_ps4_pkg";

    function updatePayButtonLabel(prod) {
      if (!submitBtn || submitBtn.disabled) return;
      submitBtn.textContent = `Pagar ${prod.priceFormatted} via Pix (InfinitePay)`;
    }

    function selectPlan(itemId, scrollToCheckout = false) {
      const prod = products[itemId] || products.gtstore_ps4_pkg;
      currentItemId = prod.itemId;
      if (selectedItemInput) selectedItemInput.value = prod.itemId;

      const isPs4 = prod.product === "ps4";

      if (cardPs4 && cardAndroid) {
        cardPs4.classList.toggle("selected-cobalt", isPs4);
        cardPs4.setAttribute("aria-pressed", isPs4 ? "true" : "false");
        cardAndroid.classList.toggle("selected-emerald", !isPs4);
        cardAndroid.setAttribute("aria-pressed", !isPs4 ? "true" : "false");

        const btnPs4 = cardPs4.querySelector(".select-plan-btn");
        const btnAndroid = cardAndroid.querySelector(".select-plan-btn");
        if (btnPs4) {
          btnPs4.className = isPs4 ? "btn btn-cobalt btn-full select-plan-btn" : "btn btn-outline btn-full select-plan-btn";
          btnPs4.textContent = isPs4 ? "Selecionado · PKG PS4" : "Selecionar PKG PS4";
        }
        if (btnAndroid) {
          btnAndroid.className = !isPs4 ? "btn btn-emerald btn-full select-plan-btn" : "btn btn-outline btn-full select-plan-btn";
          btnAndroid.textContent = !isPs4 ? "Selecionado · APK Android" : "Selecionar APK Android";
        }
      }

      if (summaryBadge) {
        summaryBadge.textContent = isPs4 ? "Opção A · PKG PS4" : "Opção B · APK Android";
        summaryBadge.className = isPs4 ? "pill pill-cobalt" : "pill pill-emerald";
      }
      if (summaryTitle) summaryTitle.textContent = prod.title;
      if (summaryDesc) summaryDesc.textContent = prod.description;
      if (summaryScope) summaryScope.textContent = isPs4 ? "Vitalícia (1 console PS4)" : "Vitalícia (1 aparelho Android)";
      if (summaryPrefix) summaryPrefix.textContent = `${prod.prefix}-`;
      if (summaryPrice) summaryPrice.textContent = prod.priceFormatted;

      updatePayButtonLabel(prod);

      if (scrollToCheckout) {
        document.getElementById("checkout")?.scrollIntoView({ behavior: "smooth", block: "start" });
      }
    }

    function openPlansStep(focusSection = true) {
      if (plansSection) {
        plansSection.classList.remove("hidden");
        if (focusSection) {
          plansSection.scrollIntoView({ behavior: "smooth", block: "start" });
        }
      }
    }

    const savedOrder = localStorage.getItem(STORAGE_ORDER_KEY);
    if (savedOrder && resumeBanner && resumeOrderId && resumeOrderLink) {
      resumeOrderId.textContent = savedOrder;
      resumeOrderLink.href = `/retorno.html?order_nsu=${encodeURIComponent(savedOrder)}`;
      resumeBanner.classList.remove("hidden");
      openPlansStep(false);
    }

    if (clearSavedOrderBtn && resumeBanner) {
      clearSavedOrderBtn.addEventListener("click", () => {
        localStorage.removeItem(STORAGE_ORDER_KEY);
        resumeBanner.classList.add("hidden");
      });
    }

    if (heroCtaBtn) {
      heroCtaBtn.addEventListener("click", () => {
        openPlansStep(true);
      });
    }

    [cardPs4, cardAndroid].forEach((card) => {
      if (!card) return;
      const itemId = card.getAttribute("data-item-id");
      card.addEventListener("click", (e) => {
        const clickedBtn = e.target?.closest(".select-plan-btn");
        selectPlan(itemId, Boolean(clickedBtn));
      });
      card.addEventListener("keydown", (e) => {
        if (e.key === "Enter" || e.key === " ") {
          e.preventDefault();
          selectPlan(itemId, false);
        }
      });
    });

    const urlParams = new URLSearchParams(window.location.search);
    const preselectedPlan = urlParams.get("plano");
    if (preselectedPlan === "android" || preselectedPlan === "gtstore_cliente_apk") {
      openPlansStep(false);
      selectPlan("gtstore_cliente_apk", false);
    } else if (preselectedPlan === "ps4" || preselectedPlan === "gtstore_ps4_pkg") {
      openPlansStep(false);
      selectPlan("gtstore_ps4_pkg", false);
    } else {
      selectPlan("gtstore_ps4_pkg", false);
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

      const prod = products[currentItemId] || products.gtstore_ps4_pkg;
      const customerName = String(nameInput?.value || "").trim();
      const rawWhatsapp = String(whatsappInput?.value || "").trim();
      const digits = rawWhatsapp.replace(/\D/g, "");
      const customerEmail = String(emailInput?.value || "").trim();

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

      if (customerEmail && !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(customerEmail)) {
        showFormError("Informe um e-mail válido ou deixe o campo em branco.");
        emailInput?.focus();
        return;
      }

      submitBtn.disabled = true;
      submitBtn.textContent = "Gerando cobrança Pix InfinitePay...";

      try {
        const resp = await fetch("/api/criar-pix", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            itemId: prod.itemId,
            customerName,
            whatsapp: digits,
            customerEmail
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
        updatePayButtonLabel(prod);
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
    const paidProductPill = document.getElementById("paid-product-pill");
    const paidSubtitleEl = document.getElementById("paid-subtitle");
    const paidCustomerEl = document.getElementById("paid-customer-name");
    const paidOrderIdEl = document.getElementById("paid-order-id");
    const paidPlanTitleEl = document.getElementById("paid-plan-title");
    const paidActionsRow = document.getElementById("paid-actions-row");
    const copyBtn = document.getElementById("btn-copy-key");
    const copyFeedbackEl = document.getElementById("copy-feedback");
    const downloadBtn = document.getElementById("btn-download-apk");
    const supportPaidBtn = document.getElementById("btn-support-paid");
    const activationInstructionEl = document.getElementById("activation-instruction-text");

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
          `Olá! Preciso de ajuda com meu pedido GtStore (${orderNsu || "sem ID"}).`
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
      const product = String(
        lib.product ||
        data?.product ||
        (licenseKey.toUpperCase().startsWith("GT-") ? "android" : "ps4")
      ).toLowerCase();
      const isPs4 = product === "ps4";

      licenseKeyEl.textContent = licenseKey || "GERADA";
      paidCustomerEl.textContent = data?.customerName || "Cliente GtStore";
      paidOrderIdEl.textContent = orderNsu;

      const defaultTitle = isPs4
        ? "PKG PS4 — Licença Vitalícia (R$ 19,99)"
        : "APK Android — Licença Vitalícia (R$ 49,99)";
      const priceText = lib.priceFormatted ? ` (${lib.priceFormatted})` : "";
      if (paidPlanTitleEl) {
        paidPlanTitleEl.textContent = lib.planTitle ? `${lib.planTitle}${priceText}` : defaultTitle;
      }

      if (paidProductPill) {
        paidProductPill.textContent = isPs4 ? "PKG PS4 · Vitalício" : "APK Android · Vitalício";
        paidProductPill.className = isPs4 ? "pill pill-cobalt" : "pill pill-emerald";
      }

      if (paidSubtitleEl) {
        paidSubtitleEl.textContent = isPs4
          ? "Copie sua chave abaixo e ative diretamente na GtStore do seu PS4."
          : "Copie sua chave abaixo, baixe o APK e ative no aplicativo GtStore Android.";
      }

      if (activationInstructionEl) {
        activationInstructionEl.textContent = isPs4
          ? "Abra a GtStore no seu PS4 -> Licença Vitalícia -> digite esta chave (ela ficará vinculada exclusivamente a este console)."
          : "Abra o app GtStore Android -> Ativar Licença -> cole esta chave.";
      }

      if (!isPs4 && isSafeHttpsUrl(lib.apkDownloadUrl)) {
        downloadBtn.href = lib.apkDownloadUrl;
        downloadBtn.classList.remove("hidden");
        paidActionsRow?.classList.remove("single-action");
      } else {
        downloadBtn.classList.add("hidden");
        paidActionsRow?.classList.add("single-action");
      }

      const supportDigits = lib.supportWhatsapp || publicCfg?.supportWhatsapp || "";
      if (supportDigits) {
        const waUrl = buildSupportWhatsappUrl(
          supportDigits,
          `Olá! Acabei de adquirir a licença vitalícia GtStore (${isPs4 ? "PKG PS4" : "APK Android"}). Pedido: ${orderNsu} | Chave: ${licenseKey}`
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
          "O pagamento ainda não foi confirmado dentro de 15 minutos. Se você já concluiu o Pix, clique em tentar novamente ou fale com o Suporte.",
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
            "Este pedido não foi localizado no armazenamento temporário. Se você realizou o Pix, entre em contato com o Suporte.",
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
    const products = mergeProducts(publicCfg);
    applyPublicConfigToDom(publicCfg, products);
    initLandingPage(products);
    initReturnPage(publicCfg);
  });
})();
