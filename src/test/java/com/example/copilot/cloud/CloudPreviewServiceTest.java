package com.example.copilot.cloud;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipInputStream;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.vaadin.base.devserver.DevToolsMessageHandler;
import com.vaadin.flow.internal.JacksonUtils;
import com.vaadin.flow.server.VaadinServiceInitListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

import static org.junit.jupiter.api.Assertions.*;

class CloudPreviewServiceTest {
    @TempDir Path root;
    FakeCloud cloud;

    @BeforeEach
    void start() throws IOException {
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        cloud = new FakeCloud();
    }

    @AfterEach
    void stop() { if (cloud != null) cloud.close(); }

    private CloudPreviewService service(String email) {
        return service(email, Map::of);
    }

    private CloudPreviewService service(String email, java.util.function.Supplier<Map<String, String>> keys) {
        return new CloudPreviewService(new CloudPreviewClient(cloud.uri(), java.net.http.HttpClient.newHttpClient(), keys),
                () -> root, () -> email, () -> "machine-one");
    }

    @Test
    void registrationSendsAvailableLicenseKeysAndOmitsMissingOrBlankKeys() throws Exception {
        var keys = new AtomicReference<Map<String, String>>(Map.of());
        var client = new CloudPreviewClient(cloud.uri(), java.net.http.HttpClient.newHttpClient(), keys::get);
        List<Map<String, String>> cases = List.of(
                Map.of("proKey", "pro-test-secret", "offlineKey", "offline-test-jwt"),
                Map.of("proKey", "pro-only-secret"), Map.of("offlineKey", "offline-only-jwt"),
                Map.of(), Map.of("proKey", " ", "offlineKey", ""));
        for (Map<String, String> example : cases) {
            keys.set(example);
            client.create("stable-project-hash", "person@example.com", "prod");
            var body = cloud.creates.getLast();
            assertEquals("stable-project-hash", body.path("clientProjectId").asString());
            assertEquals("person@example.com", body.path("email").asString());
            assertEquals("prod", body.path("activeProfile").asString());
            for (String field : new String[]{"proKey", "offlineKey"}) {
                String expected = example.get(field);
                if (expected == null || expected.isBlank()) assertFalse(body.has(field));
                else assertEquals(expected, body.path(field).asString());
            }
        }
    }

    @Test
    void refreshesKeysDuringUploadAndNeverIncludesThemInBrowserStateOrProgress() throws Exception {
        var keys = new AtomicReference<>(Map.of("proKey", "first-pro-secret", "offlineKey", "first-offline-jwt"));
        var service = service("person@example.com", keys::get);
        var state = service.state();
        assertEquals("first-pro-secret", cloud.creates.getFirst().path("proKey").asString());
        assertFalse(state.containsKey("proKey"));
        assertFalse(state.containsKey("offlineKey"));
        keys.set(Map.of("proKey", "updated-pro-secret", "offlineKey", "updated-offline-jwt"));
        List<Map<String, Object>> progress = new ArrayList<>();
        var uploaded = service.upload("prod", progress::add);
        for (var request : cloud.creates.subList(1, cloud.creates.size())) {
            assertEquals("updated-pro-secret", request.path("proKey").asString());
            assertEquals("updated-offline-jwt", request.path("offlineKey").asString());
        }
        assertFalse(uploaded.toString().contains("updated-pro-secret"));
        assertFalse(uploaded.toString().contains("updated-offline-jwt"));
        assertTrue(progress.stream().noneMatch(message -> message.toString().contains("secret") || message.toString().contains("jwt")));
    }

    @Test
    void initialContextIsEntirelyLocalAndDoesNotLookUpAccountOrContactCloud() throws Exception {
        var service = new CloudPreviewService(new CloudPreviewClient(cloud.uri(), java.net.http.HttpClient.newHttpClient(), Map::of), () -> root,
                () -> { throw new AssertionError("Account lookup must wait for user interaction"); },
                () -> { throw new AssertionError("Machine ID is not needed for root detection"); });
        var context = service.localContext();
        assertEquals(root.toRealPath().toString(), context.get("projectRoot"));
        assertEquals(cloud.uri() + "/", context.get("serverUrl"));
        assertTrue(cloud.creates.isEmpty());
        assertEquals(0, cloud.statusReads.get());
        assertEquals(0, cloud.uploads.get());
    }

