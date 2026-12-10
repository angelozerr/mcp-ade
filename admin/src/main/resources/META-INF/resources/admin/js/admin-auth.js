// Centralized admin-token authentication for the MCP ADE admin console.
//
// The server requires a bearer admin token (generated into `admin.token`
// inside the MCP ADE home directory on first startup) for every request to
// /api/admin/** and for the /api/admin/ws WebSocket. This module is the only
// place that reads/writes the token and the only place that knows how to ask
// the user for it. Every other admin/js/*.js file should call
// `window.mcpAdeAuth.fetch(url, options)` instead of the raw `fetch`.
//
// Kept intentionally minimal: no login page, no session management — just a
// token prompt backed by localStorage, replayed on every 401.

const TOKEN_KEY = 'mcpAdeAdminToken';

let modalEls = null;
let pendingPrompt = null;

function getToken() {
    return localStorage.getItem(TOKEN_KEY) || null;
}

function setToken(token) {
    if (token) {
        localStorage.setItem(TOKEN_KEY, token);
    }
}

function clearToken() {
    localStorage.removeItem(TOKEN_KEY);
}

function buildPromptModal() {
    const overlay = document.createElement('div');
    overlay.className = 'modal-overlay';
    overlay.id = 'admin-auth-modal-overlay';

    const modal = document.createElement('div');
    modal.className = 'modal';

    const title = document.createElement('div');
    title.className = 'modal-title';
    title.textContent = 'Admin Token Required';

    const message = document.createElement('div');
    message.className = 'modal-message';
    message.textContent = 'Enter your MCP ADE admin token to continue.';

    const hint = document.createElement('div');
    hint.className = 'modal-message';
    hint.style.fontSize = '0.85rem';
    hint.style.opacity = '0.8';
    hint.appendChild(document.createTextNode('Find it in '));
    const code = document.createElement('code');
    code.textContent = 'admin.token';
    hint.appendChild(code);
    hint.appendChild(document.createTextNode(
        ' inside your MCP ADE home directory (printed in the server startup log on first run).'));

    const input = document.createElement('input');
    input.type = 'password';
    input.autocomplete = 'off';
    input.spellcheck = false;
    input.className = 'input-field w-100';
    input.placeholder = 'Paste admin token here';
    input.id = 'admin-auth-token-input';
    input.style.marginBottom = '1rem';

    const errorMsg = document.createElement('div');
    errorMsg.className = 'modal-message text-error';
    errorMsg.style.display = 'none';

    const buttons = document.createElement('div');
    buttons.className = 'modal-buttons';
    const saveBtn = document.createElement('button');
    saveBtn.type = 'button';
    saveBtn.className = 'modal-button primary';
    saveBtn.textContent = 'Save';
    buttons.appendChild(saveBtn);

    modal.appendChild(title);
    modal.appendChild(message);
    modal.appendChild(hint);
    modal.appendChild(input);
    modal.appendChild(errorMsg);
    modal.appendChild(buttons);
    overlay.appendChild(modal);
    document.body.appendChild(overlay);

    return { overlay, input, saveBtn, errorMsg };
}

/**
 * Shows the token prompt (if not already showing) and resolves with the
 * token once the user submits it. Concurrent callers share the same prompt.
 */
function promptForToken(invalidPreviousToken) {
    if (pendingPrompt) {
        if (invalidPreviousToken) {
            modalEls.errorMsg.textContent = 'That token was rejected by the server. Please try again.';
            modalEls.errorMsg.style.display = 'block';
        }
        return pendingPrompt;
    }

    if (!modalEls) {
        modalEls = buildPromptModal();
    }
    const { overlay, input, saveBtn, errorMsg } = modalEls;

    input.value = '';
    if (invalidPreviousToken) {
        errorMsg.textContent = 'That token was rejected by the server. Please try again.';
        errorMsg.style.display = 'block';
    } else {
        errorMsg.style.display = 'none';
    }
    overlay.classList.add('visible');
    setTimeout(() => input.focus(), 0);

    pendingPrompt = new Promise((resolve) => {
        const submit = () => {
            const value = input.value.trim();
            if (!value) {
                errorMsg.textContent = 'Token is required.';
                errorMsg.style.display = 'block';
                return;
            }
            setToken(value);
            overlay.classList.remove('visible');
            saveBtn.removeEventListener('click', submit);
            input.removeEventListener('keydown', onKeydown);
            pendingPrompt = null;
            resolve(value);
        };
        const onKeydown = (e) => {
            if (e.key === 'Enter') submit();
        };
        saveBtn.addEventListener('click', submit);
        input.addEventListener('keydown', onKeydown);
    });

    return pendingPrompt;
}

async function ensureToken() {
    const existing = getToken();
    if (existing) return existing;
    return promptForToken(false);
}

/**
 * Drop-in replacement for fetch() that attaches the admin bearer token (if one is
 * cached) and transparently prompts + retries if the server responds 401. The
 * token is never force-prompted up front: when the server has authentication
 * disabled (e.g. the %dev.-only quarkus:dev override in application.properties,
 * see SecurityFilters), every request simply succeeds without a token and the
 * user is never interrupted by the prompt.
 */
async function authFetch(url, options = {}) {
    let token = getToken();
    // eslint-disable-next-line no-constant-condition
    while (true) {
        const headers = new Headers(options.headers || {});
        if (token) {
            headers.set('Authorization', `Bearer ${token}`);
        }
        const response = await fetch(url, { ...options, headers });
        if (response.status !== 401) {
            return response;
        }
        clearToken();
        token = await promptForToken(token != null);
    }
}

window.mcpAdeAuth = {
    fetch: authFetch,
    getToken,
    setToken,
    clearToken,
    ensureToken,
    promptForToken: () => promptForToken(false),
};
