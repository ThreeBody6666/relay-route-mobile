// Run before the stylesheet so the saved palette is used for the first paint.
(() => {
  const native = window.RelayApp;
  const normalize = (value) => value === 'light' || value === 'dark' ? value : 'auto';
  function readMode() {
    try {
      const saved = native?.getThemeMode?.();
      if (saved) return normalize(saved);
    } catch (_) { }
    try { return normalize(localStorage.getItem('relayroute.theme')); }
    catch (_) { return 'auto'; }
  }
  function effective(mode) {
    if (mode === 'light' || mode === 'dark') return mode;
    try {
      const system = native?.getSystemTheme?.();
      if (system === 'light' || system === 'dark') return system;
    } catch (_) { }
    try { return window.matchMedia?.('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'; }
    catch (_) { return 'light'; }
  }
  function apply(mode) {
    const value = normalize(mode);
    const palette = effective(value);
    document.documentElement.dataset.themeMode = value;
    document.documentElement.dataset.theme = palette;
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute('content', palette === 'dark' ? '#1a1a1e' : '#f4f4f6');
    return value;
  }
  window.RelayRouteTheme = { normalize, readMode, effective, apply };
  apply(readMode());
})();
