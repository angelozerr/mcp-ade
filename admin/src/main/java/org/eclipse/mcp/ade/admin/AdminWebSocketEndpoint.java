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

import com.fasterxml.jackson.databind.ObjectMapper;
import org.eclipse.mcp.ade.Application;
import org.eclipse.mcp.ade.admin.dto.McpClientDTO;
import org.eclipse.mcp.ade.admin.dto.WorkspaceDTO;
import org.eclipse.mcp.ade.admin.ws.*;
import org.eclipse.mcp.ade.dap.session.DapSessionEvent;
import org.eclipse.mcp.ade.dap.session.DapSessionManager;
import org.eclipse.mcp.ade.runtime.RuntimeRegistry;
import org.eclipse.mcp.ade.runtime.RuntimeStatusChangeEvent;
import org.eclipse.mcp.ade.security.AdminAuthService;
import org.eclipse.mcp.ade.event.ExtensionEnabledChangeEvent;
import org.eclipse.mcp.ade.event.ServerEnabledChangeEvent;
import org.eclipse.mcp.ade.server.ServerBase;
import org.eclipse.mcp.ade.server.ServerStatusChangeEvent;
import org.eclipse.mcp.ade.server.ServerStatus;
import org.eclipse.mcp.ade.configuration.ApplicationConfiguration;
import org.eclipse.mcp.ade.operation.OperationTracker;
import org.eclipse.mcp.ade.trace.TraceMessage;
import org.eclipse.mcp.ade.mcp.McpClientChangeEvent;
import org.eclipse.mcp.ade.mcp.McpClientTracker;
import org.eclipse.mcp.ade.workspace.WorkspaceChangeEvent;
import io.quarkiverse.mcp.server.runtime.ConnectionManager;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.websocket.*;
import jakarta.websocket.server.ServerEndpoint;
import org.eclipse.mcp.ade.workspace.Workspace;
import org.jboss.logging.Logger;

import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * WebSocket endpoint for real-time admin UI updates.
 * Replaces SSE streams and polling with a single bidirectional connection.
 */
@ServerEndpoint("/api/admin/ws")
@ApplicationScoped
public class AdminWebSocketEndpoint {

    private static final Logger LOG = Logger.getLogger(AdminWebSocketEndpoint.class);

    @Inject
    Application application;

    @Inject
    ConnectionManager connectionManager;

    @Inject
    McpClientTracker mcpClientTracker;

    @Inject
    ObjectMapper objectMapper;

    @Inject
    DapSessionManager dapSessionManager;

    @Inject
    AdminProgressBroadcaster progressBroadcaster;

    @Inject
    ApplicationConfiguration applicationConfiguration;

    @Inject
    OperationTracker operationTracker;

    @Inject
    RuntimeRegistry runtimeRegistry;

    @Inject
    AdminAuthService adminAuthService;

    /**
     * WARNING - DEV MODE ONLY, see {@link org.eclipse.mcp.ade.security.SecurityFilters#securityEnabled}
     * for the full rationale. This field exists only so the WebSocket
     * handshake's defense-in-depth token check agrees with that filter;
     * never set the underlying property to {@code false} outside the
     * project's own {@code %dev.} override.
     */
    @ConfigProperty(name = "mcp.admin.security.enabled", defaultValue = "true")
    boolean securityEnabled;

    // Thread-safe set of active WebSocket sessions
    private final Set<Session> sessions = Collections.newSetFromMap(new ConcurrentHashMap<>());

    // Per-session message queues for non-blocking, serialized WebSocket sends.
    // Concurrent sends on the same session violate the Jakarta WebSocket spec;
    // using a queue + SendHandler callback ensures only one send is in flight per session.
    private final ConcurrentHashMap<String, Queue<String>> sendQueues = new ConcurrentHashMap<>();
    private final Set<String> sendingInProgress = ConcurrentHashMap.newKeySet();

    @PostConstruct
    void init() {
        application.getLspTraceCollector().addTraceListener(this::onTrace);
        application.getDapTraceCollector().addTraceListener(this::onTrace);
        application.getMcpTraceCollector().addTraceListener(this::onTrace);
        application.getBspTraceCollector().addTraceListener(this::onTrace);
        application.getRuntimeTraceCollector().addTraceListener(this::onTrace);
        operationTracker.addListener(event -> {
            OperationUpdateWsMessage msg = new OperationUpdateWsMessage(
                    event.type().name(), event.operation());
            broadcast(msg);
        });
        runtimeRegistry.setEnvironmentChangeListener(env ->
                broadcast(new EnvironmentChangedWsMessage()));
    }

