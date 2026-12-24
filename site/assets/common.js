(function () {
  const themeKey = "kotandem-theme";
  const langKey = "kotandem-lang";

  // Light-first editorial default (like Pydantic / Starlight Docs)
  const savedTheme = localStorage.getItem(themeKey);
  const initialTheme = savedTheme === "dark" || savedTheme === "light" ? savedTheme : "light";
  document.documentElement.setAttribute("data-theme", initialTheme);

  // Language resolution: URL ?lang=en|zh > localStorage > default zh
  function resolveInitialLang() {
    try {
      const param = new URLSearchParams(window.location.search).get("lang");
      if (param === "en" || param === "zh") {
        localStorage.setItem(langKey, param);
        return param;
      }
    } catch {}
    const saved = localStorage.getItem(langKey);
    return saved === "en" || saved === "zh" ? saved : "zh";
  }

  let currentLang = resolveInitialLang();
  document.documentElement.lang = currentLang === "en" ? "en" : "zh-CN";
  document.documentElement.setAttribute("data-lang", currentLang);

  const SUN_SVG = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M6.34 17.66l-1.41 1.41M19.07 4.93l-1.41 1.41"/></svg>`;
  const MOON_SVG = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z"/></svg>`;
  const SEARCH_SVG = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="11" cy="11" r="8"/><path d="m21 21-4.3-4.3"/></svg>`;
  const GITHUB_SVG = `<svg width="17" height="17" viewBox="0 0 24 24" fill="currentColor"><path d="M12 .5C5.65.5.5 5.65.5 12c0 5.08 3.29 9.39 7.86 10.91.58.11.79-.25.79-.56 0-.28-.01-1.02-.02-2-3.2.7-3.88-1.54-3.88-1.54-.52-1.33-1.28-1.68-1.28-1.68-1.05-.72.08-.7.08-.7 1.16.08 1.77 1.19 1.77 1.19 1.03 1.77 2.71 1.26 3.37.96.1-.75.4-1.26.73-1.55-2.55-.29-5.24-1.28-5.24-5.68 0-1.26.45-2.29 1.19-3.09-.12-.29-.52-1.46.11-3.05 0 0 .97-.31 3.18 1.18a11.05 11.05 0 0 1 5.78 0c2.2-1.49 3.17-1.18 3.17-1.18.63 1.59.23 2.76.11 3.05.74.8 1.19 1.83 1.19 3.09 0 4.41-2.69 5.39-5.26 5.67.42.36.79 1.07.79 2.15 0 1.55-.01 2.8-.01 3.18 0 .31.21.67.8.56A11.51 11.51 0 0 0 23.5 12C23.5 5.65 18.35.5 12 .5Z"/></svg>`;
  const LOGO_SVG = `<svg width="24" height="24" viewBox="0 0 28 28" fill="none" xmlns="http://www.w3.org/2000/svg"><path d="M5 21V7L14 14L5 21Z" stroke="currentColor" stroke-width="2" stroke-linejoin="round" style="color:var(--brand)"/><path d="M5 7H22L14 14L22 21H5" stroke="currentColor" stroke-width="2" stroke-linejoin="round" style="color:var(--brand)"/><circle cx="14" cy="14" r="2.6" fill="currentColor" style="color:var(--accent)"/></svg>`;
  const COPY_SVG = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect width="14" height="14" x="8" y="8" rx="2"/><path d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2"/></svg>`;
  const CHECK_SVG = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"><path d="M20 6 9 17l-5-5"/></svg>`;

  const SHARED_STRINGS = {
    zh: {
      navDocs: "教程与文档",
      navMobile: "移动与离线",
      navCli: "CLI 脚手架",
      navDebugger: "在线调试台",
      navInitializer: "初始化向导",
      navArchitecture: "架构图册",
      searchLabel: "Search",
      searchPlaceholder: "搜索 KoTandem 教程、契约、数据库、离线同步、CLI...",
      searchFooterLeft: "输入关键词实时筛选全部 38 篇文档",
      searchFooterRight: "⌘K / Ctrl+K 打开搜索",
      searchAll: "全部",
      searchEmpty: (q) => `没有找到匹配 "${q}" 的文档`,
      copied: "已复制 ✓",
      themeToLight: "切换到亮色模式",
      themeToDark: "切换到暗色模式",
      langSwitchTitle: "Switch to English",
    },
    en: {
      navDocs: "Tutorials & Docs",
      navMobile: "Mobile & Offline",
      navCli: "CLI",
      navDebugger: "Debugger",
      navInitializer: "Initializer",
      navArchitecture: "Architecture",
      searchLabel: "Search",
      searchPlaceholder: "Search KoTandem tutorials, contracts, databases, offline sync, CLI...",
      searchFooterLeft: "Filter all 38 docs in real time",
      searchFooterRight: "⌘K / Ctrl+K to search",
      searchAll: "All",
      searchEmpty: (q) => `No docs matching "${q}"`,
      copied: "Copied ✓",
      themeToLight: "Switch to light mode",
      themeToDark: "Switch to dark mode",
      langSwitchTitle: "切换到简体中文",
    },
  };

  function ui() {
    return SHARED_STRINGS[currentLang] || SHARED_STRINGS.zh;
  }

  function escapeHtml(str) {
    return String(str)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function basePrefix() {
    return document.body.getAttribute("data-base") || ".";
  }

  function withLang(url) {
    if (!url || /^(https?:|mailto:|#|tel:)/i.test(url)) return url;
    if (currentLang !== "en") return url;
    const [pathAndQuery, hash] = url.split("#");
    const sep = pathAndQuery.includes("?") ? "&" : "?";
    if (/[?&]lang=/.test(pathAndQuery)) return url;
    return `${pathAndQuery}${sep}lang=en${hash ? "#" + hash : ""}`;
  }

  function updateThemeButton(btn) {
    if (!btn) return;
    const current = document.documentElement.getAttribute("data-theme") || "light";
    btn.innerHTML = current === "dark" ? SUN_SVG : MOON_SVG;
    btn.title = current === "dark" ? ui().themeToLight : ui().themeToDark;
  }

  function toggleTheme() {
    const current = document.documentElement.getAttribute("data-theme") || "light";
    const next = current === "dark" ? "light" : "dark";
    document.documentElement.setAttribute("data-theme", next);
    localStorage.setItem(themeKey, next);
    updateThemeButton(document.getElementById("themeToggleBtn"));
  }

  function copyText(text, button) {
    if (navigator.clipboard) {
      navigator.clipboard.writeText(text);
    } else {
      const area = document.createElement("textarea");
      area.value = text;
      document.body.appendChild(area);
      area.select();
      document.execCommand("copy");
      area.remove();
    }
    if (button) {
      const prev = button.innerHTML;
      const isIcon = button.classList.contains("code-copy-floating");
      button.innerHTML = isIcon ? CHECK_SVG : ui().copied;
      setTimeout(() => { button.innerHTML = prev; }, 1400);
    }
  }

  // Page-level i18n registration
  const pageHooks = [];

  function applyDict(dict) {
    if (!dict) return;
    const pack = dict[currentLang] || dict.zh || {};
    if (pack._pageTitle) document.title = pack._pageTitle;
    document.querySelectorAll("[data-i18n]").forEach((el) => {
      const key = el.getAttribute("data-i18n");
      if (Object.prototype.hasOwnProperty.call(pack, key)) {
        el.textContent = pack[key];
      }
    });
    document.querySelectorAll("[data-i18n-html]").forEach((el) => {
      const key = el.getAttribute("data-i18n-html");
      if (Object.prototype.hasOwnProperty.call(pack, key)) {
        el.innerHTML = pack[key];
      }
    });
    document.querySelectorAll("[data-i18n-placeholder]").forEach((el) => {
      const key = el.getAttribute("data-i18n-placeholder");
      if (Object.prototype.hasOwnProperty.call(pack, key)) {
        el.setAttribute("placeholder", pack[key]);
      }
    });
  }

  function registerI18n(dict, onChange) {
    pageHooks.push({ dict, onChange });
    applyDict(dict);
    if (onChange) onChange(currentLang);
  }

  function setLang(nextLang) {
    const normalized = nextLang === "en" ? "en" : "zh";
    if (normalized === currentLang) return;
    currentLang = normalized;
    localStorage.setItem(langKey, currentLang);
    document.documentElement.lang = currentLang === "en" ? "en" : "zh-CN";
    document.documentElement.setAttribute("data-lang", currentLang);
    try {
      const url = new URL(window.location.href);
      if (currentLang === "en") url.searchParams.set("lang", "en");
      else url.searchParams.delete("lang");
      history.replaceState(history.state, "", url);
    } catch {}
    renderSharedHeader();
    if (document.getElementById("globalSearchBackdrop")) {
      refreshSearchModalText();
    }
    for (const hook of pageHooks) {
      applyDict(hook.dict);
      if (hook.onChange) hook.onChange(currentLang);
    }
  }

  // Global Command-K Search Modal
  let searchDocs = null;
  let activeSearchGroup = "all";

  async function ensureSearchIndex() {
    if (searchDocs) return searchDocs;
    try {
      const resp = await fetch(`${basePrefix()}/docs/manifest.json`);
      searchDocs = await resp.json();
    } catch {
      searchDocs = [];
    }
    return searchDocs;
  }

  function docTitle(doc) {
    return currentLang === "en" ? (doc.titleEn || doc.title) : doc.title;
  }

  function docGroup(doc) {
    return currentLang === "en" ? (doc.groupEn || doc.group) : doc.group;
  }

  function refreshSearchModalText() {
    const input = document.getElementById("globalSearchInput");
    const footLeft = document.getElementById("globalSearchFootLeft");
    const footRight = document.getElementById("globalSearchFootRight");
    if (input) input.placeholder = ui().searchPlaceholder;
    if (footLeft) footLeft.textContent = ui().searchFooterLeft;
    if (footRight) footRight.textContent = ui().searchFooterRight;
    if (searchDocs) {
      renderSearchFilters(searchDocs);
      renderSearchResults();
    }
  }

  function mountSearchModal() {
    if (document.getElementById("globalSearchBackdrop")) return;
    const wrap = document.createElement("div");
    wrap.id = "globalSearchBackdrop";
    wrap.className = "search-backdrop";
    wrap.innerHTML = `
      <div class="search-modal" role="dialog" aria-modal="true" aria-label="Search docs">
        <div class="search-modal-head">
          ${SEARCH_SVG}
          <input id="globalSearchInput" type="text" placeholder="${escapeHtml(ui().searchPlaceholder)}" autocomplete="off" />
          <span class="kbd">Esc</span>
        </div>
        <div class="search-filters" id="globalSearchFilters"></div>
        <div class="search-results" id="globalSearchResults"></div>
        <div class="search-modal-foot">
          <span id="globalSearchFootLeft">${escapeHtml(ui().searchFooterLeft)}</span>
          <span id="globalSearchFootRight">${escapeHtml(ui().searchFooterRight)}</span>
        </div>
      </div>
    `;
    document.body.appendChild(wrap);

    wrap.addEventListener("click", (e) => {
      if (e.target === wrap) closeSearchModal();
    });
    document.getElementById("globalSearchInput").addEventListener("input", renderSearchResults);
  }

  function renderSearchFilters(docs) {
    const groups = ["all", ...Array.from(new Set(docs.map((d) => d.group)))];
    const filtersEl = document.getElementById("globalSearchFilters");
    if (!filtersEl) return;
    const labelFor = (g) => {
      if (g === "all") return ui().searchAll;
      const sample = docs.find((d) => d.group === g);
      return sample ? docGroup(sample) : g;
    };
    filtersEl.innerHTML = groups.map((g) =>
      `<button type="button" class="search-chip${activeSearchGroup === g ? " active" : ""}" data-group="${escapeHtml(g)}">${escapeHtml(labelFor(g))}</button>`
    ).join("");
    filtersEl.querySelectorAll(".search-chip").forEach((btn) => {
      btn.addEventListener("click", () => {
        activeSearchGroup = btn.getAttribute("data-group");
        filtersEl.querySelectorAll(".search-chip").forEach((b) => b.classList.remove("active"));
        btn.classList.add("active");
        renderSearchResults();
      });
    });
  }

  async function openSearchModal() {
    mountSearchModal();
    const docs = await ensureSearchIndex();
    refreshSearchModalText();
    renderSearchFilters(docs);
    document.getElementById("globalSearchBackdrop").classList.add("open");
    const input = document.getElementById("globalSearchInput");
    input.value = "";
    input.focus();
    renderSearchResults();
  }

  function closeSearchModal() {
    const el = document.getElementById("globalSearchBackdrop");
    if (el) el.classList.remove("open");
  }

  function renderSearchResults() {
    const input = document.getElementById("globalSearchInput");
    const resultsEl = document.getElementById("globalSearchResults");
    if (!input || !resultsEl) return;
    const q = (input.value || "").trim().toLowerCase();
    const list = (searchDocs || []).filter((d) => {
      if (activeSearchGroup !== "all" && d.group !== activeSearchGroup) return false;
      if (!q) return true;
      return `${d.title} ${d.titleEn || ""} ${d.group} ${d.groupEn || ""} ${d.id} ${d.summary || ""} ${d.summaryEn || ""}`.toLowerCase().includes(q);
    }).slice(0, 14);

    const prefix = basePrefix();
    const langSuffix = currentLang === "en" ? "&lang=en" : "";
    resultsEl.innerHTML = list.length
      ? list.map((d) => `
          <a class="search-item" href="${prefix}/docs/?doc=${encodeURIComponent(d.id)}${langSuffix}">
            <div class="search-item-title">${escapeHtml(docTitle(d))}</div>
            <div class="search-item-meta">${escapeHtml(docGroup(d))} · ${escapeHtml(currentLang === "en" && d.enRepoPath ? d.enRepoPath : d.repoPath)}</div>
          </a>
        `).join("")
      : `<div style="padding:20px;text-align:center;color:var(--text-faint);font-size:13.5px">${escapeHtml(ui().searchEmpty(q))}</div>`;
  }

  function buildHeaderHtml() {
    const base = basePrefix();
    const active = document.body.getAttribute("data-nav") || "home";
    const s = ui();
    const qLang = currentLang === "en" ? "?lang=en" : "";
    const aLang = currentLang === "en" ? "&lang=en" : "";
    return `
      <header class="topbar" id="siteTopbar">
        <div class="topbar-inner">
          <div class="topbar-left">
            <a class="brand" href="${base}/${qLang}">
              ${LOGO_SVG}
              <span>KoTandem</span>
              <span class="brand-sep">/</span>
              <span class="brand-sub">Docs</span>
            </a>
            <nav class="nav-links" aria-label="Primary">
              <a class="${active === "docs" ? "active" : ""}" href="${base}/docs/?doc=tutorials/01-quickstart.md${aLang}">${escapeHtml(s.navDocs)}</a>
              <a class="${active === "mobile" ? "active" : ""}" href="${base}/docs/?doc=tutorials/05-mobile-offline.md${aLang}">${escapeHtml(s.navMobile)}</a>
              <a class="${active === "cli" ? "active" : ""}" href="${base}/docs/?doc=kotandem-cli/README.md${aLang}">${escapeHtml(s.navCli)}</a>
              <a class="${active === "debugger" ? "active" : ""}" href="${base}/debugger/${qLang}">${escapeHtml(s.navDebugger)}</a>
              <a class="${active === "initializer" ? "active" : ""}" href="${base}/initializer/${qLang}">${escapeHtml(s.navInitializer)}</a>
              <a class="${active === "architecture" ? "active" : ""}" href="${base}/architecture/${qLang}">${escapeHtml(s.navArchitecture)}</a>
            </nav>
          </div>
          <div class="nav-actions">
            <button id="openSearchBtn" class="search-trigger" type="button">
              <span class="search-trigger-left">${SEARCH_SVG}<span class="search-label">${escapeHtml(s.searchLabel)}</span></span>
              <span class="kbd">⌘K</span>
            </button>
            <div class="lang-switch" role="group" aria-label="Language switcher">
              <button type="button" class="lang-opt${currentLang === "zh" ? " active" : ""}" data-set-lang="zh">中文</button>
              <button type="button" class="lang-opt${currentLang === "en" ? " active" : ""}" data-set-lang="en">EN</button>
            </div>
            <a class="icon-btn" href="https://github.com/kairowan/KoTandem" target="_blank" rel="noopener" title="GitHub">${GITHUB_SVG}</a>
            <button id="themeToggleBtn" class="icon-btn" type="button"></button>
          </div>
        </div>
      </header>
    `;
  }

  function renderSharedHeader() {
    const existing = document.getElementById("siteTopbar") || document.getElementById("siteHeader");
    if (!existing) return;
    existing.outerHTML = buildHeaderHtml();
    document.getElementById("openSearchBtn").addEventListener("click", openSearchModal);
    document.querySelectorAll("[data-set-lang]").forEach((btn) => {
      btn.addEventListener("click", () => setLang(btn.getAttribute("data-set-lang")));
    });
    const themeBtn = document.getElementById("themeToggleBtn");
    updateThemeButton(themeBtn);
    themeBtn.addEventListener("click", toggleTheme);
  }

  window.KoTandemSite = {
    toggleTheme,
    copyText,
    escapeHtml,
    openSearchModal,
    getLang: () => currentLang,
    setLang,
    withLang,
    registerI18n,
    docTitle,
    docGroup,
    COPY_SVG,
    CHECK_SVG,
  };

  document.addEventListener("DOMContentLoaded", () => {
    renderSharedHeader();
    document.querySelectorAll("[data-copy-target]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const target = document.getElementById(btn.getAttribute("data-copy-target"));
        if (target) copyText(target.textContent || "", btn);
      });
    });
  });

  document.addEventListener("keydown", (e) => {
    if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
      e.preventDefault();
      openSearchModal();
    } else if (e.key === "Escape") {
      closeSearchModal();
    }
  });
})();
