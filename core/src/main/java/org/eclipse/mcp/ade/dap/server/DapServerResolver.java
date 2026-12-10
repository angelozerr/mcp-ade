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
package org.eclipse.mcp.ade.dap.server;

import org.eclipse.mcp.ade.installer.InstallationStatus;
import org.eclipse.mcp.ade.lsp.server.LspServerConfig;
import org.eclipse.mcp.ade.server.ServerResolverBase;
import org.eclipse.mcp.ade.tools.ToolException;
import jakarta.enterprise.context.ApplicationScoped;

/**
 * Resolves DAP servers by ID with enabled-state checking.
 * Centralizes the logic for finding appropriate debug adapters.
 */
@ApplicationScoped
public class DapServerResolver extends ServerResolverBase {

    /**
     * Get an enabled DAP server config by ID.
     *
     * @param debuggerId the debug adapter ID
     * @return the enabled DAP server config
     * @throws ToolException if the adapter is not found or is disabled
     */
    public DapServerConfig getEnabledDapConfig(String debuggerId) {
        DapServerConfig config = application.getDapServerConfig(debuggerId);
        if (config == null) {
            throw new ToolException("Unknown debug adapter: " + debuggerId + ". Use list_debug_adapters to see available adapters.");
        }
        if (!isEnabled(config)) {
            throw new ToolException("Debug adapter '" + debuggerId + "' is disabled. Enable it in the admin UI before starting a debug session.");
        }
        return config;
    }

    /**
     * Returns true if the debug adapter or its runtime is not yet installed, meaning
     * starting a debug session may take a while (download + extract) before it can launch.
     */
    public boolean needsSetup(String debuggerId) {
        DapServerConfig dapConfig = application.getDapServerConfig(debuggerId);
        if (dapConfig == null || !isEnabled(dapConfig)) {
            return false;
        }
        var runtimeConfig = dapConfig.getRuntimeConfig();
        if (runtimeConfig != null && !isInstalled(runtimeConfig.getStatus())) {
            return true;
        }
        if (!isInstalled(dapConfig.getStatus())) {
            return true;
        }
        return needsTargetLspSetup(dapConfig);
    }

    /**
     * Debuggers that proxy through another LSP server declared via {@code contributes}
     * (e.g. java-debug routing through jdtls) trigger that LSP server's — and its runtime's —
     * installation deep inside the launch flow ({@code DapServer.prepareTargetLspServer}),
     * invisible to the checks above. Without this, a first debug session on such an adapter
     * runs synchronously (no task), blocking the caller for as long as the LSP/runtime download
     * takes instead of returning a pollable task.
     */
    private boolean needsTargetLspSetup(DapServerConfig dapConfig) {
        var contributes = dapConfig.getContributes();
        if (contributes == null || contributes.getContributions() == null || contributes.getContributions().isEmpty()) {
            return false;
        }
        String targetLspId = contributes.getContributions().keySet().iterator().next();
        LspServerConfig lspConfig = application.getLspServerConfig(targetLspId);
        if (lspConfig == null) {
            return false;
        }
        var lspRuntimeConfig = lspConfig.getRuntimeConfig();
        if (lspRuntimeConfig != null && !isInstalled(lspRuntimeConfig.getStatus())) {
            return true;
        }
        return !isInstalled(lspConfig.getStatus());
    }

    private static boolean isInstalled(InstallationStatus status) {
        return status == InstallationStatus.INSTALLED || status == InstallationStatus.ALREADY_INSTALLED;
    }
}