    @OnOpen
    public void onOpen(Session session) {
        // Defense in depth: SecurityFilters is expected to reject this handshake
        // upstream (finding C-01), but WebSocket container internals vary enough
        // across implementations that the token is re-checked here directly.
        // Skipped when mcp.admin.security.enabled=false (local dev convenience),
        // matching SecurityFilters so the two layers never disagree.
        if (securityEnabled && !adminAuthService.isValidToken(extractToken(session))) {
            LOG.warnf("Rejected unauthenticated WebSocket handshake: %s", session.getId());
            try {
                session.close(new CloseReason(CloseReason.CloseCodes.VIOLATED_POLICY, "Unauthorized"));
            } catch (java.io.IOException e) {
                // ignore: session is being discarded anyway
            }
            return;
        }

        session.getAsyncRemote().setSendTimeout(5000);
        sessions.add(session);
        LOG.infof("WebSocket client connected: %s (total: %d)", session.getId(), sessions.size());

        // Send initial state snapshot
        sendInitialState(session);
    }

    private static String extractToken(Session session) {
        List<String> values = session.getRequestParameterMap().get("token");
        return (values == null || values.isEmpty()) ? null : values.get(0);
    }

    @OnClose
    public void onClose(Session session, CloseReason closeReason) {
        sessions.remove(session);
        cleanupSessionQueue(session);
        LOG.infof("WebSocket client disconnected: %s, reason: %s (remaining: %d)",
                session.getId(), closeReason, sessions.size());
    }

    @OnError
    public void onError(Session session, Throwable throwable) {
        LOG.errorf(throwable, "WebSocket error for session: %s", session.getId());
        sessions.remove(session);
        cleanupSessionQueue(session);
    }

    /**
     * Send initial state when client connects.
     */
    private void sendInitialState(Session session) {
        try {
            // Send current workspaces
            WorkspacesUpdateWsMessage workspacesMsg = new WorkspacesUpdateWsMessage(
                    getCurrentWorkspaces()
            );
            sendToSession(session, workspacesMsg);

            // Send current MCP clients
            McpClientsUpdateWsMessage clientsMsg = new McpClientsUpdateWsMessage(
                    getCurrentMcpClients()
            );
            sendToSession(session, clientsMsg);

            // Send trace levels early so the UI has them before trace history
            sendTraceLevels(session);

            // Send active progress state BEFORE trace history so the frontend
            // knows which servers are installing and can store their traces
            sendProgressState(session);

            // Send LSP trace history for all servers
            sendLspTraceHistory(session);

            // Send MCP trace history
            sendMcpTraceHistory(session);

            // Send DAP trace history
            sendDapTraceHistory(session);

            // Send BSP trace history
            sendBspTraceHistory(session);

            // Send runtime install trace history
            sendRuntimeTraceHistory(session);

            // Send activity state
            sendToSession(session, new ActivityStateWsMessage(
                    operationTracker.isEnabled()));

            // Send recent operations
            sendOperationHistory(session);

            LOG.debugf("Initial state sent to session: %s", session.getId());
        } catch (Exception e) {
            LOG.errorf(e, "Failed to send initial state to session: %s", session.getId());
        }
    }

    /**
     * Send LSP trace history for all servers.
     */
    private void sendLspTraceHistory(Session session) {
        try {
            // Get all workspaces and their servers
            for (var workspace : application.getWorkspaces()) {
                for (var server : workspace.getLspServers()) {
                    // Get last 200 traces for this server
                    var traces = application.getLspTraceCollector().getTraces(workspace.getNormalizedUri(), server.getId(), 200);

                    for (var trace : traces) {
                        ServerTraceWsMessage msg = new ServerTraceWsMessage(
                                WsMessageType.LSP_TRACE,
                                trace.workspaceUri(),
                                trace.contextId(),
                                trace.content(),
                                trace.messageType()
                        );
                        sendToSession(session, msg);
                    }
                }
            }
            LOG.debugf("LSP trace history sent to session: %s", session.getId());
        } catch (Exception e) {
            LOG.errorf(e, "Failed to send LSP trace history to session: %s", session.getId());
        }
    }

