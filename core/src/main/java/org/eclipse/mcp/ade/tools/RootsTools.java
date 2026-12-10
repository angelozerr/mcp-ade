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
package org.eclipse.mcp.ade.tools;

import org.eclipse.mcp.ade.Application;
import org.eclipse.mcp.ade.workspace.Workspace;
import io.quarkiverse.mcp.server.Root;
import io.quarkiverse.mcp.server.Roots;
import io.quarkiverse.mcp.server.Tool;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * MCP tools for working with client roots.
 *
 * NOTE: MCP Roots are DEPRECATED in the latest spec draft.
 * Migration path: use cwd parameter in tools instead.
 * This class is kept for backward compatibility.
 */
@ApplicationScoped
public class RootsTools {

    private static final Logger LOG = Logger.getLogger(RootsTools.class);

    @Inject
    Application application;

    @Tool(description = "List workspace roots from the MCP client (deprecated, use cwd).")
    public String listRoots(Roots roots) {
        if (!roots.isSupported()) {
            return "MCP Roots not supported by this client. Use cwd parameter instead.";
        }

        try {
            List<Root> rootList = roots.listAndAwait();

            if (rootList.isEmpty()) {
                return "No workspace roots configured in client";
            }

            StringBuilder result = new StringBuilder("Client workspace roots:\n");
            for (Root root : rootList) {
                result.append(String.format("- %s: %s\n",
                    root.name() != null ? root.name() : "Unnamed",
                    root.uri()));
            }

            return result.toString();

        } catch (Exception e) {
            LOG.error("Failed to list roots", e);
            throw new ToolException("Failed to list roots: " + e.getMessage(), e);
        }
    }

    @Tool(description = "Initialize workspaces from MCP client roots (deprecated, use cwd).")
    public String initializeAllRoots(Roots roots) {
        if (!roots.isSupported()) {
            return "MCP Roots not supported by this client. Use initialize_workspace with cwd parameter instead.";
        }

        try {
            List<Root> rootList = roots.listAndAwait();

            if (rootList.isEmpty()) {
                return "No workspace roots to initialize";
            }

            StringBuilder result = new StringBuilder("Initializing workspaces from roots:\n\n");
            int successCount = 0;
            int errorCount = 0;

            for (Root root : rootList) {
                try {
                    URI rootUri = validateClientRootUri(root.uri());
                    // Audit log: a new workspace root opened on the strength of a
                    // client-supplied MCP root is a security-relevant event.
                    LOG.infof("Opening workspace from MCP client root: name=%s uri=%s", root.name(), rootUri);

                    Workspace workspace = application.getOrCreateWorkspace(rootUri);

                    result.append(String.format("✓ %s: initialized with %d language servers\n",
                        root.name() != null ? root.name() : rootUri.toString(),
                        workspace.getLspServers().size()));
                    successCount++;

                } catch (Exception e) {
                    LOG.warnf("Rejected MCP client root '%s': %s", root.uri(), e.getMessage());
                    result.append(String.format("✗ %s: %s\n",
                        root.name() != null ? root.name() : root.uri(),
                        e.getMessage()));
                    errorCount++;
                }
            }

            result.append(String.format("\nSummary: %d initialized, %d errors", successCount, errorCount));
            return result.toString();

        } catch (Exception e) {
            LOG.error("Failed to initialize roots", e);
            throw new ToolException("Failed to initialize roots: " + e.getMessage(), e);
        }
    }

    /**
     * Validates an MCP client-supplied root before it is allowed to open a new
     * workspace. Client {@code roots} are trusted as authorization for which
     * directories get a language server pointed at them, so at minimum we
     * require a well-formed {@code file://} URI to an existing, pre-existing
     * directory and reject {@code ..} traversal in the raw, unresolved value.
     * <p>
     * This does not implement user-approval UX (no UI hook at this MCP-tool
     * layer) — a client can still point at any directory the server process
     * can read. Full approval should be added at the admin-console layer.
     *
     * @throws ToolException if the root is missing, malformed, not a
     *                        {@code file://} URI, contains {@code ..}, or does
     *                        not resolve to an existing directory.
     */
    private static URI validateClientRootUri(String rawUri) {
        if (rawUri == null || rawUri.isBlank()) {
            throw new ToolException("Root URI must not be empty");
        }
        if (rawUri.contains("..")) {
            throw new ToolException("Root URI must not contain '..': " + rawUri);
        }
        URI uri;
        try {
            uri = URI.create(rawUri);
        } catch (IllegalArgumentException e) {
            throw new ToolException("Invalid root URI: " + rawUri, e);
        }
        if (uri.getScheme() == null || !uri.getScheme().equalsIgnoreCase("file")) {
            throw new ToolException("Only file:// root URIs are supported: " + rawUri);
        }
        Path path;
        try {
            path = Path.of(uri).toAbsolutePath().normalize();
        } catch (Exception e) {
            throw new ToolException("Invalid file root URI: " + rawUri, e);
        }
        if (!Files.isDirectory(path)) {
            throw new ToolException("Root path does not exist or is not a directory: " + path);
        }
        return uri;
    }
}
