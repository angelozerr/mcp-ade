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
package org.eclipse.mcp.ade.security;

import io.quarkus.runtime.StartupEvent;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.mcp.ade.PathManager;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;

/**
 * Generates, persists and validates the bearer token required to access the
 * admin REST/WebSocket API and the MCP endpoint (see {@link SecurityFilters}).
 * <p>
 * The token is created once on first startup and stored in the MCP ADE home
 * directory with owner-only permissions. It is never written to logs.
 */
@ApplicationScoped
public class AdminAuthService {

    private static final Logger LOG = Logger.getLogger(AdminAuthService.class);
    private static final String TOKEN_FILE_NAME = "admin.token";
    private static final int TOKEN_BYTES = 32;

    @Inject
    PathManager pathManager;

    private volatile byte[] tokenBytes;

    void onStart(@Observes StartupEvent event) {
        try {
            Path tokenFile = getTokenFile();
            Files.createDirectories(tokenFile.getParent());
            if (Files.exists(tokenFile)) {
                String existing = Files.readString(tokenFile, StandardCharsets.US_ASCII).trim();
                if (!existing.isEmpty()) {
                    tokenBytes = existing.getBytes(StandardCharsets.US_ASCII);
                    restrictPermissions(tokenFile);
                    return;
                }
            }
            generateAndStoreToken(tokenFile);
        } catch (IOException e) {
            throw new IllegalStateException("Unable to initialize the admin authentication token", e);
        }
    }

    private void generateAndStoreToken(Path tokenFile) throws IOException {
        byte[] raw = new byte[TOKEN_BYTES];
        new SecureRandom().nextBytes(raw);
        String encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);

        Path tmp = Files.createTempFile(tokenFile.getParent(), TOKEN_FILE_NAME, ".tmp");
        try {
            restrictPermissions(tmp);
            Files.writeString(tmp, encoded, StandardCharsets.US_ASCII);
            restrictPermissions(tmp);
            try {
                Files.move(tmp, tokenFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, tokenFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
        restrictPermissions(tokenFile);
        tokenBytes = encoded.getBytes(StandardCharsets.US_ASCII);

        LOG.infof("Generated an admin authentication token at %s. " +
                        "This token is required to access the admin console, the CLI and the MCP endpoint. " +
                        "It is not written to the log.",
                tokenFile);
    }

    private void restrictPermissions(Path file) {
        try {
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
                return;
            }
            AclFileAttributeView aclView = Files.getFileAttributeView(file, AclFileAttributeView.class);
            if (aclView != null) {
                UserPrincipal owner = Files.getOwner(file);
                AclEntry ownerOnly = AclEntry.newBuilder()
                        .setType(AclEntryType.ALLOW)
                        .setPrincipal(owner)
                        .setPermissions(AclEntryPermission.values())
                        .build();
                aclView.setAcl(List.of(ownerOnly));
            }
        } catch (IOException | UnsupportedOperationException e) {
            LOG.warnf("Could not restrict permissions on %s: %s", file, e.getMessage());
        }
    }

    /**
     * Path to the file holding the generated admin token (same path reported in the
     * startup log). Exposed publicly so in-process {@code @QuarkusTest} integration
     * tests can read the real token and authenticate exactly like a real client would,
     * instead of needing a test-only auth bypass.
     */
    public Path getTokenFile() {
        return pathManager.getMcpAdeRoot().resolve(TOKEN_FILE_NAME);
    }

    /**
     * Validates the request against the admin token. The token may be supplied
     * either as {@code Authorization: Bearer <token>} (used by the CLI and the
     * admin console's fetch calls) or, only for the WebSocket upgrade path,
     * as a {@code token} query parameter (browsers cannot set custom headers
     * during a WebSocket handshake).
     */
    public boolean isAuthorized(RoutingContext rc, boolean allowQueryParam) {
        String header = rc.request().getHeader("Authorization");
        String candidate = null;
        if (header != null && header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            candidate = header.substring(7).trim();
        } else if (allowQueryParam) {
            candidate = rc.request().getParam("token");
        }
        return isValidToken(candidate);
    }

    /**
     * Validates a raw token value directly. Used by {@link #isAuthorized} and,
     * as defense in depth, by {@code AdminWebSocketEndpoint} itself (the
     * Jakarta WebSocket handshake for {@code /api/admin/ws} is also expected
     * to be rejected upstream by {@link SecurityFilters}, but WebSocket
     * container internals vary enough across implementations that the
     * endpoint re-checks the token from the handshake query string).
     */
    public boolean isValidToken(String candidate) {
        byte[] expected = tokenBytes;
        if (expected == null || candidate == null || candidate.isEmpty()) {
            return false;
        }
        byte[] candidateBytes = candidate.getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(candidateBytes, expected);
    }
}