    /**
     * Send MCP trace history.
     */
    private void sendMcpTraceHistory(Session session) {
        try {
            var traces = application.getMcpTraceCollector().getTraces(500);

            for (var trace : traces) {
                McpTraceWsMessage msg = new McpTraceWsMessage(
                        mcpClientTracker.getClientKey(trace.contextId()),
                        trace.content()
                );
                sendToSession(session, msg);
            }
            LOG.debugf("MCP trace history sent to session: %s", session.getId());
        } catch (Exception e) {
            LOG.errorf(e, "Failed to send MCP trace history to session: %s", session.getId());
        }
    }

    /**
     * Send DAP trace history for all sessions.
     */
    private void sendDapTraceHistory(Session session) {
        try {
            var dapSessions = dapSessionManager.getAllSessions();
            LOG.debugf("Sending DAP trace history: %d sessions", dapSessions.size());

            for (var dapSession : dapSessions) {
                String serverId = dapSession.getDapServer() != null
                        ? dapSession.getDapServer().getConfig().getServerId() : null;
                if (serverId == null) {
                    continue;
                }

                // Get both installation traces (contextId=serverId) and protocol traces (contextId=serverId#sessionId)
                var traces = application.getDapTraceCollector().getTracesForSession(serverId, dapSession.getSessionId(), 200);

                LOG.debugf("Session %s: sending %d traces", dapSession.getSessionId(), traces.size());

                for (var trace : traces) {
                    sendToSession(session, toDapTraceWsMessage(trace));
                }
            }
            LOG.debugf("DAP trace history sent to session: %s", session.getId());
        } catch (Exception e) {
            LOG.errorf(e, "Failed to send DAP trace history to session: %s", session.getId());
        }
    }

    /**
     * Send BSP trace history for all servers.
     */
    private void sendBspTraceHistory(Session session) {
        try {
            for (var workspace : application.getWorkspaces()) {
                for (var server : workspace.getBspServers()) {
                    var traces = application.getBspTraceCollector().getTraces(workspace.getNormalizedUri(), server.getId(), 200);
                    for (var trace : traces) {
                        ServerTraceWsMessage msg = new ServerTraceWsMessage(
                                WsMessageType.BSP_TRACE,
                                trace.workspaceUri(),
                                trace.contextId(),
                                trace.content(),
                                trace.messageType()
                        );
                        sendToSession(session, msg);
                    }
                }
            }
            LOG.debugf("BSP trace history sent to session: %s", session.getId());
        } catch (Exception e) {
            LOG.errorf(e, "Failed to send BSP trace history to session: %s", session.getId());
        }
    }

    private void sendRuntimeTraceHistory(Session session) {
        try {
            var traces = application.getRuntimeTraceCollector().getTraces(500);
            for (var trace : traces) {
                RuntimeTraceWsMessage msg = new RuntimeTraceWsMessage(
                        trace.contextId(),
                        trace.content(),
                        trace.messageType()
                );
                sendToSession(session, msg);
            }
            LOG.debugf("Runtime trace history sent to session: %s", session.getId());
        } catch (Exception e) {
            LOG.errorf(e, "Failed to send runtime trace history to session: %s", session.getId());
        }
    }

    /**
     * Send active progress state (init + last update) for tasks currently in progress.
     */
    private void sendProgressState(Session session) {
        try {
            for (AdminProgressBroadcaster.ActiveTask task : progressBroadcaster.getActiveTasks()) {
                if (task.getInitMessage() != null) {
                    sendToSession(session, task.getInitMessage());
                }
                if (task.getLastUpdate() != null) {
                    sendToSession(session, task.getLastUpdate());
                }
            }
            LOG.debugf("Progress state sent to session: %s", session.getId());
        } catch (Exception e) {
            LOG.errorf(e, "Failed to send progress state to session: %s", session.getId());
        }
    }

