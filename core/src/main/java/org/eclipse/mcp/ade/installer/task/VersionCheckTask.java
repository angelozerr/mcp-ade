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
package org.eclipse.mcp.ade.installer.task;

import com.google.gson.JsonObject;
import org.eclipse.mcp.ade.installer.InstallerContext;
import org.eclipse.mcp.ade.utils.OSUtils;
import org.jboss.logging.Logger;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks that a command on PATH satisfies a minimum version, by running it with a
 * version flag and matching its output against a regex (e.g. {@code java -version}
 * reporting "25" must be &gt;= a required {@code minVersion}). Generic across any
 * runtime, not JDK-specific.
 */
public class VersionCheckTask extends InstallerTask {

    private static final Logger LOG = Logger.getLogger(VersionCheckTask.class);

    private final String command;
    private final String versionArgs;
    private final String versionRegex;
    private final int minVersion;
    private final Integer timeout;

    public VersionCheckTask(String name, InstallerTask onSuccess, InstallerTask onFail,
                             String command, String versionArgs, String versionRegex,
                             int minVersion, Integer timeout) {
        super(name, onSuccess, onFail);
        this.command = command;
        this.versionArgs = versionArgs;
        this.versionRegex = versionRegex;
        this.minVersion = minVersion;
        this.timeout = timeout;
    }

    @Override
    protected boolean run(InstallerContext context) {
        String resolvedCommand = context.resolveVariables(command);
        String binaryPath = OSUtils.resolveCommandPath(resolvedCommand);
        if (binaryPath == null) {
            context.traceInfo("Command not found on PATH: " + resolvedCommand);
            return false;
        }
        boolean satisfies = satisfiesVersion(binaryPath, versionArgs, versionRegex, minVersion, timeout);
        context.traceInfo((satisfies ? "Version requirement satisfied" : "Version requirement not satisfied")
                + " for " + binaryPath + " (minVersion=" + minVersion + ")");
        return satisfies;
    }

    /**
     * Runs {@code <binaryPath> <versionArgs>}, extracts a version number from its output
     * using {@code versionRegex} (first capturing group), and returns whether it is
     * greater than or equal to {@code minVersion}.
     */
    public static boolean satisfiesVersion(String binaryPath, String versionArgs, String versionRegex,
                                            int minVersion, Integer timeout) {
        Integer actual = extractVersion(binaryPath, versionArgs, versionRegex, timeout);
        return actual != null && actual >= minVersion;
    }

    private static Integer extractVersion(String binaryPath, String versionArgs, String versionRegex, Integer timeout) {
        try {
            ProcessBuilder pb = new ProcessBuilder(ExecTask.tokenizeCommand(binaryPath + " " + versionArgs));
            pb.redirectErrorStream(true);
            Process process = pb.start();

            StringBuilder output = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line).append('\n');
                }
            }

            boolean finished = process.waitFor(timeout != null ? timeout : 5000, TimeUnit.MILLISECONDS);
            if (!finished) {
                process.destroyForcibly();
                return null;
            }

            Matcher matcher = Pattern.compile(versionRegex).matcher(output);
            if (matcher.find()) {
                return Integer.parseInt(matcher.group(1));
            }
            return null;
        } catch (Exception e) {
            LOG.debugf(e, "Failed to extract version from %s %s", binaryPath, versionArgs);
            return null;
        }
    }

    public static class Factory extends InstallerTaskFactoryBase {
        @Override
        public String getType() {
            return "versionCheck";
        }

        @Override
        protected String getDefaultName() {
            return "Check command version";
        }

        @Override
        protected InstallerTask create(String name, InstallerTask onSuccess, InstallerTask onFail, JsonObject json) {
            String command = OSUtils.getStringFromOs(json, "command");
            String versionArgs = OSUtils.getStringFromOs(json, "versionArgs");
            String versionRegex = json.get("versionRegex").getAsString();
            int minVersion = json.get("minVersion").getAsInt();
            Integer timeout = json.has("timeout") ? json.get("timeout").getAsInt() : null;
            return new VersionCheckTask(name, onSuccess, onFail, command, versionArgs, versionRegex, minVersion, timeout);
        }
    }
}
