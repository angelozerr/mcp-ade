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

import io.quarkiverse.mcp.server.ToolCallException;

import java.util.concurrent.CompletionException;

/**
 * Business-logic error from a tool implementation. Extends {@link ToolCallException} so that
 * both the synchronous {@code @Tool} path and the MCP Tasks framework (which otherwise discards
 * the message of any exception it doesn't specifically recognize, replacing it with a bare
 * "Internal error") surface this exception's message to the calling agent.
 */
public class ToolException extends ToolCallException {

    public ToolException(String message) {
        super(message);
    }

    public ToolException(String message, Throwable cause) {
        super(message, cause);
    }

    public static String resolveErrorMessage(Throwable ex) {
        Throwable cause = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
        return cause.getMessage();
    }

    public static <T> T rethrow(Throwable ex) {
        Throwable cause = ex instanceof CompletionException && ex.getCause() != null ? ex.getCause() : ex;
        if (cause instanceof ToolException te) {
            throw te;
        }
        throw new ToolException(cause.getMessage(), cause);
    }
}
