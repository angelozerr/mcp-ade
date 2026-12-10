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
package org.eclipse.mcp.ade.admin.dto;

import io.quarkus.runtime.annotations.RegisterForReflection;
import org.jboss.logging.Logger;

/**
 * Common error response format for all admin endpoints (LSP, DAP, MCP).
 * <p>
 * {@link #fromException(Exception)} is for <em>unexpected</em>, unhandled exceptions:
 * the client only ever sees a short, generic message (finding L-05 — exception
 * messages and stack traces can leak internal paths/implementation details that aid
 * reconnaissance). The full exception, including the stack trace, is always logged
 * server-side at ERROR level instead.
 * <p>
 * Deliberate, user-facing validation errors (e.g. a caller-thrown
 * {@code IllegalArgumentException} with a safe, crafted message) should keep using
 * the {@link #ErrorResponse(String)} constructor directly with that message — they
 * are not exception internals and are safe to show as-is.
 */
@RegisterForReflection
public class ErrorResponse {

    private static final Logger LOG = Logger.getLogger(ErrorResponse.class);

    public String message;      // Short error message (first line)
    public String type;         // Exception type, simple name only (e.g. NullPointerException)
    public String stackTrace;   // Never populated for unexpected exceptions (see fromException); kept for DTO compatibility

    public ErrorResponse(String message, String type, String stackTrace) {
        this.message = message;
        this.type = type;
        this.stackTrace = stackTrace;
    }

    /**
     * Create a client-safe ErrorResponse from an unexpected, unhandled exception.
     * The exception's real message and stack trace are logged server-side only;
     * the client receives a short, generic message plus the exception's simple
     * class name — never {@code e.getMessage()} or a stack trace.
     */
    public static ErrorResponse fromException(Exception e) {
        LOG.error("Unhandled exception in admin endpoint", e);

        String simpleType = e.getClass().getSimpleName();
        return new ErrorResponse(
            "Internal error processing request (" + simpleType + ")",
            simpleType,
            ""
        );
    }

    // Legacy constructor for backward compatibility
    public ErrorResponse(String error) {
        this.message = error;
        this.type = "Error";
        this.stackTrace = "";
    }
}
