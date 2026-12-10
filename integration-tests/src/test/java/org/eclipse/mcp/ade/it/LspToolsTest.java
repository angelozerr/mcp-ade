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

import org.eclipse.mcp.ade.extension.ExtensionRegistry;
import org.eclipse.mcp.ade.lsp.server.LspServerConfig;
import org.eclipse.mcp.ade.utils.UriUtils;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.net.URL;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LspToolsTest {

    @Inject
    ExtensionRegistry extensionRegistry;

    private String cwd;
    private String testFileUri;
    private String testErrorFileUri;
    private String testTxtFileUri;
    private final List<String> disabledServerIds = new ArrayList<>();

    @BeforeAll
    void setUp() throws Exception {
        Awaitility.setDefaultTimeout(Duration.ofSeconds(120));

        // Disable all real LSP servers — only mock-lsp should be active
        for (LspServerConfig config : extensionRegistry.getAllLspServerConfigs()) {
            String serverId = config.getServerId();
            if (!"mock-lsp".equals(serverId) && extensionRegistry.isServerEnabled(serverId)) {
                extensionRegistry.disableServer(serverId);
                disabledServerIds.add(serverId);
            }
        }

        URL url = Thread.currentThread().getContextClassLoader().getResource("test-workspace");
        assertNotNull(url, "test-workspace directory not found on classpath");
        Path workspacePath = Path.of(url.toURI());
        cwd = workspacePath.toString();
        testFileUri = UriUtils.toFileUriString(workspacePath.resolve("test.xml").toUri());
        testErrorFileUri = UriUtils.toFileUriString(workspacePath.resolve("test-error.xml").toUri());
        testTxtFileUri = UriUtils.toFileUriString(workspacePath.resolve("test.txt").toUri());
    }

    @AfterAll
    void tearDown() {
        for (String serverId : disabledServerIds) {
            extensionRegistry.enableServer(serverId);
        }
    }

    @Test
    void getDiagnostics() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("get_diagnostics", Map.of(
                            "cwd", cwd,
                            "uri", testErrorFileUri
                    ), response -> {
                        assertFalse(response.isError());
                        String text = response.firstContent().asText().text();
                        assertNotNull(text);
                        assertFalse(text.isEmpty(), "Expected diagnostics for malformed XML");
                    })
                    .thenAssertResults();
        }
    }

    @Test
    void getDocumentSymbols() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("get_document_symbols", Map.of(
                            "cwd", cwd,
                            "uri", testFileUri
                    ), response -> {
                        assertFalse(response.isError());
                        String text = response.firstContent().asText().text();
                        assertNotNull(text);
                        assertTrue(text.contains("catalog"), "Symbols should contain root element 'catalog'");
                    })
                    .thenAssertResults();
        }
    }

    @Test
    void getCompletions() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("get_completions", Map.of(
                            "cwd", cwd,
                            "uri", testFileUri,
                            "line", 5,
                            "character", 2,
                            "maxResults", 10
                    ), response -> {
                        String text = response.firstContent().asText().text();
                        assertFalse(response.isError(), "Tool returned error: " + text);
                        assertNotNull(text);
                    })
                    .thenAssertResults();
        }
    }

    @Test
    void formatDocument() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("format_document", Map.of(
                            "cwd", cwd,
                            "uri", testFileUri,
                            "tabSize", 2,
                            "insertSpaces", true
                    ), response -> {
                        assertFalse(response.isError());
                    })
                    .thenAssertResults();
        }
    }

    @Test
    void getHoverInfo() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("get_hover_info", Map.of(
                            "cwd", cwd,
                            "uri", testFileUri,
                            "line", 3,
                            "character", 5
                    ), response -> {
                        assertFalse(response.isError());
                    })
                    .thenAssertResults();
        }
    }

    @Test
    void openAndCloseDocument() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("open_document", Map.of(
                            "cwd", cwd,
                            "uri", testFileUri
                    ), response -> {
                        assertFalse(response.isError());
                        String text = response.firstContent().asText().text();
                        assertTrue(text.contains("Opened"), "Expected 'Opened' in response");
                    })
                    .thenAssertResults();
        }

        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("close_document", Map.of(
                            "cwd", cwd,
                            "uri", testFileUri
                    ), response -> {
                        assertFalse(response.isError());
                    })
                    .thenAssertResults();
        }
    }

    @Test
    void rename() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("rename", Map.of(
                            "cwd", cwd,
                            "uri", testFileUri,
                            "line", 1,
                            "character", 1,
                            "newName", "library"
                    ), response -> {
                        assertFalse(response.isError());
                    })
                    .thenAssertResults();
        }
    }

    @Test
    void findReferences() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("find_references", Map.of(
                            "cwd", cwd,
                            "uri", testFileUri,
                            "line", 2,
                            "character", 3
                    ), response -> {
                        assertFalse(response.isError());
                    })
                    .thenAssertResults();
        }
    }

    @Test
    void findReferencesBySymbolName() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("find_references", Map.of(
                            "cwd", cwd,
                            "symbolName", "greet"
                    ), response -> {
                        assertFalse(response.isError());
                        String text = response.firstContent().asText().text();
                        assertNotNull(text);
                    })
                    .thenAssertResults();
        }
    }

    @Test
    void getHoverInfoBySymbolName() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("get_hover_info", Map.of(
                            "cwd", cwd,
                            "symbolName", "Greeter"
                    ), response -> {
                        assertFalse(response.isError());
                        String text = response.firstContent().asText().text();
                        assertNotNull(text);
                    })
                    .thenAssertResults();
        }
    }

    @Test
    void getCodeActions() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("get_code_actions", Map.of(
                            "cwd", cwd,
                            "uri", testErrorFileUri,
                            "line", 2,
                            "character", 3
                    ), response -> {
                        assertFalse(response.isError());
                    })
                    .thenAssertResults();
        }
    }

    // --- Mock LSP server tests ---

    @Test
    void searchWorkspaceSymbolsWithMock() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("search_workspace_symbols", Map.of(
                            "cwd", cwd,
                            "query", "Greeter"
                    ), response -> {
                        assertFalse(response.isError());
                        String text = response.firstContent().asText().text();
                        assertNotNull(text);
                        assertTrue(text.contains("Greeter"), "Should find 'Greeter' symbol");
                    })
                    .thenAssertResults();
        }
    }

    @Test
    void searchWorkspaceSymbolsFilterByKind() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("search_workspace_symbols", Map.of(
                            "cwd", cwd,
                            "query", "",
                            "kind", "Method"
                    ), response -> {
                        assertFalse(response.isError());
                        String text = response.firstContent().asText().text();
                        assertNotNull(text);
                        assertTrue(text.contains("greet") || text.contains("main"),
                                "Should contain method symbols");
                    })
                    .thenAssertResults();
        }
    }

    @Test
    void findReferencesBySymbolNameWithMock() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("find_references", Map.of(
                            "cwd", cwd,
                            "symbolName", "greet"
                    ), response -> {
                        assertFalse(response.isError());
                        String text = response.firstContent().asText().text();
                        assertNotNull(text);
                    })
                    .thenAssertResults();
        }
    }

    @Test
    void getHoverInfoBySymbolNameWithMock() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("get_hover_info", Map.of(
                            "cwd", cwd,
                            "symbolName", "Greeter"
                    ), response -> {
                        assertFalse(response.isError());
                        String text = response.firstContent().asText().text();
                        assertNotNull(text);
                    })
                    .thenAssertResults();
        }
    }

    @Test
    void findReferencesWithEnclosingSymbol() {
        try (var client = McpTestClients.newConnectedSseClient()) {
            client.when()
                    .toolsCall("find_references", Map.of(
                            "cwd", cwd,
                            "uri", testTxtFileUri,
                            "line", 2,
                            "character", 4,
                            "includeEnclosingSymbol", true
                    ), response -> {
                        assertFalse(response.isError());
                        String text = response.firstContent().asText().text();
                        assertNotNull(text);
                        assertTrue(text.contains("\"in\""), "Response should contain enclosing symbol info ('in' field)");
                    })
                    .thenAssertResults();
        }
    }
}