    /**
     * Send saved trace levels to a newly connected session.
     * Parses settings keys like "lsp.serverId.trace", "dap.serverId.trace", "mcp.trace".
     */
    private void sendTraceLevels(Session session) {
        try {
            for (var entry : applicationConfiguration.getTraceLevelEntries().entrySet()) {
                String key = entry.getKey();
                String traceLevel = entry.getValue();
                TraceLevelWsMessage msg = parseTraceLevelKey(key, traceLevel);
                if (msg != null) {
                    sendToSession(session, msg);
                }
            }
            LOG.debugf("Trace levels sent to session: %s", session.getId());
        } catch (Exception e) {
            LOG.errorf(e, "Failed to send trace levels to session: %s", session.getId());
        }
    }

    private TraceLevelWsMessage parseTraceLevelKey(String key, String traceLevel) {
        // key format: "lsp.serverId.trace", "dap.serverId.trace", "mcp.trace"
        if (key.equals("mcp.trace")) {
            return new TraceLevelWsMessage("mcp", null, traceLevel);
        }
        if (key.startsWith("lsp.") && key.endsWith(".trace")) {
            String serverId = key.substring(4, key.length() - 6);
            return new TraceLevelWsMessage("lsp", serverId, traceLevel);
        }
        if (key.startsWith("dap.") && key.endsWith(".trace")) {
            String serverId = key.substring(4, key.length() - 6);
            return new TraceLevelWsMessage("dap", serverId, traceLevel);
        }
        if (key.startsWith("bsp.") && key.endsWith(".trace")) {
            String serverId = key.substring(4, key.length() - 6);
            return new TraceLevelWsMessage("bsp", serverId, traceLevel);
        }
        return null;
    }

    /**
     * CDI observer for trace level changes — broadcasts to all clients.
     */
    void onTraceLevelUpdate(@Observes TraceLevelWsMessage msg) {
        broadcast(msg);
    }

    /**
     * Listener callback for LSP/DAP/MCP trace events (registered via addTraceListener).
     */
    private void onTrace(TraceMessage trace) {
        switch (trace.kind()) {
            case LSP -> broadcast(new ServerTraceWsMessage(
                    WsMessageType.LSP_TRACE,
                    trace.workspaceUri(), trace.contextId(),
                    trace.content(), trace.messageType()));
            case DAP -> broadcast(toDapTraceWsMessage(trace));
            case MCP -> broadcast(new McpTraceWsMessage(
                    mcpClientTracker.getClientKey(trace.contextId()), trace.content()));
            case BSP -> broadcast(new ServerTraceWsMessage(
                    WsMessageType.BSP_TRACE,
                    trace.workspaceUri(), trace.contextId(),
                    trace.content(), trace.messageType()));
            case RUNTIME -> broadcast(new RuntimeTraceWsMessage(
                    trace.contextId(),
                    trace.content(), trace.messageType()));
        }
    }

    /**
     * CDI observer for DAP session events (created/changed/deleted).
     */
    void onDapSessionEvent(@Observes DapSessionEvent event) {
        LOG.infof("DAP session event: %s - session=%s, workspace=%s, status=%s->%s",
                event.getType(), event.getSessionId(), event.getWorkspaceUri(),
                event.getOldStatus(), event.getNewStatus());

        var msg = new DapSessionUpdateWsMessage(
                event.getType().name(),
                event.getSessionId(),
                event.getWorkspaceUri(),
                event.getOldStatus(),
                event.getNewStatus(),
                event.getDebugMode(),
                event.getCreatedBy(),
                event.getCreatedAt(),
                event.getLaunchedBy(),
                event.getLaunchedAt()
        );
        broadcast(msg);
    }

    /**
     * CDI observer for progress updates.
     */
    void onProgressUpdate(@Observes ProgressUpdateWsMessage msg) {
        broadcast(msg);
    }

    /**
     * CDI observer for progress initialization (steps definition).
     */
    void onProgressInit(@Observes ProgressInitWsMessage msg) {
        broadcast(msg);
    }

    void onMcpClientChange(@Observes McpClientChangeEvent event) {
        McpClientsUpdateWsMessage clientsMsg = new McpClientsUpdateWsMessage(
                getCurrentMcpClients()
        );
        broadcast(clientsMsg);
    }

