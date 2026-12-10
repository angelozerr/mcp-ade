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

import io.quarkus.vertx.http.runtime.filters.Filters;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.URISyntaxException;

/**
 * Single cross-cutting gate for every HTTP/WebSocket entry point exposed by
 * the server: the MCP endpoint ({@code /mcp/**}), the admin REST API and
 * WebSocket ({@code /api/admin/**}) and the admin console static assets
 * ({@code /admin/**}).
 * <p>
 * This is registered as a Vert.x route filter so it runs ahead of JAX-RS
 * resource dispatch, the MCP server's own routes and the WebSocket upgrade
 * handshake alike - none of those are reachable without a valid admin token.
 * Static console assets are left unauthenticated (they contain no secrets)
 * but still receive hardened security headers; the UI itself prompts for the
 * token and attaches it to every API call it makes.
 * <p>
 * Authentication can be turned off entirely via {@code mcp.admin.security.enabled=false},
 * for local {@code quarkus:dev} iteration only (see {@code %dev.} override in
 * {@code application.properties}); a packaged/prod run ignores that override
 * and stays authenticated unless this property is set explicitly, which is
 * loudly logged at startup either way so it is never silently insecure.
 */
@ApplicationScoped
public class SecurityFilters {

    private static final Logger LOG = Logger.getLogger(SecurityFilters.class);

    /** Runs ahead of static resource handling, CORS and body parsing. */
    private static final int FILTER_PRIORITY = 300;

    private static final String MCP_PREFIX = "/mcp";
    private static final String API_ADMIN_PREFIX = "/api/admin";
    private static final String ADMIN_WS_PATH = "/api/admin/ws";
    private static final String CONSOLE_PREFIX = "/admin";

    @Inject
    AdminAuthService authService;

    /**
     * WARNING - DEV MODE ONLY. {@code false} disables every check in this
     * class (token + Origin). The only place this project sets it to
     * {@code false} is the {@code %dev.} (quarkus:dev-only) override in
     * {@code application.properties} - never set the base
     * {@code mcp.admin.security.enabled} key to {@code false} directly, and
     * never outside local development. Disabling is always logged loudly at
     * startup in {@link #setup} regardless of how it was set.
     */
    @ConfigProperty(name = "mcp.admin.security.enabled", defaultValue = "true")
    boolean securityEnabled;

    void setup(@Observes Filters filters) {
        if (!securityEnabled) {
            LOG.warn("mcp.admin.security.enabled=false: the admin token is NOT required for /mcp or " +
                    "/api/admin/**. This must never be set outside local development.");
        }
        filters.register(this::handle, FILTER_PRIORITY);
    }

    private void handle(RoutingContext rc) {
        String path = rc.normalizedPath();

        if (isConsoleOrApi(path)) {
            applySecurityHeaders(rc);
        }

        if (!requiresAuthentication(path) || !securityEnabled) {
            rc.next();
            return;
        }

        boolean allowQueryParamToken = ADMIN_WS_PATH.equals(path);
        if (!authService.isAuthorized(rc, allowQueryParamToken)) {
            LOG.warnf("Rejected unauthenticated request to %s from %s", path, rc.request().remoteAddress());
            rc.response()
                    .setStatusCode(401)
                    .putHeader("Content-Type", "application/json")
                    .putHeader("WWW-Authenticate", "Bearer")
                    .end("{\"error\":\"unauthorized\",\"message\":" +
                            "\"A valid admin token is required (see the admin.token file in the MCP ADE home directory).\"}");
            return;
        }

        if (!isSafeOrigin(rc)) {
            LOG.warnf("Rejected cross-origin request to %s from origin %s", path, rc.request().getHeader("Origin"));
            rc.response()
                    .setStatusCode(403)
                    .putHeader("Content-Type", "application/json")
                    .end("{\"error\":\"forbidden\",\"message\":\"Cross-origin request rejected\"}");
            return;
        }

        rc.next();
    }

    private boolean isConsoleOrApi(String path) {
        return path.startsWith(CONSOLE_PREFIX) || path.startsWith(API_ADMIN_PREFIX);
    }

    private boolean requiresAuthentication(String path) {
        return path.equals(MCP_PREFIX) || path.startsWith(MCP_PREFIX + "/")
                || path.startsWith(API_ADMIN_PREFIX);
    }

    /**
     * Rejects cross-origin browser requests (CSRF/WebSocket hijacking defense).
     * Non-browser clients (CLI, MCP clients) do not send an {@code Origin}
     * header and are unaffected.
     */
    private boolean isSafeOrigin(RoutingContext rc) {
        String origin = rc.request().getHeader("Origin");
        if (origin == null || origin.isEmpty()) {
            return true;
        }
        String host = rc.request().getHeader("Host");
        if (host == null) {
            return false;
        }
        try {
            URI originUri = new URI(origin);
            String originAuthority = originUri.getAuthority();
            return originAuthority != null && host.equalsIgnoreCase(originAuthority);
        } catch (URISyntaxException e) {
            return false;
        }
    }

    private void applySecurityHeaders(RoutingContext rc) {
        rc.response()
                .putHeader("X-Content-Type-Options", "nosniff")
                .putHeader("X-Frame-Options", "DENY")
                .putHeader("Referrer-Policy", "no-referrer")
                .putHeader("Cache-Control", "no-store")
                .putHeader("Content-Security-Policy",
                        "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; " +
                                "img-src 'self' data:; connect-src 'self' ws: wss:; object-src 'none'; " +
                                "base-uri 'none'; frame-ancestors 'none'");
    }
}
