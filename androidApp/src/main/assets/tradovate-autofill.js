// Only add missing form metadata. Android owns all credential values and user consent.
(() => {
  if (window !== window.top || location.origin !== 'https://trader.tradovate.com') return;
  const onLoginPage = () => /^\/(welcome|login)\/?$/i.test(location.pathname) &&
    !/register|signup|reset|forgot|change-password/i.test(location.search + location.hash);
  if (!onLoginPage()) return;
  function annotate() {
    if (!onLoginPage()) { observer.disconnect(); document.removeEventListener('focusin', annotate, true); return; }
    const passwords = document.querySelectorAll('input[type=password]');
    if (passwords.length !== 1) return;
    const password = passwords[0], form = password.form;
    if (password.disabled || password.readOnly || (form && form.autocomplete === 'off')) return;
    if (form && new URL(form.action, location.href).origin !== location.origin) return;
    const fields = Array.from(form ? form.elements : document.querySelectorAll('input'));
    const names = fields.filter(e => e.tagName === 'INPUT' && e.form === form &&
      (e.type === 'text' || e.type === 'email') && !e.disabled && !e.readOnly);
    if (names.length !== 1) return;
    const name = names[0];
    if (!/^(user[-_]?name|user|login|email)$/i.test(name.name || name.id) &&
        name.autocomplete !== 'username' && name.type !== 'email') return;
    if (fields.some(e => /new-password|one-time-code/i.test(e.autocomplete))) return;
    const hint = e => (e.getAttribute('autocomplete') || '').trim().toLowerCase();
    if (!['', 'on', 'username', 'email'].includes(hint(name)) ||
        !['', 'on', 'current-password'].includes(hint(password))) return;
    if (!hint(name) || hint(name) === 'on') name.autocomplete = 'username';
    if (!hint(password) || hint(password) === 'on') password.autocomplete = 'current-password';
  }
  const observer = new MutationObserver(annotate);
  observer.observe(document, { childList: true, subtree: true });
  document.addEventListener('focusin', annotate, true);
  setTimeout(() => observer.disconnect(), 60000);
})();
