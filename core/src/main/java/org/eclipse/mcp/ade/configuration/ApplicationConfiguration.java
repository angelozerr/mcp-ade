/*******************************************************************************
 * Copyright (c) 2026 IBM Corporation and others.
 *
 * This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License 2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *
 * Contributors:
 *     Angelo ZERR - initial API and implementation
 *******************************************************************************/
package org.eclipse.mcp.ade.configuration;

import org.eclipse.mcp.ade.PathManager;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import org.eclipse.mcp.ade.runtime.RuntimeSource;
import org.eclipse.mcp.ade.workspace.IdeConfigurationProviderRegistry;
import org.eclipse.mcp.ade.workspace.IdeConfigurationStrategy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Application settings stored in ~/.mcp-ade/settings.json
 * with a flat key-value format (e.g. "lsp.microprofile.trace": "messages").
 */
@ApplicationScoped
public class ApplicationConfiguration extends AbstractConfiguration {

    private static final Logger LOG = Logger.getLogger(ApplicationConfiguration.class);

    @Inject
    PathManager pathManager;

    private final Map<String, ServerTrace> lspTraceLevels = new ConcurrentHashMap<>();
    private final Map<String, ServerTrace> dapTraceLevels = new ConcurrentHashMap<>();
    private final Map<String, ServerTrace> bspTraceLevels = new ConcurrentHashMap<>();
    private volatile ServerTrace mcpTraceLevel;

    @PostConstruct
    void init() {
        load();
        watch();
    }

    @Override
    public void reload() {
        super.reload();
        lspTraceLevels.clear();
        dapTraceLevels.clear();
        bspTraceLevels.clear();
        mcpTraceLevel = null;
    }

    @Override
    protected Path getSettingsFile() {
        return pathManager.getSettingsFile();
    }

    // ========== Migration from old nested format ==========

    @SuppressWarnings("unchecked")
    public synchronized void migrateOldDisabledFormat() {
        Map<String, Object> settings = getSettings();
        boolean migrated = false;

        Object extensionsObj = settings.get("extensions");
        if (extensionsObj instanceof Map) {
            Map<String, Object> extMap = (Map<String, Object>) extensionsObj;
            Object disabled = extMap.get("disabled");
            if (disabled instanceof List) {
                for (Object id : (List<?>) disabled) {
                    settings.put("extension." + id + ".enabled", false);
                }
            }
            settings.remove("extensions");
            migrated = true;
        }

        Object serversObj = settings.get("servers");
        if (serversObj instanceof Map) {
            Map<String, Object> srvMap = (Map<String, Object>) serversObj;
            Object disabled = srvMap.get("disabled");
            if (disabled instanceof List) {
                for (Object id : (List<?>) disabled) {
                    settings.put("lsp." + id + ".enabled", false);
                }
            }
            settings.remove("servers");
            migrated = true;
        }

        if (migrated) {
            LOG.info("Migrated disabled state from nested to flat format in settings.json");
            save();
        }
    }

    // ========== Extensions/servers enabled state (flat format) ==========

    /**
     * Get disabled extension IDs by scanning "extension.{id}.enabled" = false entries.
     */
    public List<String> getDisabledExtensionIds() {
        List<String> result = new ArrayList<>();
        for (Map.Entry<String, Object> entry : getSettings().entrySet()) {
            String key = entry.getKey();
            if (key.startsWith("extension.") && key.endsWith(".enabled")) {
                if (Boolean.FALSE.equals(entry.getValue())) {
                    String id = key.substring("extension.".length(), key.length() - ".enabled".length());
                    result.add(id);
                }
            }
        }
        return result;
    }

    /**
     * Get extension IDs whose tools are disabled by scanning "extension.{id}.toolsEnabled" = false entries.
     */
    public List<String> getToolsDisabledExtensionIds() {
        List<String> result = new ArrayList<>();
        for (Map.Entry<String, Object> entry : getSettings().entrySet()) {
            String key = entry.getKey();
            if (key.startsWith("extension.") && key.endsWith(".toolsEnabled")) {
                if (Boolean.FALSE.equals(entry.getValue())) {
                    String id = key.substring("extension.".length(), key.length() - ".toolsEnabled".length());
                    result.add(id);
                }
            }
        }
        return result;
    }

    /**
     * Get disabled server IDs by scanning "lsp.{id}.enabled" = false entries.
     */
    public List<String> getDisabledServerIds() {
        List<String> result = new ArrayList<>();
        for (Map.Entry<String, Object> entry : getSettings().entrySet()) {
            String key = entry.getKey();
            if (key.startsWith("lsp.") && key.endsWith(".enabled")) {
                if (Boolean.FALSE.equals(entry.getValue())) {
                    String id = key.substring("lsp.".length(), key.length() - ".enabled".length());
                    result.add(id);
                }
            }
        }
        return result;
    }

    public synchronized void setDisabledExtensionIds(List<String> ids) {
        // Remove only disabled entries (preserve explicitly enabled=true for default-disabled extensions)
        getSettings().entrySet().removeIf(e ->
                e.getKey().startsWith("extension.") && e.getKey().endsWith(".enabled")
                && Boolean.FALSE.equals(e.getValue()));
        // Write only disabled ones (enabled is the default)
        for (String id : ids) {
            getSettings().put("extension." + id + ".enabled", false);
        }
        save();
    }