    /**
     * CDI observer for workspace changes (created/closed).
     */
    void onWorkspaceChange(@Observes WorkspaceChangeEvent event) {
        LOG.infof("Workspace changed: %s - %s", event.type(), event.workspaceUri());

        // Send full workspace list (simpler than delta updates)
        WorkspacesUpdateWsMessage msg = new WorkspacesUpdateWsMessage(
                getCurrentWorkspaces()
        );
        broadcast(msg);

        // Also send updated MCP clients list (tied to workspaces)
        McpClientsUpdateWsMessage clientsMsg = new McpClientsUpdateWsMessage(
                getCurrentMcpClients()
        );
        broadcast(clientsMsg);
    }

    /**
     * CDI observer for server status changes.
     */
    void onServerStatusChange(@Observes ServerStatusChangeEvent event) {
        LOG.infof("WebSocket: Server status changed: %s/%s - %s -> %s (broadcasting to %d clients)",
                event.workspaceUri(), event.serverId(), event.oldStatus(), event.newStatus(), sessions.size());

        // Get server details for progress info
        var workspace = application.getWorkspace(event.workspaceUri());
        String statusMessage = null;
        Double installProgress = null;
        Boolean isReady = false;

        if (workspace != null) {
            ServerBase<?> server = switch (event.serverType()) {
                case LSP -> workspace.getLspServer(event.serverId());
                case BSP -> workspace.getBspServer(event.serverId());
                default -> null;
            };
            if (server != null) {
                statusMessage = server.getStatusMessage();
                isReady = server.isReady();
                LOG.infof("WebSocket: statusMessage='%s', isReady=%s for %s", statusMessage, isReady, event.serverId());

                if (event.newStatus() == ServerStatus.INSTALLING) {
                    var config = server.getConfig();
                    var progressIndicator = config.getInstallProgress();
                    if (progressIndicator != null) {
                        installProgress = progressIndicator.getFraction();
                    }
                }
            } else {
                LOG.warnf("WebSocket: server '%s' not found in workspace", event.serverId());
            }
        } else {
            LOG.warnf("WebSocket: workspace not found for URI: %s", event.workspaceUri());
        }

        // Send status change event with progress info
        ServerStatusChangedWsMessage msg = new ServerStatusChangedWsMessage(
                event.workspaceUri().toString(),
                event.serverId(),
                event.serverType().name(),
                event.oldStatus().name(),
                event.newStatus().name(),
                statusMessage,
                installProgress,
                isReady
        );
        try {
            LOG.infof("WebSocket: broadcasting status JSON: %s", objectMapper.writeValueAsString(msg));
        } catch (Exception e) {
            LOG.warnf("WebSocket: failed to log status JSON");
        }
        broadcast(msg);
    }

    void onActivityStateChange(@Observes ActivityStateWsMessage msg) {
        broadcast(msg);
    }

    void onFileWatcherStatusChange(@Observes Workspace.FileWatcherStatusChangeEvent event) {
        FileWatcherStatusChangedWsMessage msg = new FileWatcherStatusChangedWsMessage(
                event.workspaceUri(), event.status(), event.failureReason(),
                event.scannedDirs());
        broadcast(msg);
    }

    void onRuntimeStatusChange(@Observes RuntimeStatusChangeEvent event) {
        LOG.infof("WebSocket: Runtime status changed: %s -> %s (broadcasting to %d clients)",
                event.runtimeId(), event.status(), sessions.size());
        RuntimeStatusChangedWsMessage msg = new RuntimeStatusChangedWsMessage(
                event.runtimeId(),
                event.status().name(),
                event.error(),
                event.resolvedPath(),
                event.activeSource(),
                event.fallbackUsed(),
                event.sourceMode());
        broadcast(msg);
    }

    void onInstallStatusChange(@Observes InstallStatusChangeEvent event) {
        broadcast(new InstallStatusChangedWsMessage(event.serverId(), event.installationStatus()));
    }

    void onExtensionEnabledChange(@Observes ExtensionEnabledChangeEvent event) {
        LOG.infof("WebSocket: Extension enabled changed: %s -> %s (broadcasting to %d clients)",
                event.extensionId(), event.enabled(), sessions.size());
        ExtensionEnabledChangedWsMessage msg = new ExtensionEnabledChangedWsMessage(
                event.extensionId(), event.enabled());
        broadcast(msg);
    }

