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
package org.eclipse.mcp.ade.lsp.tools;

import org.eclipse.mcp.ade.security.PathPolicy;
import org.eclipse.mcp.ade.tools.ToolException;
import org.eclipse.lsp4j.*;
import org.eclipse.lsp4j.jsonrpc.messages.Either;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Applies LSP TextEdits and WorkspaceEdits to files on disk.
 * <p>
 * Every file operation here is driven by a client-supplied URI (from an LSP
 * tool call or a server-produced WorkspaceEdit). Before touching the
 * filesystem, each target URI is required to resolve inside the calling
 * tool's {@code cwd} (workspace root, already required as an argument by
 * every file-mutating MCP tool) via {@link PathPolicy#requireFileUriContained},
 * preventing an authenticated-but-untrusted MCP client from reading/writing/
 * moving/deleting arbitrary files outside the workspace it claims to operate
 * on (CWE-22/CWE-73). The root is taken from the caller rather than looked up
 * from the live {@code Application}/workspace registry so this class stays a
 * plain, container-independent utility (testable with a plain temp directory,
 * no CDI/Quarkus context required).
 */
public final class TextEditApplier {

    private TextEditApplier() {
    }

    /**
     * Apply a list of TextEdits to a file on disk.
     *
     * @param cwd     the workspace root the operation is confined to
     * @param fileUri the file URI
     * @param edits   the text edits to apply
     * @return the number of edits applied
     */
    public static int applyTextEdits(String cwd, String fileUri, List<? extends TextEdit> edits) {
        if (edits == null || edits.isEmpty()) {
            return 0;
        }

        Path filePath = resolveContainedPath(cwd, fileUri);
        String content;
        try {
            content = Files.readString(filePath, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ToolException("Failed to read file: " + fileUri, e);
        }

        String result = applyEditsToContent(content, edits);

        try {
            Files.writeString(filePath, result, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ToolException("Failed to write file: " + fileUri, e);
        }

        return edits.size();
    }

    /**
     * Apply a WorkspaceEdit to files on disk.
     *
     * @param cwd  the workspace root the operation is confined to
     * @param edit the workspace edit
     * @return summary of applied changes (file URI -> number of edits)
     */
    public static Map<String, Integer> applyWorkspaceEdit(String cwd, WorkspaceEdit edit) {
        Map<String, Integer> summary = new LinkedHashMap<>();

        if (edit.getDocumentChanges() != null) {
            for (Either<TextDocumentEdit, ResourceOperation> change : edit.getDocumentChanges()) {
                if (change.isLeft()) {
                    TextDocumentEdit docEdit = change.getLeft();
                    String uri = docEdit.getTextDocument().getUri();
                    List<TextEdit> textEdits = new ArrayList<>();
                    for (Either<TextEdit, SnippetTextEdit> te : docEdit.getEdits()) {
                        if (te.isLeft()) {
                            textEdits.add(te.getLeft());
                        }
                    }
                    int count = applyTextEdits(cwd, uri, textEdits);
                    summary.put(uri, count);
                } else {
                    applyResourceOperation(cwd, change.getRight(), summary);
                }
            }
        } else if (edit.getChanges() != null) {
            for (Map.Entry<String, List<TextEdit>> entry : edit.getChanges().entrySet()) {
                int count = applyTextEdits(cwd, entry.getKey(), entry.getValue());
                summary.put(entry.getKey(), count);
            }
        }

        return summary;
    }

    private static void applyResourceOperation(String cwd, ResourceOperation operation, Map<String, Integer> summary) {
        try {
            if (operation instanceof RenameFile renameFile) {
                Path oldPath = resolveContainedPath(cwd, renameFile.getOldUri());
                Path newPath = resolveContainedPath(cwd, renameFile.getNewUri());
                Files.createDirectories(newPath.getParent());
                Files.move(oldPath, newPath);
                summary.put(renameFile.getNewUri(), 1);
            } else if (operation instanceof CreateFile createFile) {
                Path path = resolveContainedPath(cwd, createFile.getUri());
                Files.createDirectories(path.getParent());
                if (!Files.exists(path)) {
                    Files.createFile(path);
                }
                summary.put(createFile.getUri(), 1);
            } else if (operation instanceof DeleteFile deleteFile) {
                Path path = resolveContainedPath(cwd, deleteFile.getUri());
                Files.deleteIfExists(path);
                summary.put(deleteFile.getUri(), 1);
            }
        } catch (IOException e) {
            throw new ToolException("Failed to apply resource operation: " + operation, e);
        }
    }

    /**
     * Resolves a client-supplied file:// URI to a filesystem path, asserting it
     * falls within the given workspace root.
     *
     * @throws ToolException if {@code cwd} is blank, the URI is not a
     *                        {@code file://} URI, or it escapes {@code cwd}.
     */
    private static Path resolveContainedPath(String cwd, String fileUri) {
        if (cwd == null || cwd.isBlank()) {
            throw new ToolException("Cannot apply file operation: missing workspace root (cwd) for " + fileUri);
        }
        URI uri = URI.create(fileUri);
        try {
            return PathPolicy.requireFileUriContained(uri, List.of(Path.of(cwd)));
        } catch (SecurityException e) {
            throw new ToolException(e.getMessage(), e);
        }
    }

    /**
     * Apply text edits to a string content and return the modified content.
     * Edits are applied in reverse order (bottom-to-top) to preserve positions.
     */
    static String applyEditsToContent(String content, List<? extends TextEdit> edits) {
        int[] lineOffsets = computeLineOffsets(content);

        List<? extends TextEdit> sortedEdits = new ArrayList<>(edits);
        sortedEdits.sort((a, b) -> {
            int lineCmp = Integer.compare(b.getRange().getStart().getLine(), a.getRange().getStart().getLine());
            if (lineCmp != 0) return lineCmp;
            return Integer.compare(b.getRange().getStart().getCharacter(), a.getRange().getStart().getCharacter());
        });

        StringBuilder sb = new StringBuilder(content);
        for (TextEdit edit : sortedEdits) {
            int startOffset = positionToOffset(lineOffsets, edit.getRange().getStart(), content.length());
            int endOffset = positionToOffset(lineOffsets, edit.getRange().getEnd(), content.length());
            sb.replace(startOffset, endOffset, edit.getNewText() != null ? edit.getNewText() : "");
        }

        return sb.toString();
    }

    private static int[] computeLineOffsets(String content) {
        List<Integer> offsets = new ArrayList<>();
        offsets.add(0);
        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (c == '\n') {
                offsets.add(i + 1);
            } else if (c == '\r') {
                if (i + 1 < content.length() && content.charAt(i + 1) == '\n') {
                    i++;
                }
                offsets.add(i + 1);
            }
        }
        return offsets.stream().mapToInt(Integer::intValue).toArray();
    }

    private static int positionToOffset(int[] lineOffsets, Position position, int contentLength) {
        int line = position.getLine();
        if (line < 0) return 0;
        if (line >= lineOffsets.length) return contentLength;
        int offset = lineOffsets[line] + position.getCharacter();
        return Math.min(offset, contentLength);
    }
}
