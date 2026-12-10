/**
 * Admin UI - Global Settings tab
 *
 * Application-wide configuration that isn't tied to a specific workspace, server,
 * or runtime (e.g. the GitHub API token used when downloading runtimes and
 * language/debug servers published as GitHub releases).
 */

import { registerActions } from './event-delegation.js';
import { showToast } from './toast.js';
import { escapeHtml } from './trace-renderer.js';

const GITHUB_TOKEN_KEY = 'github.token';

async function getSetting(key) {
    const response = await window.mcpAdeAuth.fetch(`/api/admin/settings/${encodeURIComponent(key)}`);
    if (response.status === 404) {
        return { key, value: null, redacted: false, configured: false };
    }
    if (!response.ok) {
        throw new Error(`Failed to load setting '${key}'`);
    }
    const result = await response.json();
    return { ...result, configured: true };
}

async function putSetting(key, value) {
    const response = await window.mcpAdeAuth.fetch(`/api/admin/settings/${encodeURIComponent(key)}`, {
        method: 'PUT',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ value })
    });
    if (!response.ok) {
        const body = await response.json().catch(() => ({}));
        throw new Error(body.error || `Failed to save setting '${key}'`);
    }
}

function renderGithubTokenItem(setting) {
    const placeholder = setting.configured
        ? 'Configured (hidden) — enter a new token to replace it'
        : 'Not configured — using unauthenticated GitHub API (60 requests/hour)';
    const statusBadge = setting.configured
        ? '<span class="setting-status-badge setting-status-ok">configured</span>'
        : '<span class="setting-status-badge">not set</span>';
    const clearBtn = setting.configured
        ? '<button class="editor-btn" data-action="clearGithubToken">Clear</button>'
        : '';

    return `
        <div class="setting-item setting-item-column">
            <div class="setting-item-info">
                <div class="setting-item-label">GitHub Personal Access Token ${statusBadge}</div>
                <div class="setting-item-description">
                    Authenticates GitHub API calls made when downloading runtimes and language/debug
                    servers published as GitHub releases (e.g. JDK, Node.js). Raises the rate limit
                    from 60 to 5000 requests/hour. A token with no scopes is enough for public repos.
                </div>
            </div>
            <div class="setting-item-control">
                <input type="password" id="github-token-input" class="input-field settings-input"
                       placeholder="${escapeHtml(placeholder)}" autocomplete="off" />
                <button class="editor-btn" data-action="saveGithubToken">Save</button>
                ${clearBtn}
            </div>
        </div>
    `;
}

async function renderSettingsPage() {
    const consoleArea = document.getElementById('console-area');
    if (!consoleArea) return;
    consoleArea.innerHTML = '<div class="placeholder">Loading settings...</div>';

    try {
        const githubToken = await getSetting(GITHUB_TOKEN_KEY);
        consoleArea.innerHTML = `
            <div class="details-panel text-primary detail-content" style="overflow-y: auto; height: 100%;">
                <h3 class="text-success mt-0">Settings</h3>
                <p class="text-dimmed mb-lg">Application-wide configuration.</p>
                ${renderGithubTokenItem(githubToken)}
            </div>
        `;
    } catch (error) {
        consoleArea.innerHTML = `<div class="placeholder text-error">Failed to load settings: ${escapeHtml(error.message)}</div>`;
    }
}

export function loadSettingsTab() {
    return renderSettingsPage();
}

async function saveGithubToken() {
    const input = document.getElementById('github-token-input');
    const value = input ? input.value.trim() : '';
    if (!value) {
        showToast('Enter a token first');
        return;
    }
    try {
        await putSetting(GITHUB_TOKEN_KEY, value);
        showToast('GitHub token saved');
        await renderSettingsPage();
    } catch (error) {
        showToast(error.message || 'Failed to save token');
    }
}

async function clearGithubToken() {
    try {
        await putSetting(GITHUB_TOKEN_KEY, '');
        showToast('GitHub token cleared');
        await renderSettingsPage();
    } catch (error) {
        showToast(error.message || 'Failed to clear token');
    }
}

registerActions('click', {
    saveGithubToken: () => saveGithubToken(),
    clearGithubToken: () => clearGithubToken(),
});
