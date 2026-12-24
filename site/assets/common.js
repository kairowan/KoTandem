(function () {
  const storageKey = "kotandem-theme";
  const saved = localStorage.getItem(storageKey);
  if (saved === "light" || saved === "dark") {
    document.documentElement.setAttribute("data-theme", saved);
  }

  window.KoTandemSite = {
    toggleTheme: function () {
      const current = document.documentElement.getAttribute("data-theme") || "dark";
      const next = current === "dark" ? "light" : "dark";
      document.documentElement.setAttribute("data-theme", next);
      localStorage.setItem(storageKey, next);
      const btn = document.getElementById("themeToggleBtn");
      if (btn) btn.textContent = next === "dark" ? "☀️ 亮色" : "🌙 暗色";
    },
    initThemeButton: function () {
      const btn = document.getElementById("themeToggleBtn");
      if (!btn) return;
      const current = document.documentElement.getAttribute("data-theme") || "dark";
      btn.textContent = current === "dark" ? "☀️ 亮色" : "🌙 暗色";
      btn.addEventListener("click", window.KoTandemSite.toggleTheme);
    },
    copyText: function (text, button) {
      if (!navigator.clipboard) {
        const area = document.createElement("textarea");
        area.value = text;
        document.body.appendChild(area);
        area.select();
        document.execCommand("copy");
        area.remove();
      } else {
        navigator.clipboard.writeText(text);
      }
      if (button) {
        const original = button.textContent;
        button.textContent = "已复制 ✓";
        setTimeout(() => { button.textContent = original; }, 1400);
      }
    },
    escapeHtml: function (str) {
      return String(str)
        .replace(/&/g, "&amp;")
        .replace(/</g, "&lt;")
        .replace(/>/g, "&gt;")
        .replace(/"/g, "&quot;");
    },
  };

  document.addEventListener("DOMContentLoaded", () => {
    window.KoTandemSite.initThemeButton();
    document.querySelectorAll("[data-copy-target]").forEach((btn) => {
      btn.addEventListener("click", () => {
        const target = document.getElementById(btn.getAttribute("data-copy-target"));
        if (target) window.KoTandemSite.copyText(target.textContent || "", btn);
      });
    });
  });
})();