    @Test
    void discoversPluginServices() {
        assertTrue(ServiceLoader.load(DevToolsMessageHandler.class).stream()
                .anyMatch(provider -> provider.type() == CloudPreviewMessageHandler.class));
        assertTrue(ServiceLoader.load(VaadinServiceInitListener.class).stream()
                .anyMatch(provider -> provider.type() == CloudPreviewServiceInitListener.class));
        assertTrue(CloudPreviewServiceInitListener.scriptUrl().matches("context://copilot-cloud/cloud-plugin\\.js\\?v=[a-f0-9]{12}"));
    }

    @Test
    void registersUploadsMultipartZipAndReadsLifecycleAndPreviewLink() throws Exception {
        write("src/main/java/App.java", "class App {}");
        write(".mvn/wrapper/maven-wrapper.properties", "distributionUrl=test");
        write("mvnw", "#!/bin/sh");
        write("target/generated.txt", "excluded");
        write("node_modules/package/file.js", "excluded");
        write(".git/config", "excluded");
        write(".env", "secret");
        write("private.pem", "secret");
        write("data/local-config/password", "secret");
        Path outside = Files.createTempFile("cloud-plugin-test-", ".txt");
        try {
            Files.createSymbolicLink(root.resolve("linked-secret"), outside);
            var service = service("USER@example.com");
            var initial = service.state();
            assertEquals(root.toRealPath().toString(), initial.get("projectRoot"));
            assertEquals(true, initial.get("signedIn"));
            assertEquals(true, initial.get("canUpload"));
            assertEquals("prod", initial.get("activeProfile"));
            List<Map<String, Object>> progress = new ArrayList<>();
            var uploaded = service.upload("PROD", progress::add);
            assertEquals("UPLOADED", uploaded.get("status"));
            assertEquals(3, progress.size());
            assertEquals(1, cloud.uploads.get());
            assertEquals(Set.of("pom.xml", "src/main/java/App.java", ".mvn/wrapper/maven-wrapper.properties", "mvnw"),
                    cloud.zipEntries());
            var create = cloud.creates.getLast();
            assertEquals("prod", create.path("activeProfile").asString());
            assertEquals("user@example.com", create.path("email").asString());
            assertEquals(64, create.path("clientProjectId").asString().length());
            assertFalse(create.toString().contains(root.toString()));
            assertFalse(create.has("proKey"));
            cloud.status = "STARTING";
            assertEquals("STARTING", service.state().get("status"));
            cloud.status = "RUNNING";
            cloud.previewUrl = "http://preview.example.test";
            var running = service.state();
            assertEquals("RUNNING", running.get("deploymentStatus"));
            assertEquals(cloud.previewUrl, running.get("previewUrl"));
            assertEquals(true, running.get("canUpload"));
            assertTrue(cloud.statusReads.get() >= 3);
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void recoversExistingPreviewAfterPluginRestartWithoutChangingProfileOrUploading() throws Exception {
        cloud.status = "RUNNING";
        cloud.profile = "staging";
        cloud.previewUrl = "http://existing.example.test";
        var first = service("person@example.com").state();
        var afterRestart = service("person@example.com").state();
        assertEquals(first.get("projectId"), afterRestart.get("projectId"));
        assertEquals(cloud.previewUrl, afterRestart.get("previewUrl"));
        assertEquals("staging", afterRestart.get("activeProfile"));
        assertTrue(cloud.creates.stream().noneMatch(body -> body.has("activeProfile")));
        assertEquals(cloud.creates.getFirst().path("clientProjectId"), cloud.creates.getLast().path("clientProjectId"));
        assertEquals(0, cloud.uploads.get());
    }

    @Test
    void anonymousRequestsCannotRegisterOrUploadEvenWhenDirectlyInvokingBackend() throws Exception {
        var service = service(null);
        var state = service.state();
        assertEquals(false, state.get("signedIn"));
        assertEquals(false, state.get("canUpload"));
        assertEquals(root.toRealPath().toString(), state.get("projectRoot"));
        assertThrows(CloudPreviewService.LoginRequiredException.class, () -> service.upload("prod", ignored -> {}));
        assertTrue(cloud.creates.isEmpty());
        assertEquals(0, cloud.uploads.get());
    }

    @Test
    void rejectsInvalidProfilesAndWaitsForStartingDeployments() throws Exception {
        var service = service("person@example.com");
        assertThrows(IllegalArgumentException.class, () -> service.upload("prod,dev", ignored -> {}));
        assertTrue(cloud.creates.isEmpty());
        cloud.status = "STARTING";
        assertThrows(IllegalStateException.class, () -> service.upload("prod", ignored -> {}));
        assertEquals(0, cloud.uploads.get());
    }

    @Test
    void uploadsTheSameProjectRepeatedlyAndReplacesRunningAndFailedPreviews() throws Exception {
        var service = service("person@example.com");
        String id = (String) service.upload("prod", ignored -> {}).get("projectId");
        cloud.status = "RUNNING";
        cloud.previewUrl = "http://previous.example.test";
        var second = service.upload("staging", ignored -> {});
        assertEquals(id, second.get("projectId"));
        assertEquals("staging", second.get("activeProfile"));
        assertEquals(1, cloud.terminations.get());
        cloud.status = "FAILED";
        var third = service.upload("prod", ignored -> {});
        assertEquals(id, third.get("projectId"));
        assertEquals(3, cloud.uploads.get());
        assertEquals(2, cloud.terminations.get());
        assertEquals("UPLOADED", third.get("status"));
    }

    @Test
    void archiveFailureLeavesAnExistingRunningPreviewUntouched() throws Exception {
        cloud.status = "RUNNING";
        Files.delete(root.resolve("pom.xml"));
        assertThrows(IOException.class, () -> service("person@example.com").upload("prod", ignored -> {}));
        assertEquals(0, cloud.terminations.get());
        assertEquals(0, cloud.uploads.get());
        assertEquals("RUNNING", cloud.status);
    }

    @Test
    void retriesFailedAndMissingDeploymentsWithANewSnapshotOnEveryAttempt() throws Exception {
        var service = service("person@example.com");
        write("src/main/java/App.java", "class App { String version = \"first-snapshot\"; }");
        cloud.status = "FAILED";
        cloud.failure = Map.of("stage", "BUILD_IMAGE", "message", "Build failed");
        var failed = service.state();
        assertEquals(true, failed.get("canRetry"));
        assertEquals("Build failed", ((Map<?, ?>) failed.get("failure")).get("message"));
        var retried = service.upload("staging", ignored -> {});
        assertEquals("UPLOADED", retried.get("status"));
        assertEquals(1, cloud.uploads.get());
        assertEquals(1, cloud.terminations.get());
        assertTrue(cloud.zipText("src/main/java/App.java").contains("first-snapshot"));
        assertEquals("staging", cloud.profile);
        cloud.status = "RUNNING";
        cloud.deploymentStatus = "MISSING";
        assertEquals(true, service.state().get("canRetry"));
        write("src/main/java/App.java", "class App { String version = \"second-snapshot\"; }");
        service.upload("prod", ignored -> {});
        assertEquals(2, cloud.uploads.get());
        assertEquals(2, cloud.terminations.get());
        assertEquals(0, cloud.runs.get(), "a retry uploads new source instead of running the old archive");
        String source = cloud.zipText("src/main/java/App.java");
        assertTrue(source.contains("second-snapshot"));
        assertFalse(source.contains("first-snapshot"));
    }

    @Test
    void retryRequiresLoginAndWaitsUntilThePreviousDeploymentCanBeReplaced() throws Exception {
        assertThrows(CloudPreviewService.LoginRequiredException.class,
                () -> service(null).upload("prod", ignored -> {}));
        cloud.status = "STARTING";
        assertThrows(IllegalStateException.class,
                () -> service("person@example.com").upload("prod", ignored -> {}));
        assertEquals(0, cloud.terminations.get());
        assertEquals(0, cloud.uploads.get());
        assertEquals(0, cloud.runs.get());
    }

    @Test
    void httpLogsIncludeCorrelationAndRequestTimingWithoutAccountOrBodyContents() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(CloudPreviewClient.class);
        var previousLevel = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try (var ignored = org.slf4j.MDC.putCloseable("cloudPreviewRequestId", "test-cloud-trace")) {
            service("private-user@example.com", () -> Map.of("proKey", "private-pro-test-secret",
                    "offlineKey", "private-offline-test-jwt")).state();
            String logs = appender.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .collect(java.util.stream.Collectors.joining("\n"));
            assertTrue(logs.contains("id=test-cloud-trace method=POST"));
            assertTrue(logs.contains("method=GET"));
            assertTrue(logs.contains("elapsedMs="));
            assertFalse(logs.contains("private-user@example.com"));
            assertFalse(logs.contains(root.toString()));
            assertFalse(logs.contains("private-pro-test-secret"));
            assertFalse(logs.contains("private-offline-test-jwt"));
            assertEquals("test-cloud-trace", cloud.lastTraceId);
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }

    @Test
    void successfulStatusPollingIsQuietAtInfoButFailuresAreStillLogged() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(CloudPreviewClient.class);
        var previousLevel = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.INFO);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var service = service("person@example.com");
            service.state();
            appender.list.clear();
            service.state();
            service.state();
            assertTrue(appender.list.isEmpty(), "successful status polls should not emit INFO logs");
            cloud.statusError = 503;
            service.state();
            assertTrue(appender.list.stream().anyMatch(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN));
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }

    @Test
    void reportsTemporaryStatusErrorsAndRecoversOnNextPoll() throws Exception {
        var service = service("person@example.com");
        cloud.statusError = 503;
        var failed = service.state();
        assertEquals(true, failed.get("signedIn"));
        assertEquals(false, failed.get("canUpload"));
        assertEquals("DEPLOYMENT_STATUS_UNAVAILABLE", failed.get("errorCode"));
        cloud.statusError = 0;
        assertEquals(true, service.state().get("canUpload"));
        assertEquals(1, cloud.creates.size());
        cloud.statusError = 404;
        service.state();
        assertEquals(2, cloud.creates.size(), "missing server project is looked up again");
    }

    @Test
    void preventsOverlappingUploadsAndStillAllowsStatusPolling() throws Exception {
        cloud.uploadStarted = new CountDownLatch(1);
        cloud.finishUpload = new CountDownLatch(1);
        var service = service("person@example.com");
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var upload = tasks.submit(() -> service.upload("prod", ignored -> {}));
            try {
                assertTrue(cloud.uploadStarted.await(5, TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class, () -> service.upload("prod", ignored -> {}));
                var state = service.state();
                assertEquals(true, state.get("uploading"));
                assertEquals(false, state.get("canUpload"));
            } finally {
                cloud.finishUpload.countDown();
            }
            assertEquals("UPLOADED", upload.get(5, TimeUnit.SECONDS).get("status"));
        }
    }

