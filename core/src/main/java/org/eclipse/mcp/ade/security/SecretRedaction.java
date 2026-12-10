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

import java.util.Locale;

/**
 * Single shared predicate for deciding whether an environment variable or settings key name
 * likely holds a secret (token, password, API key, etc.) and must therefore be redacted before
 * being shown in the admin console. Used by both the environment and settings admin resources so
 * the same name is never redacted by one endpoint and leaked in cleartext by the other.
 */
public final class SecretRedaction {

    private SecretRedaction() {
    }

    public static boolean isSensitiveName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains("token") || lower.contains("secret") || lower.contains("password")
                || lower.contains("passwd") || lower.contains("credential") || lower.contains("key")
                || lower.contains("auth");
    }
}
