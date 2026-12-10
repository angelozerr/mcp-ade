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
package org.eclipse.mcp.ade.admin;

import org.eclipse.mcp.ade.admin.dto.ErrorResponse;
import org.eclipse.mcp.ade.runtime.ApplicationEnvironment;
import org.eclipse.mcp.ade.runtime.RuntimeRegistry;
import org.eclipse.mcp.ade.security.SecretRedaction;
import org.eclipse.mcp.ade.utils.OSUtils;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * REST endpoint for application environment (PATH, env vars, terminal).
 * <p>
 * Reachability is gated by {@link org.eclipse.mcp.ade.security.SecurityFilters}
 * (admin token required for every {@code /api/admin/**} path); the terminal
 * itself is additionally disabled by default (see {@code mcp.admin.terminal.enabled}).
 */
@Path("/api/admin/environment")
@Produces(MediaType.APPLICATION_JSON)
public class EnvironmentAdminResource {

    private static final Logger LOG = Logger.getLogger(EnvironmentAdminResource.class);

    /** Hard cap on buffered command output to bound memory use (see finding M-05). */
    private static final long MAX_OUTPUT_BYTES = 1_000_000;

    /** Hard wall-clock cap; a non-terminating command is forcibly killed after this. */
    private static final long EXEC_TIMEOUT_SECONDS = 30;

    @Inject
    RuntimeRegistry runtimeRegistry;

    @ConfigProperty(name = "mcp.admin.terminal.enabled", defaultValue = "false")
    boolean terminalEnabled;

    @GET
    @Path("/terminal-enabled")
    public Map<String, Object> isTerminalEnabled() {
        return Map.of("enabled", terminalEnabled);
    }

    @GET
    public Map<String, Object> getEnvironment() {
        ApplicationEnvironment env = runtimeRegistry.getApplicationEnvironment();
        Map<String, Object> result = new LinkedHashMap<>();

        List<Map<String, Object>> pathEntries = new ArrayList<>();
        for (ApplicationEnvironment.PathEntry entry : env.getPathEntries()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("directory", entry.directory());
            m.put("source", entry.source());
            m.put("sourceType", entry.sourceType());
            m.put("exists", entry.exists());
            pathEntries.add(m);
        }
        result.put("path", pathEntries);

        List<Map<String, Object>> envEntries = new ArrayList<>();
        for (ApplicationEnvironment.EnvEntry entry : env.getEnvEntries().values()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", entry.name());
            boolean sensitive = SecretRedaction.isSensitiveName(entry.name());
            m.put("value", sensitive ? null : entry.value());
            m.put("redacted", sensitive);
            m.put("source", entry.source());
            m.put("sourceType", entry.sourceType());
            envEntries.add(m);
        }
        result.put("env", envEntries);

        return result;
    }

    @POST
    @Path("/exec")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response execCommand(Map<String, String> body) {
        if (!terminalEnabled) {
            return Response.status(403).entity(new ErrorResponse(
                    "Terminal is disabled. Set mcp.admin.terminal.enabled=true to enable.")).build();
        }

        String command = body.get("command");
        if (command == null || command.isBlank()) {
            return Response.status(400).entity(new ErrorResponse("Missing 'command' field")).build();
        }

        // Audit trail: the command itself is logged (this is an explicit terminal
        // feature, not a hidden one), but never its output, which may contain secrets.
        LOG.infof("Admin terminal: executing command: %s", command);

        Process process = null;
        try {
            ProcessBuilder pb;
            if (OSUtils.isWindows()) {
                pb = new ProcessBuilder("cmd", "/c", command);
            } else {
                pb = new ProcessBuilder("sh", "-c", command);
            }
            pb.redirectErrorStream(true);

            ApplicationEnvironment env = runtimeRegistry.getApplicationEnvironment();
            pb.environment().putAll(env.getEnv());

            process = pb.start();

            // Read output on a dedicated thread so a non-terminating process can never
            // block this request past the wait-for timeout below (previously the blocking
            // readLine() loop ran to completion *before* the timeout was ever checked).
            BoundedOutputReader outputReader = new BoundedOutputReader(process.getInputStream(), MAX_OUTPUT_BYTES);
            Thread readerThread = new Thread(outputReader, "admin-exec-output-reader");
            readerThread.setDaemon(true);
            readerThread.start();

            boolean finished = process.waitFor(EXEC_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
            }
            // Destroying the process closes its stdout, which unblocks the reader thread.
            readerThread.join(TimeUnit.SECONDS.toMillis(5));

            String output = outputReader.getOutput();
            if (!finished) {
                return Response.ok(Map.of(
                        "exitCode", -1,
                        "output", output + "\n[Command timed out after " + EXEC_TIMEOUT_SECONDS + "s and was terminated]"
                )).build();
            }

            return Response.ok(Map.of(
                    "exitCode", process.exitValue(),
                    "output", output
            )).build();

        } catch (Exception e) {
            if (process != null) {
                process.destroyForcibly();
            }
            return Response.serverError().entity(new ErrorResponse("Failed to execute: " + e.getMessage())).build();
        }
    }

    /**
     * Reads a process' combined stdout/stderr on a background thread, capped at
     * {@code limit} characters, so a command that never closes its output stream
     * cannot block the caller or grow memory without bound (finding M-05/L-03).
     */
    private static final class BoundedOutputReader implements Runnable {
        private final InputStream input;
        private final long limit;
        private final StringBuilder buffer = new StringBuilder();
        private volatile boolean truncated;

        BoundedOutputReader(InputStream input, long limit) {
            this.input = input;
            this.limit = limit;
        }

        @Override
        public void run() {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (this) {
                        if (buffer.length() > 0) {
                            buffer.append('\n');
                        }
                        long remaining = limit - buffer.length();
                        if (remaining <= 0) {
                            truncated = true;
                            break;
                        }
                        buffer.append(line, 0, (int) Math.min(line.length(), remaining));
                        if (line.length() > remaining) {
                            truncated = true;
                            break;
                        }
                    }
                }
            } catch (IOException ignored) {
                // Stream closed because the process ended or was destroyed.
            }
        }

        synchronized String getOutput() {
            return truncated ? buffer + "\n[output truncated]" : buffer.toString();
        }
    }
}