    @Test
    void archiveIsRemovedAfterUseAndRequiresRootBuildFile() throws Exception {
        Path zip;
        try (var archive = ProjectArchive.create(root)) {
            zip = archive.path();
            assertTrue(Files.exists(zip));
        }
        assertFalse(Files.exists(zip));
        Files.delete(root.resolve("pom.xml"));
        assertThrows(IOException.class, () -> ProjectArchive.create(root));
    }

    @Test
    void projectIdentitySeparatesMachinesAndRoots() {
        assertNotEquals(CloudPreviewService.clientProjectId("one", root), CloudPreviewService.clientProjectId("two", root));
        assertNotEquals(CloudPreviewService.clientProjectId("one", root), CloudPreviewService.clientProjectId("one", root.resolve("other")));
    }

    private void write(String name, String content) throws IOException {
        Path path = root.resolve(name);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
    }

    /** Exercises the documented server protocol over real local HTTP, including multipart ZIP bytes. */
    private static final class FakeCloud implements AutoCloseable {
        final HttpServer server;
        final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        final String id = UUID.randomUUID().toString();
        final List<JsonNode> creates = new CopyOnWriteArrayList<>();
        final AtomicInteger uploads = new AtomicInteger();
        final AtomicInteger terminations = new AtomicInteger();
        final AtomicInteger runs = new AtomicInteger();
        final AtomicInteger statusReads = new AtomicInteger();
        final AtomicReference<byte[]> multipart = new AtomicReference<>();
        volatile String status = "CREATED";
        volatile String profile = "prod";
        volatile String previewUrl = "";
        volatile String deploymentStatus;
        volatile String lastTraceId;
        volatile Map<String, Object> failure = Map.of();
        volatile int statusError;
        volatile CountDownLatch uploadStarted;
        volatile CountDownLatch finishUpload;

