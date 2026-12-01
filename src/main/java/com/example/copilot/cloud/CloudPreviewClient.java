package com.example.copilot.cloud;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import tools.jackson.databind.JsonNode;
import com.vaadin.flow.internal.JacksonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/** Client for the cloud-management-system preview API. Never redirects source uploads. */
final class CloudPreviewClient {
    private static final Logger LOG = LoggerFactory.getLogger(CloudPreviewClient.class);
    private final URI base;
    private final HttpClient http;

    CloudPreviewClient(URI base) {
        this(base, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    CloudPreviewClient(URI base, HttpClient http) {
        if (!java.util.Set.of("http", "https").contains(base.getScheme()) || base.getHost() == null
                || base.getUserInfo() != null || base.getQuery() != null || base.getFragment() != null) {
            throw new IllegalArgumentException("Cloud server URL must be an HTTP(S) base URL.");
        }
        this.base = URI.create(base.toString().replaceAll("/+$", "") + "/");
        this.http = http;
    }

    String serverUrl() {
        return base.toString();
    }

    JsonNode create(String clientProjectId, String email, String profile) throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("clientProjectId", clientProjectId);
        body.put("email", email);
        if (profile != null) body.put("activeProfile", profile);
        var request = request("api/v1/previews").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JacksonUtils.writeValue(body).toString())).build();
        // The server explicitly permits retrying a concurrent idempotent create.
        try {
            return send(request);
        } catch (ApiException e) {
            if (!"PROJECT_CREATION_CONFLICT".equals(e.code)) throw e;
            return send(request);
        }
    }

    JsonNode status(String id) throws IOException, InterruptedException {
        return send(request("api/v1/previews/" + UUID.fromString(id) + "/status").GET().build());
    }

    JsonNode terminate(String id) throws IOException, InterruptedException {
        return send(request("api/v1/previews/" + UUID.fromString(id) + "/terminate")
                .timeout(Duration.ofMinutes(2)).POST(HttpRequest.BodyPublishers.noBody()).build());
    }

    JsonNode upload(String id, Path zip) throws IOException, InterruptedException {
        String boundary = "copilot-" + UUID.randomUUID();
        String prefix = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; "
                + "filename=\"project.zip\"\r\nContent-Type: application/zip\r\n\r\n";
        var body = HttpRequest.BodyPublishers.concat(
                HttpRequest.BodyPublishers.ofString(prefix, StandardCharsets.UTF_8),
                HttpRequest.BodyPublishers.ofFile(zip),
                HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"));
        return send(request("api/v1/previews/" + UUID.fromString(id) + "/upload")
                .timeout(Duration.ofMinutes(2)).header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(body).build());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(20))
                .header("X-Request-ID", java.util.Objects.requireNonNullElseGet(MDC.get("cloudPreviewRequestId"),
                        () -> UUID.randomUUID().toString()))
                .header("Accept", "application/json");
    }

    private JsonNode send(HttpRequest request) throws IOException, InterruptedException {
        String requestId = request.headers().firstValue("X-Request-ID").orElse("unknown");
        long started = System.nanoTime();
        LOG.info("Cloud HTTP request id={} method={} url={} timeoutMs={} bytes={}", requestId,
                request.method(), request.uri(), request.timeout().orElse(Duration.ZERO).toMillis(),
                request.bodyPublisher().map(HttpRequest.BodyPublisher::contentLength).orElse(0L));
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException | InterruptedException error) {
            LOG.warn("Cloud HTTP failed id={} method={} url={} elapsedMs={} type={}", requestId,
                    request.method(), request.uri(), (System.nanoTime() - started) / 1_000_000,
                    error.getClass().getSimpleName());
            throw error;
        }
        LOG.info("Cloud HTTP response id={} method={} url={} status={} elapsedMs={}", requestId,
                request.method(), request.uri(), response.statusCode(), (System.nanoTime() - started) / 1_000_000);
        JsonNode body;
        try {
            body = JacksonUtils.readTree(response.body());
        } catch (RuntimeException e) {
            throw new IOException("Cloud server returned an invalid response (HTTP " + response.statusCode() + ").");
        }
        if (body == null || !body.isObject()) throw new IOException("Cloud server returned an invalid response.");
        LOG.info("Cloud HTTP result id={} projectId={} lifecycle={} deployment={} errorCode={} failureStage={}",
                requestId, body.path("id").asString(""), body.path("status").asString(""),
                body.path("deploymentStatus").asString(""), body.path("code").asString(""),
                body.path("failure").path("stage").asString(""));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new ApiException(response.statusCode(), body.path("code").asString("HTTP_ERROR"),
                    body.path("message").asString("Cloud request failed (HTTP " + response.statusCode() + ")."));
        }
        return body;
    }

    static final class ApiException extends IOException {
        final int status;
        final String code;

        ApiException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }
}