    public boolean isExtensionExplicitlyEnabled(String extensionId) {
        Object value = get("extension." + extensionId + ".enabled");
        return Boolean.TRUE.equals(value);
    }

    public synchronized void setExtensionExplicitlyEnabled(String extensionId) {
        getSettings().put("extension." + extensionId + ".enabled", true);
        save();
    }

    public synchronized void setToolsDisabledExtensionIds(List<String> ids) {
        getSettings().entrySet().removeIf(e ->
                e.getKey().startsWith("extension.") && e.getKey().endsWith(".toolsEnabled")
                && Boolean.FALSE.equals(e.getValue()));
        for (String id : ids) {
            getSettings().put("extension." + id + ".toolsEnabled", false);
        }
        save();
    }

    public boolean isExtensionToolsExplicitlyEnabled(String extensionId) {
        Object value = get("extension." + extensionId + ".toolsEnabled");
        return Boolean.TRUE.equals(value);
    }

    public synchronized void setExtensionToolsExplicitlyEnabled(String extensionId) {
        getSettings().put("extension." + extensionId + ".toolsEnabled", true);
        save();
    }

    public synchronized void setDisabledServerIds(List<String> ids) {
        // Remove all existing lsp.*.enabled entries
        getSettings().entrySet().removeIf(e ->
                e.getKey().startsWith("lsp.") && e.getKey().endsWith(".enabled"));
        // Write only disabled ones (enabled is the default)
        for (String id : ids) {
            getSettings().put("lsp." + id + ".enabled", false);
        }
        save();
    }

    // ========== Trace entries ==========

    public Map<String, String> getTraceLevelEntries() {
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : getSettings().entrySet()) {
            if (entry.getKey().endsWith(".trace")) {
                result.put(entry.getKey(), String.valueOf(entry.getValue()));
            }
        }
        return result;
    }

    // ========== Workspace configuration providers ==========

    @SuppressWarnings("unchecked")
    public List<String> getIdeConfigurationProviderIds() {
        Object value = get("workspace.configuration.providers");
        if (value instanceof List) {
            return (List<String>) value;
        }
        return IdeConfigurationProviderRegistry.getInstance().getProviderIds();
    }

    public IdeConfigurationStrategy getIdeConfigurationStrategy() {
        String value = getString("workspace.configuration.strategy");
        if (value != null) {
            try {
                return IdeConfigurationStrategy.valueOf(value.toUpperCase().replace('-', '_'));
            } catch (IllegalArgumentException e) {
                LOG.warnf("Unknown workspace configuration strategy: %s, using FIRST_FOUND", value);
            }
        }
        return IdeConfigurationStrategy.FIRST_FOUND;
    }

    // ========== LSP trace (cached) ==========

    @Override
    public ServerTrace getLspTraceLevel(String serverId) {
        return lspTraceLevels.computeIfAbsent(serverId, id -> super.getLspTraceLevel(id));
    }

    @Override
    public void setLspTraceLevel(String serverId, ServerTrace level) {
        lspTraceLevels.put(serverId, level);
        super.setLspTraceLevel(serverId, level);
    }

    // ========== MCP trace ==========

    public ServerTrace getMcpTraceLevel() {
        ServerTrace cached = mcpTraceLevel;
        if (cached != null) {
            return cached;
        }
        cached = ServerTrace.fromValue(getString("mcp.trace"));
        mcpTraceLevel = cached;
        return cached;
    }

    public void setMcpTraceLevel(ServerTrace level) {
        mcpTraceLevel = level;
        set("mcp.trace", level.toString());
    }

    // ========== DAP trace (cached) ==========

    @Override
    public ServerTrace getDapTraceLevel(String serverId) {
        return dapTraceLevels.computeIfAbsent(serverId, id -> super.getDapTraceLevel(id));
    }

    @Override
    public void setDapTraceLevel(String serverId, ServerTrace level) {
        dapTraceLevels.put(serverId, level);
        super.setDapTraceLevel(serverId, level);
    }

    // ========== GitHub API token ==========

    /**
     * Personal access token used to authenticate GitHub API requests (releases lookup
     * for GitHub-based installers), raising the rate limit from 60/hour (unauthenticated)
     * to 5000/hour. Falls back to the {@code GITHUB_TOKEN} environment variable when unset.
     */
    public String getGithubToken() {
        String configured = getString("github.token");
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        String env = System.getenv("GITHUB_TOKEN");
        return env != null && !env.isBlank() ? env : null;
    }

    public void setGithubToken(String token) {
        set("github.token", token);
    }

    // ========== Runtime source ==========

    public RuntimeSource getRuntimeSource(String runtimeId) {
        return RuntimeSource.fromValue(getString("runtime." + runtimeId + ".source"));
    }

    public void setRuntimeSource(String runtimeId, RuntimeSource source) {
        set("runtime." + runtimeId + ".source", source.name().toLowerCase());
    }

    // ========== BSP trace (cached) ==========

    @Override
    public ServerTrace getBspTraceLevel(String serverId) {
        return bspTraceLevels.computeIfAbsent(serverId, id -> super.getBspTraceLevel(id));
    }

    @Override
    public void setBspTraceLevel(String serverId, ServerTrace level) {
        bspTraceLevels.put(serverId, level);
        super.setBspTraceLevel(serverId, level);
    }
}
