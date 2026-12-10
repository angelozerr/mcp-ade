// Restores the saved theme before first paint (avoids a flash of the wrong theme).
// Must stay a plain, non-module, same-origin <script src> (not inline): the admin
// console's CSP is "script-src 'self'" with no 'unsafe-inline', so an inline
// <script> block here would be silently blocked by the browser.
(function () {
    var DARK = 'dark', LIGHT = 'light', KEY = 'admin-theme';
    var saved = localStorage.getItem(KEY);
    if (saved) {
        document.documentElement.setAttribute('data-theme', saved);
    } else {
        var os = window.matchMedia('(prefers-color-scheme: light)').matches ? LIGHT : DARK;
        document.documentElement.setAttribute('data-theme', os);
        var adminToken = localStorage.getItem('mcpAdeAdminToken');
        fetch('/api/admin/settings/admin.theme', {
                headers: adminToken ? { 'Authorization': 'Bearer ' + adminToken } : {}
            })
            .then(function(r) { return r.ok ? r.json() : null; })
            .then(function(data) {
                if (data && data.value) {
                    document.documentElement.setAttribute('data-theme', data.value);
                    localStorage.setItem(KEY, data.value);
                }
            })
            .catch(function() {});
    }
})();
