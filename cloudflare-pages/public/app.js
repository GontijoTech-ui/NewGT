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
      description: "Direto no console, ideal para quem busca o menor preço."
    },
    gtstore_cliente_apk: {
      itemId: "gtstore_cliente_apk",
      product: "android",
      prefix: "GT",
      title: "APK Android — Licença Vitalícia",
      priceCents: 4999,
      priceFormatted: "R$ 49,99",
      description: "Envie jogos pelo celular e continue jogando no PS4."
    }
  };

  const MODAL_INFO = {
    suporte: {
      title: "WhatsApp Suporte",
      body: "Nosso atendimento funciona 7 dias por semana em horário comercial para dúvidas antes da compra, ativação de licença e suporte técnico.",
      showSupportCta: true,
      supportMessage: "Olá! Preciso de ajuda com a GTSTORE."
    },
    termos: {
      title: "Termos de Uso",
      body: "Cada licença vitalícia da GTSTORE oferece pagamento único, sem mensalidades, para o plano escolhido (PKG PS4 ou APK Android).\n\nA chave é pessoal, intransferível e fica vinculada ao primeiro dispositivo ativado. Para uso no PS4, o console precisa estar com o desbloqueio GoldHEN ativo.",
      showSupportCta: false
    },
    privacidade: {
      title: "Política de Privacidade",
      body: "Coletamos apenas os dados necessários para o pedido: nome, WhatsApp com DDD, e-mail (opcional) e a senha criada para a Área do Usuário (armazenada apenas com hash criptográfico, nunca em texto puro).\n\nEssas informações são usadas exclusivamente para emitir sua chave, liberar o acesso na aba Usuário e prestar suporte.",
      showSupportCta: false
    },
    reembolso: {
      title: "Política de Reembolso",
      body: "Solicitações de reembolso são analisadas e realizadas exclusivamente entrando em contato com o nosso suporte oficial pelo WhatsApp em horário comercial.\n\nPara agilizar o atendimento, informe o telefone utilizado na compra e o número do pedido.",
      showSupportCta: true,
      supportMessage: "Olá! Gostaria de falar com o suporte sobre reembolso de um pedido na GTSTORE."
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

    if (isSafeHttpsUrl(publicCfg?.pkgDownloadUrl)) {
      ["btn-trial-pkg-card", "btn-download-pkg-trial"].forEach((id) => {
        const el = document.getElementById(id);
        if (el) el.href = publicCfg.pkgDownloadUrl;
      });
    }

    const footerSupportLink = document.getElementById("footer-support-link");
    if (footerSupportLink && publicCfg?.supportWhatsapp) {
      const waUrl = buildSupportWhatsappUrl(
        publicCfg.supportWhatsapp,
        "Olá! Preciso de ajuda com a GTSTORE."
      );
      if (isSafeHttpsUrl(waUrl)) {
        footerSupportLink.href = waUrl;
        footerSupportLink.target = "_blank";
        footerSupportLink.rel = "noopener noreferrer";
        footerSupportLink.removeAttribute("data-modal");
      }
    }
  }

  // ========================================================
  // MODAL DE INFORMAÇÕES E FAQ
  // ========================================================
  function initFaqAndModals(publicCfg) {
    document.querySelectorAll(".faq-trigger").forEach((btn) => {
      btn.addEventListener("click", () => {
        const item = btn.closest(".faq-item");
        if (!item) return;
        const isOpen = item.getAttribute("data-open") === "true";
        const nextOpen = !isOpen;
        item.setAttribute("data-open", nextOpen ? "true" : "false");
        btn.setAttribute("aria-expanded", nextOpen ? "true" : "false");
      });
    });

    const modal = document.getElementById("info-modal");
    const modalTitle = document.getElementById("modal-title");
    const modalBody = document.getElementById("modal-body");
    const modalSupportCta = document.getElementById("modal-support-cta");
    const closeBtn = document.getElementById("modal-close-btn");
    const closeX = document.getElementById("modal-close-x");

    if (!modal || !modalTitle || !modalBody) return;

    function openModal(info) {
      modalTitle.textContent = info.title || "Aviso";
      modalBody.textContent = info.body || "";

      if (modalSupportCta) {
        const waUrl =
          info.showSupportCta && publicCfg?.supportWhatsapp
            ? buildSupportWhatsappUrl(
                publicCfg.supportWhatsapp,
                info.supportMessage || "Olá! Preciso de ajuda com a GTSTORE."
              )
            : "";

        if (isSafeHttpsUrl(waUrl)) {
          modalSupportCta.href = waUrl;
          modalSupportCta.classList.remove("hidden");
        } else {
          modalSupportCta.classList.add("hidden");
          modalSupportCta.href = "#";
        }
      }

      modal.classList.remove("hidden");
    }

    function closeModal() {
      modal.classList.add("hidden");
    }

    document.querySelectorAll("[data-modal]").forEach((el) => {
      el.addEventListener("click", (e) => {
        const modalKey = el.getAttribute("data-modal");
        if (!modalKey) return;
        const info = MODAL_INFO[modalKey];
        if (!info) return;
        e.preventDefault();
        openModal(info);
      });
    });

    closeBtn?.addEventListener("click", closeModal);
    closeX?.addEventListener("click", closeModal);
    modal.addEventListener("click", (e) => {
      if (e.target === modal) closeModal();
    });
    document.addEventListener("keydown", (e) => {
      if (e.key === "Escape" && !modal.classList.contains("hidden")) {
        closeModal();
      }
    });
  }

  // ========================================================
  // PÁGINA PRINCIPAL (INDEX.HTML)
  // ========================================================
  function initLandingPage(products) {
    const form = document.getElementById("checkout-form");
    if (!form) return;

    const heroCtaPlanos = document.getElementById("hero-cta-planos");
    const heroCtaCatalogo = document.getElementById("hero-cta-catalogo");
    const heroCtaFaq = document.getElementById("hero-cta-faq");
    const catalogCtaPlanos = document.getElementById("catalog-cta-planos");
    const cardPs4 = document.getElementById("card-plan-ps4");
    const cardAndroid = document.getElementById("card-plan-android");
    const btnSelectPkg = document.getElementById("btn-select-pkg");
    const btnSelectApk = document.getElementById("btn-select-apk");
    const selectedItemInput = document.getElementById("selected-item-id");

    const summaryTitle = document.getElementById("summary-plan-title");
    const summaryScope = document.getElementById("summary-device-scope");
    const summaryPrefix = document.getElementById("summary-prefix");
    const summaryPrice = document.getElementById("summary-price");

    const nameInput = document.getElementById("customer-name");
    const whatsappInput = document.getElementById("customer-whatsapp");
    const passwordInput = document.getElementById("customer-password");
    const confirmPasswordInput = document.getElementById("customer-password-confirm");
    const toggleCheckoutPassBtn = document.getElementById("btn-toggle-checkout-pass");
    const emailInput = document.getElementById("customer-email");
    const submitBtn = document.getElementById("btn-gerar-pix");
    const submitBtnLabel = document.getElementById("checkout-btn-label");
    const errorBox = document.getElementById("checkout-error");
    const redirectBox = document.getElementById("checkout-redirect-box");
    const manualLink = document.getElementById("checkout-manual-link");
    const statusLink = document.getElementById("checkout-status-link");

    let currentItemId = "gtstore_cliente_apk";

    function updatePayButtonLabel(prod) {
      if (!submitBtn || submitBtn.disabled) return;
      const label = `Pagar ${prod.priceFormatted} via Pix (InfinitePay)`;
      if (submitBtnLabel) {
        submitBtnLabel.textContent = label;
      } else {
        submitBtn.textContent = label;
      }
    }

    function selectPlan(itemId, scrollToCheckout = false) {
      const prod = products[itemId] || products.gtstore_cliente_apk;
      currentItemId = prod.itemId;
      if (selectedItemInput) selectedItemInput.value = prod.itemId;

      const isPs4 = prod.product === "ps4";

      if (cardPs4 && cardAndroid) {
        cardPs4.classList.toggle("plan-selected-pkg", isPs4);
        cardPs4.setAttribute("aria-pressed", isPs4 ? "true" : "false");

        cardAndroid.classList.toggle("plan-selected-apk", !isPs4);
        cardAndroid.setAttribute("aria-pressed", !isPs4 ? "true" : "false");
      }

      if (btnSelectPkg) {
        btnSelectPkg.className = isPs4
          ? "btn btn-cobalt btn-full plan-cta-btn select-plan-btn"
          : "btn btn-outline btn-full plan-cta-btn select-plan-btn";
        btnSelectPkg.textContent = isPs4 ? "Selecionado · PKG PS4" : "Escolher PKG PS4";
      }

      if (btnSelectApk) {
        btnSelectApk.className = !isPs4
          ? "btn btn-emerald btn-full plan-cta-btn select-plan-btn"
          : "btn btn-emerald-soft btn-full plan-cta-btn select-plan-btn";
        btnSelectApk.textContent = !isPs4 ? "Selecionado · APK Android" : "Escolher APK Android";
      }

      if (summaryTitle) summaryTitle.textContent = prod.title;
      if (summaryScope) {
        summaryScope.textContent = isPs4
          ? "Vitalícia · 1 console PS4"
          : "Vitalícia · 1 aparelho Android";
      }
      if (summaryPrefix) summaryPrefix.textContent = `${prod.prefix}-XXXX-XXXX-XXXX`;
      if (summaryPrice) summaryPrice.textContent = prod.priceFormatted;

      updatePayButtonLabel(prod);

      if (scrollToCheckout) {
        document.getElementById("checkout")?.scrollIntoView({ behavior: "smooth", block: "start" });
      }
    }

    if (heroCtaPlanos) {
      heroCtaPlanos.addEventListener("click", () => {
        document.getElementById("planos")?.scrollIntoView({ behavior: "smooth", block: "start" });
      });
    }

    if (heroCtaCatalogo) {
      heroCtaCatalogo.addEventListener("click", () => {
        document.getElementById("catalogo")?.scrollIntoView({ behavior: "smooth", block: "start" });
      });
    }

    if (catalogCtaPlanos) {
      catalogCtaPlanos.addEventListener("click", () => {
        document.getElementById("planos")?.scrollIntoView({ behavior: "smooth", block: "start" });
      });
    }

    if (heroCtaFaq) {
      heroCtaFaq.addEventListener("click", () => {
        const faqSection = document.getElementById("faq");
        if (!faqSection) return;
        const items = faqSection.querySelectorAll(".faq-item");
        if (items[1]) {
          items[1].setAttribute("data-open", "true");
          items[1].querySelector(".faq-trigger")?.setAttribute("aria-expanded", "true");
        }
        faqSection.scrollIntoView({ behavior: "smooth", block: "start" });
      });
    }

    [cardPs4, cardAndroid].forEach((card) => {
      if (!card) return;
      const itemId = card.getAttribute("data-item-id");
      card.addEventListener("click", (e) => {
        if (e.target?.closest("a")) return;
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
    if (preselectedPlan === "ps4" || preselectedPlan === "gtstore_ps4_pkg") {
      selectPlan("gtstore_ps4_pkg", false);
    } else {
      selectPlan("gtstore_cliente_apk", false);
    }

    if (whatsappInput) {
      whatsappInput.addEventListener("input", () => {
        whatsappInput.value = formatWhatsappInput(whatsappInput.value);
      });
    }

    if (toggleCheckoutPassBtn && passwordInput) {
      toggleCheckoutPassBtn.addEventListener("click", () => {
        const showing = passwordInput.type === "text";
        const nextType = showing ? "password" : "text";
        passwordInput.type = nextType;
        if (confirmPasswordInput) confirmPasswordInput.type = nextType;
        toggleCheckoutPassBtn.textContent = showing ? "Mostrar" : "Ocultar";
      });
    }

    function isPasswordSameAsPhone(password, phoneDigits) {
      const passDigits = String(password || "").replace(/\D/g, "");
      if (!passDigits || !phoneDigits) return false;
      const onlyPhoneChars = /^[0-9+\s().-]+$/.test(String(password || "").trim());
      if (!onlyPhoneChars) return false;
      const normalizedPhone =
        (phoneDigits.length === 10 || phoneDigits.length === 11) && !phoneDigits.startsWith("55")
          ? `55${phoneDigits}`
          : phoneDigits;
      const localPhone =
        normalizedPhone.startsWith("55") && normalizedPhone.length >= 12
          ? normalizedPhone.slice(2)
          : normalizedPhone;
      return (
        passDigits === phoneDigits ||
        passDigits === normalizedPhone ||
        passDigits === localPhone ||
        `55${passDigits}` === normalizedPhone
      );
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

      const prod = products[currentItemId] || products.gtstore_cliente_apk;
      const customerName = String(nameInput?.value || "").trim();
      const rawWhatsapp = String(whatsappInput?.value || "").trim();
      const digits = rawWhatsapp.replace(/\D/g, "");
      const password = String(passwordInput?.value ?? "");
      const confirmPassword = String(confirmPasswordInput?.value ?? "");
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

      if (password.length < 6) {
        showFormError("Crie uma senha com pelo menos 6 caracteres para acessar suas chaves.");
        passwordInput?.focus();
        return;
      }

      if (password.length > 128) {
        showFormError("A senha deve ter no máximo 128 caracteres.");
        passwordInput?.focus();
        return;
      }

      if (/^\s+$/.test(password)) {
        showFormError("A senha não pode conter apenas espaços.");
        passwordInput?.focus();
        return;
      }

      if (isPasswordSameAsPhone(password, digits)) {
        showFormError("Por segurança, a senha não pode ser igual ao seu número de telefone.");
        passwordInput?.focus();
        return;
      }

      if (password !== confirmPassword) {
        showFormError("As senhas não conferem. Digite a mesma senha nos dois campos.");
        confirmPasswordInput?.focus();
        return;
      }

      if (customerEmail && !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(customerEmail)) {
        showFormError("Informe um e-mail válido ou deixe o campo em branco.");
        emailInput?.focus();
        return;
      }

      submitBtn.disabled = true;
      if (submitBtnLabel) {
        submitBtnLabel.textContent = "Gerando cobrança Pix InfinitePay...";
      } else {
        submitBtn.textContent = "Gerando cobrança Pix InfinitePay...";
      }

      try {
        const resp = await fetch("/api/criar-pix", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({
            itemId: prod.itemId,
            customerName,
            whatsapp: digits,
            password,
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
      const product = String(
        lib.product ||
        data?.product ||
        (licenseKey.toUpperCase().startsWith("GT-") ? "android" : "ps4")
      ).toLowerCase();
      const isPs4 = product === "ps4";

      licenseKeyEl.textContent = licenseKey || "GERADA";
      paidCustomerEl.textContent = data?.customerName || "Cliente GTSTORE";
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
          ? "Copie sua chave abaixo e ative diretamente na GTSTORE do seu PS4."
          : "Copie sua chave abaixo, baixe o APK e ative no aplicativo GTSTORE Android.";
      }

      if (activationInstructionEl) {
        activationInstructionEl.textContent = isPs4
          ? "Abra a GTSTORE no seu PS4 -> Licença Vitalícia -> digite esta chave (ela ficará vinculada exclusivamente a este console)."
          : "Abra o app GTSTORE Android -> Ativar Licença -> cole esta chave.";
      }

      const targetDownloadUrl = isPs4
        ? (lib.pkgDownloadUrl || lib.downloadUrl || "")
        : (lib.apkDownloadUrl || lib.downloadUrl || "");

      if (isSafeHttpsUrl(targetDownloadUrl)) {
        downloadBtn.href = targetDownloadUrl;
        downloadBtn.textContent = isPs4 ? "Baixar PKG PS4" : "Baixar Cliente APK";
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
          `Olá! Acabei de adquirir a licença vitalícia GTSTORE (${isPs4 ? "PKG PS4" : "APK Android"}). Pedido: ${orderNsu} | Chave: ${licenseKey}`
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

  // ========================================================
  // ABA USUÁRIO (LOGIN POR TELEFONE + SENHA + CHAVES)
  // ========================================================
  function formatDisplayDate(ts) {
    const n = Number(ts || 0);
    if (!Number.isFinite(n) || n <= 0) return "";
    try {
      return new Date(n).toLocaleDateString("pt-BR", {
        day: "2-digit",
        month: "2-digit",
        year: "numeric"
      });
    } catch {
      return "";
    }
  }

  function formatDisplayPhone(digits) {
    const clean = String(digits || "").replace(/\D/g, "");
    if (clean.length === 13 && clean.startsWith("55")) {
      return `+55 (${clean.slice(2, 4)}) ${clean.slice(4, 9)}-${clean.slice(9)}`;
    }
    if (clean.length === 12 && clean.startsWith("55")) {
      return `+55 (${clean.slice(2, 4)}) ${clean.slice(4, 8)}-${clean.slice(8)}`;
    }
    return formatWhatsappInput(clean);
  }

  function initUserTab() {
    const brandHomeBtn = document.getElementById("brand-home-btn");
    const tabLojaBtn = document.getElementById("tab-btn-loja");
    const tabUsuarioBtn = document.getElementById("tab-btn-usuario");
    const viewLoja = document.getElementById("view-loja");
    const viewUsuario = document.getElementById("aba-usuario");
    if (!tabLojaBtn || !tabUsuarioBtn || !viewLoja || !viewUsuario) return;

    const loginPanel = document.getElementById("user-login-panel");
    const dashboardPanel = document.getElementById("user-dashboard-panel");
    const loginForm = document.getElementById("user-login-form");
    const phoneInput = document.getElementById("user-login-phone");
    const passInput = document.getElementById("user-login-password");
    const togglePassBtn = document.getElementById("btn-toggle-user-pass");
    const loginBtn = document.getElementById("btn-user-login");
    const loginErrorEl = document.getElementById("user-login-error");
    const backToStoreBtn = document.getElementById("back-to-store-btn");

    const welcomeNameEl = document.getElementById("user-welcome-name");
    const welcomePhoneEl = document.getElementById("user-welcome-phone");
    const refreshBtn = document.getElementById("btn-refresh-keys");
    const logoutBtn = document.getElementById("btn-user-logout");
    const feedbackEl = document.getElementById("user-dashboard-feedback");
    const dashErrorEl = document.getElementById("user-dashboard-error");
    const keysListEl = document.getElementById("user-keys-list");
    const keysEmptyEl = document.getElementById("user-keys-empty");
    const emptyGoStoreBtn = document.getElementById("btn-empty-go-store");

    // Token de sessão mantido exclusivamente em memória JS (nunca salvo em localStorage/sessionStorage)
    let userSessionToken = "";
    let feedbackTimer = null;

    function switchTab(tabName) {
      const isUser = tabName === "usuario";
      viewLoja.classList.toggle("hidden", isUser);
      viewUsuario.classList.toggle("hidden", !isUser);

      tabLojaBtn.classList.toggle("active", !isUser);
      tabLojaBtn.setAttribute("aria-selected", !isUser ? "true" : "false");
      tabUsuarioBtn.classList.toggle("active", isUser);
      tabUsuarioBtn.setAttribute("aria-selected", isUser ? "true" : "false");

      try {
        const nextUrl = new URL(window.location.href);
        if (isUser) {
          nextUrl.searchParams.set("aba", "usuario");
        } else {
          nextUrl.searchParams.delete("aba");
        }
        window.history.replaceState({}, "", nextUrl.toString());
      } catch {
        // ignora ambientes sem history API
      }

      if (isUser) {
        window.scrollTo({ top: 0, behavior: "smooth" });
      }
    }

    brandHomeBtn?.addEventListener("click", () => {
      switchTab("loja");
      window.scrollTo({ top: 0, behavior: "smooth" });
    });
    tabLojaBtn.addEventListener("click", () => switchTab("loja"));
    tabUsuarioBtn.addEventListener("click", () => switchTab("usuario"));
    backToStoreBtn?.addEventListener("click", () => {
      switchTab("loja");
      document.getElementById("planos")?.scrollIntoView({ behavior: "smooth", block: "start" });
    });
    emptyGoStoreBtn?.addEventListener("click", () => {
      switchTab("loja");
      document.getElementById("planos")?.scrollIntoView({ behavior: "smooth", block: "start" });
    });

    const initialParams = new URLSearchParams(window.location.search);
    if (
      initialParams.get("aba") === "usuario" ||
      window.location.hash === "#usuario" ||
      window.location.hash === "#aba-usuario"
    ) {
      switchTab("usuario");
    }

    if (phoneInput) {
      phoneInput.addEventListener("input", () => {
        phoneInput.value = formatWhatsappInput(phoneInput.value);
      });
    }

    if (togglePassBtn && passInput) {
      togglePassBtn.addEventListener("click", () => {
        const showing = passInput.type === "text";
        passInput.type = showing ? "password" : "text";
        togglePassBtn.textContent = showing ? "Mostrar" : "Ocultar";
      });
    }

    function showLoginError(msg) {
      if (!loginErrorEl) return;
      loginErrorEl.textContent = msg;
      loginErrorEl.classList.remove("hidden");
    }

    function clearLoginError() {
      if (!loginErrorEl) return;
      loginErrorEl.textContent = "";
      loginErrorEl.classList.add("hidden");
    }

    function showDashboardFeedback(msg) {
      if (!feedbackEl) return;
      feedbackEl.textContent = msg;
      feedbackEl.classList.remove("hidden");
      if (feedbackTimer) clearTimeout(feedbackTimer);
      feedbackTimer = setTimeout(() => {
        feedbackEl.classList.add("hidden");
      }, 3500);
    }

    function clearDashboardError() {
      if (!dashErrorEl) return;
      dashErrorEl.textContent = "";
      dashErrorEl.classList.add("hidden");
    }

    function showDashboardError(msg) {
      if (!dashErrorEl) return;
      dashErrorEl.textContent = msg;
      dashErrorEl.classList.remove("hidden");
    }

    function clearSessionToLogin() {
      userSessionToken = "";
      if (keysListEl) keysListEl.replaceChildren();
      keysEmptyEl?.classList.add("hidden");
      clearDashboardError();
      dashboardPanel?.classList.add("hidden");
      loginPanel?.classList.remove("hidden");
      if (passInput) passInput.value = "";
    }

    function renderLicenseCard(lic) {
      const isPs4 = lic.product === "ps4";

      const card = document.createElement("article");
      card.className = "user-key-card";

      const topGroup = document.createElement("div");
      topGroup.style.display = "grid";
      topGroup.style.gap = "12px";

      const header = document.createElement("div");
      header.className = "user-key-header";

      const prodPill = document.createElement("span");
      prodPill.className = isPs4 ? "pill pill-cobalt" : "pill pill-emerald";
      prodPill.textContent = isPs4 ? "PKG PS4 · Vitalício" : "APK Android · Vitalício";

      const statusPill = document.createElement("span");
      statusPill.className = lic.active ? "pill pill-emerald" : "pill pill-danger";
      statusPill.textContent = lic.statusLabel || (lic.active ? "Ativa" : "Revogada");

      header.append(prodPill, statusPill);

      const title = document.createElement("h3");
      title.className = "user-key-title";
      title.textContent = lic.planTitle || (isPs4 ? "PKG PS4 — Licença Vitalícia" : "APK Android — Licença Vitalícia");

      const codeBox = document.createElement("div");
      codeBox.className = "user-key-code-box";
      codeBox.textContent = lic.licenseKey;

      const meta = document.createElement("div");
      meta.className = "user-key-meta";
      if (lic.orderId) {
        const orderRow = document.createElement("div");
        orderRow.textContent = `Pedido: ${lic.orderId}`;
        meta.appendChild(orderRow);
      }
      const createdLabel = formatDisplayDate(lic.createdAt);
      if (createdLabel) {
        const dateRow = document.createElement("div");
        dateRow.textContent = `Emitida em: ${createdLabel}`;
        meta.appendChild(dateRow);
      }

      const instruction = document.createElement("p");
      instruction.className = "user-key-instruction";
      instruction.textContent = isPs4
        ? "No PS4: abra a GTSTORE -> Licença Vitalícia -> digite esta chave."
        : "No Android: instale o APK GTSTORE -> Ativar Licença -> cole esta chave.";

      topGroup.append(header, title, codeBox);
      if (meta.childNodes.length > 0) topGroup.appendChild(meta);
      topGroup.appendChild(instruction);

      const actions = document.createElement("div");
      actions.className = "action-row";

      const copyBtn = document.createElement("button");
      copyBtn.type = "button";
      copyBtn.className = "btn btn-emerald";
      copyBtn.textContent = "Copiar chave";
      copyBtn.addEventListener("click", async () => {
        try {
          await navigator.clipboard.writeText(lic.licenseKey);
          showDashboardFeedback(`Chave ${lic.licenseKey} copiada!`);
        } catch {
          showDashboardFeedback("Selecione o código no cartão e copie manualmente.");
        }
      });
      actions.appendChild(copyBtn);

      if (isSafeHttpsUrl(lic.downloadUrl)) {
        const dlLink = document.createElement("a");
        dlLink.href = lic.downloadUrl;
        dlLink.target = "_blank";
        dlLink.rel = "noopener noreferrer";
        dlLink.className = "btn btn-cobalt";
        dlLink.textContent = lic.downloadLabel || (isPs4 ? "Baixar PKG PS4" : "Baixar APK Android");
        actions.appendChild(dlLink);
      } else {
        actions.classList.add("single-action");
      }

      card.append(topGroup, actions);
      return card;
    }

    function renderDashboard(data) {
      const user = data?.user || {};
      const licenses = Array.isArray(data?.licenses) ? data.licenses : [];

      if (welcomeNameEl) {
        welcomeNameEl.textContent = user.customerName
          ? `Olá, ${user.customerName}`
          : "Suas licenças GTSTORE";
      }
      if (welcomePhoneEl) {
        welcomePhoneEl.textContent = user.phone
          ? `Telefone cadastrado: ${formatDisplayPhone(user.phone)} · ${licenses.length} licença(s)`
          : `${licenses.length} licença(s)`;
      }

      if (keysListEl) {
        keysListEl.replaceChildren();
        licenses.forEach((lic) => {
          keysListEl.appendChild(renderLicenseCard(lic));
        });
      }

      if (keysEmptyEl) {
        keysEmptyEl.classList.toggle("hidden", licenses.length > 0);
      }

      loginPanel?.classList.add("hidden");
      dashboardPanel?.classList.remove("hidden");
    }

    async function refreshKeys() {
      if (!userSessionToken) {
        clearSessionToLogin();
        return;
      }
      clearDashboardError();
      if (refreshBtn) {
        refreshBtn.disabled = true;
        refreshBtn.textContent = "Atualizando...";
      }
      try {
        const resp = await fetch("/api/usuario/chaves", {
          method: "GET",
          headers: {
            Accept: "application/json",
            Authorization: `Bearer ${userSessionToken}`
          },
          cache: "no-store"
        });
        const data = await resp.json().catch(() => ({}));
        if (resp.status === 401) {
          clearSessionToLogin();
          showLoginError(data?.error || "Sua sessão expirou. Faça login novamente.");
          return;
        }
        if (!resp.ok) {
          throw new Error(data?.error || `Falha ao carregar chaves (HTTP ${resp.status}).`);
        }
        renderDashboard(data);
        showDashboardFeedback("Lista de chaves atualizada!");
      } catch (err) {
        showDashboardError(err?.message || "Erro ao consultar suas chaves.");
      } finally {
        if (refreshBtn) {
          refreshBtn.disabled = false;
          refreshBtn.textContent = "Atualizar chaves";
        }
      }
    }

    refreshBtn?.addEventListener("click", refreshKeys);
    logoutBtn?.addEventListener("click", clearSessionToLogin);

    loginForm?.addEventListener("submit", async (event) => {
      event.preventDefault();
      clearLoginError();

      const rawPhone = String(phoneInput?.value || "").trim();
      const rawPassword = String(passInput?.value ?? "");
      const phoneDigits = rawPhone.replace(/\D/g, "");

      if (phoneDigits.length < 10 || phoneDigits.length > 15) {
        showLoginError("Informe um telefone válido com DDD no login.");
        phoneInput?.focus();
        return;
      }
      if (!rawPassword) {
        showLoginError("Digite a senha que você criou na hora da compra.");
        passInput?.focus();
        return;
      }

      if (loginBtn) {
        loginBtn.disabled = true;
        loginBtn.textContent = "Validando acesso...";
      }

      try {
        const resp = await fetch("/api/usuario/login", {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            Accept: "application/json"
          },
          body: JSON.stringify({
            telefone: rawPhone,
            senha: rawPassword
          })
        });
        const data = await resp.json().catch(() => ({}));
        if (!resp.ok || !data?.token) {
          throw new Error(data?.error || `Não foi possível entrar (HTTP ${resp.status}).`);
        }

        userSessionToken = data.token;
        if (passInput) passInput.value = "";
        renderDashboard(data);
      } catch (err) {
        showLoginError(err?.message || "Erro de comunicação ao tentar entrar.");
      } finally {
        if (loginBtn) {
          loginBtn.disabled = false;
          loginBtn.textContent = "Entrar e ver minhas chaves";
        }
      }
    });
  }

  // ========================================================
  // JANELA EMBUTIDA DO CATÁLOGO (TOTAL DE ITENS + GAME BASE)
  // ========================================================
  function normalizeSearchText(str) {
    return String(str || "")
      .normalize("NFD")
      .replace(/[\u0300-\u036f]/g, "")
      .toLowerCase()
      .trim();
  }

  function initCatalogWindow() {
    const totalEl = document.getElementById("catalog-total-items");
    const searchInput = document.getElementById("catalog-search-input");
    const clearBtn = document.getElementById("catalog-search-clear");
    const filterStatusEl = document.getElementById("catalog-filter-status");
    const loadingEl = document.getElementById("catalog-loading");
    const errorEl = document.getElementById("catalog-error");
    const errorTextEl = document.getElementById("catalog-error-text");
    const retryBtn = document.getElementById("btn-catalog-retry");
    const emptyEl = document.getElementById("catalog-empty");
    const listEl = document.getElementById("catalog-games-list");

    if (!totalEl || !listEl) return;

    let catalogGames = [];
    let isLoading = false;

    function showCatalogState(state) {
      loadingEl?.classList.toggle("hidden", state !== "loading");
      errorEl?.classList.toggle("hidden", state !== "error");
      emptyEl?.classList.toggle("hidden", state !== "empty");
      listEl.classList.toggle("hidden", state !== "list");
    }

    function renderGamesList(queryRaw = "") {
      const q = normalizeSearchText(queryRaw);
      clearBtn?.classList.toggle("hidden", !queryRaw.trim());

      const filtered = q
        ? catalogGames.filter((entry) => entry.norm.includes(q))
        : catalogGames;

      if (filtered.length === 0) {
        listEl.replaceChildren();
        showCatalogState("empty");
        if (filterStatusEl) {
          filterStatusEl.textContent = q
            ? `Nenhum jogo base encontrado para "${queryRaw.trim()}".`
            : "Nenhum jogo base listado no momento.";
        }
        return;
      }

      const frag = document.createDocumentFragment();
      for (const entry of filtered) {
        const li = document.createElement("li");
        li.className = "catalog-game-item";
        li.textContent = entry.name;
        frag.appendChild(li);
      }
      listEl.replaceChildren(frag);
      showCatalogState("list");

      if (filterStatusEl) {
        if (q) {
          filterStatusEl.textContent = `${filtered.length.toLocaleString("pt-BR")} jogo(s) base encontrado(s) para "${queryRaw.trim()}"`;
        } else {
          filterStatusEl.textContent = "Lista de jogos base em ordem alfabética (A–Z) · Role para explorar ou pesquise acima.";
        }
      }
    }

    async function loadCatalogSummary() {
      if (isLoading) return;
      isLoading = true;
      showCatalogState("loading");
      if (filterStatusEl) {
        filterStatusEl.textContent = "Carregando lista de jogos base...";
      }

      try {
        const resp = await fetch("/api/catalogo", {
          headers: { Accept: "application/json" }
        });
        const data = await resp.json().catch(() => null);
        if (!resp.ok || !data?.ok || !Array.isArray(data.games)) {
          throw new Error(data?.error || "Não foi possível carregar o catálogo agora.");
        }

        const totalItems = Math.max(0, Number(data.totalItems || 0) || 0);
        totalEl.textContent = totalItems.toLocaleString("pt-BR");

        catalogGames = data.games
          .map((raw) => String(raw || "").trim())
          .filter(Boolean)
          .map((name) => ({ name, norm: normalizeSearchText(name) }));

        renderGamesList(searchInput?.value || "");
      } catch (err) {
        totalEl.textContent = "—";
        if (errorTextEl) {
          errorTextEl.textContent =
            err?.message || "Não foi possível carregar o catálogo agora. Tente novamente em instantes.";
        }
        if (filterStatusEl) {
          filterStatusEl.textContent = "Catálogo temporariamente indisponível.";
        }
        showCatalogState("error");
      } finally {
        isLoading = false;
      }
    }

    searchInput?.addEventListener("input", () => {
      if (catalogGames.length > 0) {
        renderGamesList(searchInput.value);
      }
    });

    clearBtn?.addEventListener("click", () => {
      if (!searchInput) return;
      searchInput.value = "";
      renderGamesList("");
      searchInput.focus();
    });

    retryBtn?.addEventListener("click", loadCatalogSummary);

    loadCatalogSummary();
  }

  document.addEventListener("DOMContentLoaded", async () => {
    const publicCfg = await loadPublicConfig();
    const products = mergeProducts(publicCfg);
    applyPublicConfigToDom(publicCfg, products);
    initFaqAndModals(publicCfg);
    initLandingPage(products);
    initCatalogWindow();
    initUserTab();
    initReturnPage(publicCfg);
  });
})();
