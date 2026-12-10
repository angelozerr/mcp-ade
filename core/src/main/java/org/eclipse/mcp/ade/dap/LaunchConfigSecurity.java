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
package org.eclipse.mcp.ade.dap;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Adapter-agnostic defense-in-depth check applied to DAP launch/attach configurations.
 * <p>
 * A DAP launch configuration is effectively "code": fields such as JVM agent options,
 * an alternate runtime executable, or environment variables that hijack dynamic-library
 * loading can be used to achieve code execution beyond what the normal "debug my program"
 * use case needs. Callers of this API have already authenticated (see the admin bearer
 * token filter), so this is not an authentication control - it is a visible, explicit
 * opt-in required for a small set of genuinely escalation-prone fields, so that normal
 * debugging (mainClass/program/args/cwd/plain vmArgs like "-Xmx512m") keeps working
 * completely unmodified.
 */
public final class LaunchConfigSecurity {

    /**
     * Top-level boolean flag that must be explicitly set to {@code true} in the launch
     * configuration for it to be accepted when it contains an escalation-prone field.
     */
    public static final String ALLOW_ADVANCED_OPTIONS = "allowAdvancedOptions";

    private static final String[] VM_AGENT_FLAGS = {
            "-javaagent:", "-xbootclasspath", "-agentlib:", "-agentpath:"
    };

    // Common, legitimate debug-adapter runtime executables. Anything else configured via
    // runtimeExecutable is treated as pointing "somewhere other than the expected interpreter".
    private static final Set<String> KNOWN_RUNTIME_EXECUTABLES = Set.of(
            "java", "javaw", "node", "node.exe", "python", "python3", "python.exe",
            "dotnet", "dotnet.exe", "go", "go.exe", "ruby", "ruby.exe"
    );

    private static final Set<String> SENSITIVE_ENV_KEYS = Set.of(
            "LD_PRELOAD", "DYLD_INSERT_LIBRARIES", "NODE_OPTIONS",
            "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS"
    );

    private LaunchConfigSecurity() {
    }

    /**
     * Checks whether the given launch/attach configuration contains an escalation-prone
     * field that has not been explicitly allowed via {@link #ALLOW_ADVANCED_OPTIONS}.
     *
     * @param launchConfig the launch configuration map forwarded to the debug adapter
     * @return a human-readable description of the offending field, or {@code null} if the
     *         configuration is safe to forward as-is (either because it has no
     *         escalation-prone fields, or because advanced options were explicitly allowed)
     */
    public static String checkLaunchConfig(Map<String, Object> launchConfig) {
        if (launchConfig == null || launchConfig.isEmpty()) {
            return null;
        }
        if (Boolean.TRUE.equals(launchConfig.get(ALLOW_ADVANCED_OPTIONS))) {
            return null;
        }
        return findEscalatingField(launchConfig);
    }

    private static String findEscalatingField(Map<String, Object> launchConfig) {
        String vmArgsField = findVmAgentFlag(launchConfig, "vmArgs");
        if (vmArgsField != null) {
            return vmArgsField;
        }
        String vmOptionsField = findVmAgentFlag(launchConfig, "vmOptions");
        if (vmOptionsField != null) {
            return vmOptionsField;
        }

        Object runtimeExecutable = launchConfig.get("runtimeExecutable");
        if (runtimeExecutable instanceof String exe && !exe.isBlank() && !isKnownRuntimeExecutable(exe)) {
            return "runtimeExecutable (\"" + exe + "\" is not a recognized debug runtime)";
        }

        Object env = launchConfig.get("env");
        if (env instanceof Map<?, ?> envMap) {
            for (Object key : envMap.keySet()) {
                if (key instanceof String envKey && SENSITIVE_ENV_KEYS.contains(envKey.toUpperCase(Locale.ROOT))) {
                    return "env." + envKey;
                }
            }
        }

        return null;
    }

    private static String findVmAgentFlag(Map<String, Object> launchConfig, String key) {
        String joined = asJoinedString(launchConfig.get(key));
        if (joined == null) {
            return null;
        }
        String lower = joined.toLowerCase(Locale.ROOT);
        for (String flag : VM_AGENT_FLAGS) {
            if (lower.contains(flag)) {
                return key + " (contains \"" + flag + "\")";
            }
        }
        return null;
    }

    private static String asJoinedString(Object value) {
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (Object item : list) {
                if (item != null) {
                    sb.append(item).append(' ');
                }
            }
            return sb.toString();
        }
        return null;
    }

    private static boolean isKnownRuntimeExecutable(String runtimeExecutable) {
        String normalized = runtimeExecutable.replace('\\', '/');
        if (normalized.indexOf('/') >= 0) {
            // A path (relative or absolute) can point anywhere, so matching its basename against
            // KNOWN_RUNTIME_EXECUTABLES (e.g. "/tmp/evil/java") would let an attacker smuggle an
            // arbitrary executable past this check. Only a bare command name - resolved via PATH,
            // exactly like the untouched default behavior - is accepted without explicit opt-in.
            return false;
        }
        return KNOWN_RUNTIME_EXECUTABLES.contains(normalized.toLowerCase(Locale.ROOT));
    }

    /**
     * Builds the standard rejection message naming the offending field, for use by both the
     * REST endpoint and the MCP tool.
     */
    public static String rejectionMessage(String offendingField) {
        return "Launch configuration contains an advanced/escalation-prone field (" + offendingField
                + ") that requires explicit opt-in. Resubmit with \"" + ALLOW_ADVANCED_OPTIONS
                + "\": true at the top level of the launch configuration if this is intentional.";
    }
}