    void onServerEnabledChange(@Observes ServerEnabledChangeEvent event) {
        LOG.infof("WebSocket: Server enabled changed: %s -> %s (broadcasting to %d clients)",
                event.serverId(), event.enabled(), sessions.size());
        ServerEnabledChangedWsMessage msg = new ServerEnabledChangedWsMessage(
                event.serverId(), event.enabled());
        broadcast(msg);
    }

    /**
     * Send recent operation history to a newly connected session.
     */
    private void sendOperationHistory(Session session) {
        try {
            for (var op : operationTracker.getRecentOperations(100)) {
                OperationUpdateWsMessage msg = new OperationUpdateWsMessage("COMPLETED", op);
                sendToSession(session, msg);
            }
            LOG.debugf("Operation history sent to session: %s", session.getId());
        } catch (Exception e) {
            LOG.errorf(e, "Failed to send operation history to session: %s", session.getId());
        }
    }

    /**
     * Broadcast message to all connected sessions.
     */
    private void broadcast(Object message) {
        String json;
        try {
            json = objectMapper.writeValueAsString(message);
        } catch (Exception e) {
            LOG.errorf(e, "Failed to serialize message: %s", message);
            return;
        }

        for (Session session : sessions) {
            if (session.isOpen()) {
                enqueueMessage(session, json);
            } else {
                sessions.remove(session);
                cleanupSessionQueue(session);
            }
        }
    }

    /**
     * Send message to a specific session.
     */
    private void sendToSession(Session session, Object message) {
        String json;
        try {
            json = objectMapper.writeValueAsString(message);
        } catch (Exception e) {
            LOG.errorf(e, "Failed to serialize message for session: %s", session.getId());
            return;
        }
        enqueueMessage(session, json);
    }

    private void enqueueMessage(Session session, String json) {
        sendQueues.computeIfAbsent(session.getId(), k -> new ConcurrentLinkedQueue<>()).add(json);
        drainSessionQueue(session);
    }

    /**
     * Drain the send queue for a session, sending one message at a time via async send.
     * The SendHandler callback triggers the next send, ensuring sequential delivery
     * without blocking any thread.
     */
    private void drainSessionQueue(Session session) {
        String sessionId = session.getId();
        if (!sendingInProgress.add(sessionId)) {
            return;
        }

        Queue<String> queue = sendQueues.get(sessionId);
        if (queue == null) {
            sendingInProgress.remove(sessionId);
            return;
        }

        String json = queue.poll();
        if (json == null) {
            sendingInProgress.remove(sessionId);
            if (!queue.isEmpty()) {
                drainSessionQueue(session);
            }
            return;
        }

        if (!session.isOpen()) {
            sessions.remove(session);
            cleanupSessionQueue(session);
            return;
        }

        try {
            session.getAsyncRemote().sendText(json, result -> {
                if (!result.isOK()) {
                    LOG.debugf("Failed to send to session %s: %s", sessionId,
                            result.getException() != null ? result.getException().getMessage() : "unknown error");
                }
                sendingInProgress.remove(sessionId);
                drainSessionQueue(session);
            });
        } catch (Exception e) {
            LOG.debugf("Error initiating send to session %s: %s", sessionId, e.getMessage());
            sendingInProgress.remove(sessionId);
            sessions.remove(session);
            cleanupSessionQueue(session);
        }
    }

    private void cleanupSessionQueue(Session session) {
        sendQueues.remove(session.getId());
        sendingInProgress.remove(session.getId());
    }

    private List<WorkspaceDTO> getCurrentWorkspaces() {
        return application.getWorkspaces()
                .stream()
                .map(WorkspaceDTO::fromWorkspace)
                .toList();
    }

    private List<McpClientDTO> getCurrentMcpClients() {
        return McpClientDTO.fromTrackedClients(mcpClientTracker.getTrackedClients());
    }

    private static ServerTraceWsMessage toDapTraceWsMessage(TraceMessage trace) {
        String contextId = trace.contextId();
        String serverId;
        String sessionId;
        int hashIndex = contextId.indexOf('#');
        if (hashIndex >= 0) {
            serverId = contextId.substring(0, hashIndex);
            sessionId = contextId.substring(hashIndex + 1);
        } else {
            serverId = contextId;
            sessionId = null;
        }
        return new ServerTraceWsMessage(
                WsMessageType.DAP_TRACE,
                trace.workspaceUri(), serverId, sessionId,
                trace.content(), trace.messageType());
    }
}
