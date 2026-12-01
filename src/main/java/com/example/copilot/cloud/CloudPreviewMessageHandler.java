package com.example.copilot.cloud;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;

import com.vaadin.base.devserver.DevToolsInterface;
import com.vaadin.base.devserver.DevToolsMessageHandler;
import com.vaadin.copilot.ProjectFileManager;
import com.vaadin.copilot.userinfo.UserInfoServerClient;
import com.vaadin.flow.server.VaadinSession;
import com.vaadin.pro.licensechecker.MachineId;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.event.Level;

/** Standalone Copilot integration. File and network work never blocks its websocket thread. */
public final class CloudPreviewMessageHandler implements DevToolsMessageHandler {
    private static final Logger LOG = LoggerFactory.getLogger(CloudPreviewMessageHandler.class);
    static final String STATE = "cloud-preview-state";
    static final String CONTEXT = "cloud-preview-context";
    static final String UPLOAD = "cloud-preview-upload";
    private volatile CloudPreviewService service;

    @Override
    public void handleConnect(DevToolsInterface devTools) { LOG.debug("Cloud preview devtools connected"); }

    @Override
    public boolean handleMessage(String command, JsonNode data, DevToolsInterface devTools) {
        if (!STATE.equals(command) && !UPLOAD.equals(command) && !CONTEXT.equals(command)) return false;
        if (VaadinSession.getCurrent() == null
                || VaadinSession.getCurrent().getService().getDeploymentConfiguration().isProductionMode()) {
            return true;
        }
        String requestId = data == null ? "" : data.path("requestId").asString("");
        String profile = data == null ? "prod" : data.path("profile").asString("prod");
        Thread.ofVirtual().name("copilot-cloud-preview").start(() -> {
            long started = System.nanoTime();
            try (var ignored = MDC.putCloseable("cloudPreviewRequestId", requestId)) {
                LOG.atLevel(UPLOAD.equals(command) ? Level.INFO : Level.DEBUG)
                        .log("Cloud preview command started command={} requestId={}", command, requestId);
                if (CONTEXT.equals(command)) {
                    send(devTools, "cloud-preview-result", requestId, service().localContext());
                } else if (UPLOAD.equals(command)) {
                    var result = service().upload(profile,
                            progress -> send(devTools, "cloud-preview-progress", requestId, progress));
                    send(devTools, "cloud-preview-result", requestId, result);
                } else {
                    send(devTools, "cloud-preview-result", requestId, service().state());
                }
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                LOG.warn("Cloud preview command failed command={} requestId={} type={}", command, requestId,
                        e.getClass().getSimpleName());
                send(devTools, "cloud-preview-result", requestId, CloudPreviewService.error(e));
            } finally {
                LOG.atLevel(UPLOAD.equals(command) ? Level.INFO : Level.DEBUG)
                        .log("Cloud preview command finished command={} requestId={} elapsedMs={}", command, requestId,
                        (System.nanoTime() - started) / 1_000_000);
            }
        });
        return true;
    }

    private CloudPreviewService service() {
        if (service == null) {
            synchronized (this) {
                if (service == null) {
                    String server = CloudServerConfiguration.serverUrl(System.getProperties(), System.getenv());
                    service = new CloudPreviewService(new CloudPreviewClient(URI.create(server)), () -> {
                        var manager = ProjectFileManager.get();
                        if (manager == null) throw new IllegalStateException("Copilot is still detecting the project root.");
                        return manager.getProjectRoot().toPath();
                    }, () -> {
                        var user = UserInfoServerClient.getUserInfoWithLocalProKey();
                        return user == null ? null : user.email();
                    }, MachineId::get);
                }
            }
        }
        return service;
    }

    private static void send(DevToolsInterface devTools, String command, String requestId, Map<String, Object> body) {
        var result = new LinkedHashMap<>(body);
        result.put("requestId", requestId);
        Level level = body.containsKey("error") ? Level.WARN
                : "cloud-preview-progress".equals(command) ? Level.INFO : Level.DEBUG;
        LOG.atLevel(level).log("Cloud preview message command={} requestId={} projectId={} phase={} lifecycle={} deployment={} errorCode={}",
                command, requestId, body.getOrDefault("projectId", ""), body.getOrDefault("phase", ""),
                body.getOrDefault("status", ""), body.getOrDefault("deploymentStatus", ""), body.getOrDefault("errorCode", ""));
        devTools.send(command, result);
    }
}