        FakeCloud() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(workers);
            server.createContext("/api/v1/previews", this::handle);
            server.start();
        }

        URI uri() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort()); }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                lastTraceId = exchange.getRequestHeaders().getFirst("X-Request-ID");
                String path = exchange.getRequestURI().getPath();
                if (path.equals("/api/v1/previews") && exchange.getRequestMethod().equals("POST")) {
                    JsonNode body = JacksonUtils.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                    creates.add(body);
                    if (body.has("activeProfile")) profile = body.path("activeProfile").asString();
                    reply(exchange, 200, Map.of("id", id, "status", status, "activeProfile", profile, "created", false));
                } else if (path.equals("/api/v1/previews/" + id + "/upload")) {
                    if (!Set.of("CREATED", "TERMINATED").contains(status)) {
                        reply(exchange, 409, Map.of("code", "UPLOAD_NOT_ALLOWED", "message", "Terminate before replacing source"));
                        return;
                    }
                    multipart.set(exchange.getRequestBody().readAllBytes());
                    uploads.incrementAndGet();
                    if (uploadStarted != null) {
                        uploadStarted.countDown();
                        try { finishUpload.await(5, TimeUnit.SECONDS); }
                        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                    status = "UPLOADED";
                    reply(exchange, 202, Map.of("id", id, "status", status));
                } else if (path.equals("/api/v1/previews/" + id + "/terminate")) {
                    terminations.incrementAndGet();
                    status = "TERMINATED";
                    previewUrl = "";
                    reply(exchange, 200, Map.of("id", id, "status", status));
                } else if (path.equals("/api/v1/previews/" + id + "/run")) {
                    if (!status.equals("TERMINATED")) {
                        reply(exchange, 409, Map.of("code", "PROJECT_NOT_RUNNABLE", "message", "Must terminate first"));
                        return;
                    }
                    runs.incrementAndGet();
                    status = "RUNNING";
                    deploymentStatus = "RUNNING";
                    failure = Map.of();
                    previewUrl = "http://restarted.example.test";
                    reply(exchange, 200, Map.of("id", id, "status", status, "previewUrl", previewUrl, "activeProfile", profile));
                } else if (path.equals("/api/v1/previews/" + id + "/status")) {
                    statusReads.incrementAndGet();
                    if (statusError != 0) {
                        reply(exchange, statusError, Map.of("code", "DEPLOYMENT_STATUS_UNAVAILABLE", "message", "Status unavailable"));
                    } else {
                        reply(exchange, 200, Map.of("id", id, "status", status,
                                "deploymentStatus", deploymentStatus == null ? status.equals("RUNNING") ? "RUNNING" : "NOT_DEPLOYED" : deploymentStatus,
                                "previewUrl", previewUrl, "activeProfile", profile, "remainingSeconds", 1200, "failure", failure));
                    }
                } else {
                    reply(exchange, 404, Map.of("code", "NOT_FOUND", "message", "Unknown route"));
                }
            }
        }

        private void reply(HttpExchange exchange, int status, Map<String, Object> body) throws IOException {
            byte[] bytes = JacksonUtils.writeValue(body).toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }

        private ZipInputStream uploadedZip() {
            byte[] body = multipart.get();
            String content = new String(body, StandardCharsets.ISO_8859_1);
            assertTrue(content.contains("name=\"file\"; filename=\"project.zip\""));
            int start = content.indexOf("\r\n\r\n") + 4;
            return new ZipInputStream(new ByteArrayInputStream(body, start, body.length - start));
        }

        Set<String> zipEntries() throws IOException {
            var entries = new java.util.HashSet<String>();
            try (var zip = uploadedZip()) {
                java.util.zip.ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) entries.add(entry.getName());
            }
            return entries;
        }

        String zipText(String path) throws IOException {
            try (var zip = uploadedZip()) {
                java.util.zip.ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    if (entry.getName().equals(path)) return new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
            throw new AssertionError("Missing ZIP entry: " + path);
        }

        @Override
        public void close() { server.stop(0); workers.close(); }
    }
}
