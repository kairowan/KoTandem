(function () {
  const storageKey = "kotandem-theme";
  const saved = localStorage.getItem(storageKey);
  // Light-first editorial default (like Pydantic / Starlight Docs)
  const initialTheme = saved === "dark" || saved === "light" ? saved : "light";
  document.documentElement.setAttribute("data-theme", initialTheme);

  const SUN_SVG = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="4"/><path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M6.34 17.66l-1.41 1.41M19.07 4.93l-1.41 1.41"/></svg>`;
  const MOON_SVG = `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z"/></svg>`;
  const SEARCH_SVG = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="11" cy="11" r="8"/><path d="m21 21-4.3-4.3"/></svg>`;
  const GITHUB_SVG = `<svg width="17" height="17" viewBox="0 0 24 24" fill="currentColor"><path d="M12 .5C5.65.5.5 5.65.5 12c0 5.08 3.29 9.39 7.86 10.91.58.11.79-.25.79-.56 0-.28-.01-1.02-.02-2-3.2.7-3.88-1.54-3.88-1.54-.52-1.33-1.28-1.68-1.28-1.68-1.05-.72.08-.7.08-.7 1.16.08 1.77 1.19 1.77 1.19 1.03 1.77 2.71 1.26 3.37.96.1-.75.4-1.26.73-1.55-2.55-.29-5.24-1.28-5.24-5.68 0-1.26.45-2.29 1.19-3.09-.12-.29-.52-1.46.11-3.05 0 0 .97-.31 3.18 1.18a11.05 11.05 0 0 1 5.78 0c2.2-1.49 3.17-1.18 3.17-1.18.63 1.59.23 2.76.11 3.05.74.8 1.19 1.83 1.19 3.09 0 4.41-2.69 5.39-5.26 5.67.42.36.79 1.07.79 2.15 0 1.55-.01 2.8-.01 3.18 0 .31.21.67.8.56A11.51 11.51 0 0 0 23.5 12C23.5 5.65 18.35.5 12 .5Z"/></svg>`;
  const LOGO_SVG = `<svg width="24" height="24" viewBox="0 0 28 28" fill="none" xmlns="http://www.w3.org/2000/svg"><path d="M5 21V7L14 14L5 21Z" stroke="currentColor" stroke-width="2" stroke-linejoin="round" style="color:var(--brand)"/><path d="M5 7H22L14 14L22 21H5" stroke="currentColor" stroke-width="2" stroke-linejoin="round" style="color:var(--brand)"/><circle cx="14" cy="14" r="2.6" fill="currentColor" style="color:var(--accent)"/></svg>`;
  const COPY_SVG = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><rect width="14" height="14" x="8" y="8" rx="2"/><path d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2"/></svg>`;
  const CHECK_SVG = `<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.4" stroke-linecap="round" stroke-linejoin="round"><path d="M20 6 9 17l-5-5"/></svg>`;

  function escapeHtml(str) {
    return String(str)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function updateThemeButton(btn) {
    if (!btn) return;
    const current = document.documentElement.getAttribute("data-theme") || "light";
    btn.innerHTML = current === "dark" ? SUN_SVG : MOON_SVG;
    btn.title = current === "dark" ? "切换到亮色模式" : "切换到暗色模式";
  }

  function toggleTheme() {
    const current = document.documentElement.getAttribute("data-theme") || "light";
    const next = current === "dark" ? "light" : "dark";
    document.documentElement.setAttribute("data-theme", next);
    localStorage.setItem(storageKey, next);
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
      button.innerHTML = isIcon ? CHECK_SVG : "已复制 ✓";
      setTimeout(() => { button.innerHTML = prev; }, 1400);
    }
  }

  // Global Command-K Search Modal
  let searchDocs = null;
  let activeSearchGroup = "all";

  function basePrefix() {
    return document.body.getAttribute("data-base") || ".";
  }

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

  function mountSearchModal() {
    if (document.getElementById("globalSearchBackdrop")) return;
    const wrap = document.createElement("div");
    wrap.id = "globalSearchBackdrop";
    wrap.className = "search-backdrop";
    wrap.innerHTML = `
      <div class="search-modal" role="dialog" aria-modal="true" aria-label="Search docs">
        <div class="search-modal-head">
          ${SEARCH_SVG}
          <input id="globalSearchInput" type="text" placeholder="搜索 KoTandem 教程、契约、数据库、离线同步、CLI..." autocomplete="off" />
          <span class="kbd">Esc</span>
        </div>
        <div class="search-filters" id="globalSearchFilters"></div>
        <div class="search-results" id="globalSearchResults"></div>
        <div class="search-modal-foot">
          <span>输入关键词实时筛选全部 38 篇文档</span>
          <span>⌘K / Ctrl+K 打开搜索</span>
        </div>
      </div>
    `;
    document.body.appendChild(wrap);

    wrap.addEventListener("click", (e) => {
      if (e.target === wrap) closeSearchModal();
    });
    document.getElementById("globalSearchInput").addEventListener("input", renderSearchResults);
  }

  async function openSearchModal() {
    mountSearchModal();
    const docs = await ensureSearchIndex();
    const groups = ["all", ...Array.from(new Set(docs.map((d) => d.group)))];
    const filtersEl = document.getElementById("globalSearchFilters");
    filtersEl.innerHTML = groups.map((g) =>
      `<button type="button" class="search-chip${activeSearchGroup === g ? " active" : ""}" data-group="${escapeHtml(g)}">${g === "all" ? "全部" : escapeHtml(g)}</button>`
    ).join("");
    filtersEl.querySelectorAll(".search-chip").forEach((btn) => {
      btn.addEventListener("click", () => {
        activeSearchGroup = btn.getAttribute("data-group");
        filtersEl.querySelectorAll(".search-chip").forEach((b) => b.classList.remove("active"));
        btn.classList.add("active");
        renderSearchResults();
      });
    });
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
    const q = (document.getElementById("globalSearchInput").value || "").trim().toLowerCase();
    const list = (searchDocs || []).filter((d) => {
      if (activeSearchGroup !== "all" && d.group !== activeSearchGroup) return false;
      if (!q) return true;
      return `${d.title} ${d.group} ${d.id} ${d.summary || ""}`.toLowerCase().includes(q);
    }).slice(0, 14);

    const resultsEl = document.getElementById("globalSearchResults");
    const prefix = basePrefix();
    resultsEl.innerHTML = list.length
      ? list.map((d) => `
          <a class="search-item" href="${prefix}/docs/?doc=${encodeURIComponent(d.id)}">
            <div class="search-item-title">${escapeHtml(d.title)}</div>
            <div class="search-item-meta">${escapeHtml(d.group)} · ${escapeHtml(d.repoPath)}</div>
          </a>
        `).join("")
      : `<div style="padding:20px;text-align:center;color:var(--text-faint);font-size:13.5px">没有找到匹配 "${escapeHtml(q)}" 的文档</div>`;
  }

  function renderSharedHeader() {
    const mount = document.getElementById("siteHeader");
    if (!mount) return;
    const base = basePrefix();
    const active = document.body.getAttribute("data-nav") || "home";
    mount.outerHTML = `
      <header class="topbar">
        <div class="topbar-inner">
          <div class="topbar-left">
            <a class="brand" href="${base}/">
              ${LOGO_SVG}
              <span>KoTandem</span>
              <span class="brand-sep">/</span>
              <span class="brand-sub">Docs</span>
            </a>
            <nav class="nav-links" aria-label="Primary">
              <a class="${active === "docs" ? "active" : ""}" href="${base}/docs/?doc=tutorials/01-quickstart.md">教程与文档</a>
              <a class="${active === "mobile" ? "active" : ""}" href="${base}/docs/?doc=tutorials/05-mobile-offline.md">移动与离线</a>
              <a class="${active === "cli" ? "active" : ""}" href="${base}/docs/?doc=kotandem-cli/README.md">CLI 脚手架</a>
              <a class="${active === "debugger" ? "active" : ""}" href="${base}/debugger/">在线调试台</a>
              <a class="${active === "initializer" ? "active" : ""}" href="${base}/initializer/">初始化向导</a>
              <a class="${active === "architecture" ? "active" : ""}" href="${base}/architecture/">架构图册</a>
            </nav>
          </div>
          <div class="nav-actions">
            <button id="openSearchBtn" class="search-trigger" type="button">
              <span class="search-trigger-left">${SEARCH_SVG}<span class="search-label">Search</span></span>
              <span class="kbd">⌘K</span>
            </button>
            <a class="icon-btn" href="https://github.com/kairowan/KoTandem" target="_blank" rel="noopener" title="GitHub">${GITHUB_SVG}</a>
            <button id="themeToggleBtn" class="icon-btn" type="button"></button>
          </div>
        </div>
      </header>
    `;
    document.getElementById("openSearchBtn").addEventListener("click", openSearchModal);
    const themeBtn = document.getElementById("themeToggleBtn");
    updateThemeButton(themeBtn);
    themeBtn.addEventListener("click", toggleTheme);
  }

  window.KoTandemSite = {
    toggleTheme,
    copyText,
    escapeHtml,
    openSearchModal,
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
