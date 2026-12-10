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
package org.eclipse.mcp.ade.it;

import io.quarkiverse.mcp.server.test.McpAssured;
import jakarta.enterprise.inject.spi.CDI;
import org.eclipse.mcp.ade.security.AdminAuthService;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * {@code /mcp} now requires the admin bearer token (see {@link org.eclipse.mcp.ade.security.SecurityFilters}),
 * so every {@code @QuarkusTest} that connects an MCP client must authenticate exactly like a real
 * client would. CDI is active for the whole lifetime of a {@code @QuarkusTest} run, so reading the
 * token through the injected {@link AdminAuthService} here is safe (unlike a static CDI lookup
 * reached from plain, non-Quarkus-managed code).
 */
final class McpTestClients {

    private McpTestClients() {
    }

    static McpAssured.McpSseTestClient newConnectedSseClient() {
        return McpAssured.newSseClient().setBearerToken(adminToken()).build().connect();
    }

    private static String adminToken() {
        Path tokenFile = CDI.current().select(AdminAuthService.class).get().getTokenFile();
        try {
            return Files.readString(tokenFile, StandardCharsets.US_ASCII).trim();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read admin token at " + tokenFile, e);
        }
    }
}
