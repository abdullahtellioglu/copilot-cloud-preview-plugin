package com.example.copilot.cloud;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import tools.jackson.databind.JsonNode;

/** Coordinates idempotent registration, source upload, and recoverable status reads. */
final class CloudPreviewService {
    private final CloudPreviewClient client;
    private final Supplier<Path> projectRoot;
    private final Supplier<String> email;
    private final Supplier<String> machineId;
    private final Map<String, ProjectState> projects = new ConcurrentHashMap<>();

    CloudPreviewService(CloudPreviewClient client, Supplier<Path> projectRoot,
            Supplier<String> email, Supplier<String> machineId) {
        this.client = client;
        this.projectRoot = projectRoot;
        this.email = email;
        this.machineId = machineId;
    }

    Map<String, Object> localContext() throws IOException {
        // No account lookup, registration, or cloud HTTP calls during panel initialization.
        return Map.of("projectRoot", projectRoot.get().toRealPath().toString(), "serverUrl", client.serverUrl());
    }

    Map<String, Object> state() throws IOException, InterruptedException {
        Context context = context();
        Map<String, Object> result = base(context);
        if (context.email == null) return result;
        ProjectState project = project(context);
        result.put("uploading", project.uploading.get());
        try {
            String id = ensureProject(context, project);
            result.put("projectId", id);
            JsonNode status;
            try {
                status = client.status(id);
            } catch (CloudPreviewClient.ApiException e) {
                if (e.status != 404) throw e;
                // Recover if a development server database has been reset.
                synchronized (project) { project.id = null; }
                status = client.status(ensureProject(context, project));
            }
            addStatus(result, status);
            result.put("canUpload", !project.uploading.get() && !transitionInProgress(status));
            result.put("canRetry", !project.uploading.get() && retryEligible(status));
        } catch (IOException e) {
            result.putAll(error(e));
        }
        return result;
    }

    Map<String, Object> upload(String requestedProfile, Consumer<Map<String, Object>> progress)
            throws IOException, InterruptedException {
        Context context = context();
        if (context.email == null) throw new LoginRequiredException();
        String profile = normalizeProfile(requestedProfile);
        ProjectState project = project(context);
        if (!project.uploading.compareAndSet(false, true)) {
            throw new IllegalStateException("An upload for this project is already in progress.");
        }
        try {
            progress.accept(Map.of("phase", "Creating or finding project…"));
            JsonNode registered;
            synchronized (project) {
                // Find the existing deployment without attempting to change its active profile yet.
                registered = client.create(context.clientId, context.email, null);
                project.id = requiredId(registered);
            }
            if (transitionInProgress(registered)) {
                throw new IllegalStateException("The previous deployment is still starting or stopping. "
                        + "Wait for it to finish, then upload again.");
            }
            progress.accept(Map.of("phase", "Packaging project source…", "projectId", project.id));
            try (ProjectArchive archive = ProjectArchive.create(context.root)) {
                // Validate and package first so a local archive error never stops a working preview.
                stopPrevious(project, registered, progress);
                synchronized (project) {
                    project.id = requiredId(client.create(context.clientId, context.email, profile));
                }
                progress.accept(Map.of("phase", "Uploading source ZIP…", "projectId", project.id));
                JsonNode uploaded = client.upload(project.id, archive.path());
                Map<String, Object> result = base(context);
                addStatus(result, uploaded);
                result.put("activeProfile", profile);
                result.put("uploading", false);
                result.put("phase", "Upload accepted. Waiting for deployment…");
                return result;
            }
        } finally {
            project.uploading.set(false);
        }
    }

    private static String normalizeProfile(String requestedProfile) {
        String profile = requestedProfile == null ? "prod" : requestedProfile.trim().toLowerCase(Locale.ROOT);
        if (!profile.matches("[a-z0-9][a-z0-9_-]{0,63}")) {
            throw new IllegalArgumentException("Profile must contain 1–64 letters, digits, underscores or hyphens.");
        }
        return profile;
    }

    private void stopPrevious(ProjectState project, JsonNode current, Consumer<Map<String, Object>> progress)
            throws IOException, InterruptedException {
        if (uploadAllowed(current)) return;
        progress.accept(Map.of("phase", "Stopping the previous preview…", "projectId", project.id));
        JsonNode stopped = client.terminate(project.id);
        long deadline = System.nanoTime() + java.time.Duration.ofMinutes(2).toNanos();
        while (!uploadAllowed(stopped)) {
            if (!"TERMINATING".equals(stopped.path("status").asString("")) || System.nanoTime() >= deadline) {
                throw new IOException("The previous preview could not be stopped. Refresh status before retrying.");
            }
            Thread.sleep(2000);
            stopped = client.status(project.id);
        }
    }

    private Context context() throws IOException {
        // The browser cannot select a different local directory or supply an account email.
        Path root = projectRoot.get().toRealPath();
        String user = email.get();
        if (user == null || user.isBlank()) return new Context(root, null, "");
        user = user.trim().toLowerCase(Locale.ROOT);
        String machine = machineId.get();
        if (machine == null || machine.isBlank()) throw new IOException("Vaadin machine ID is unavailable.");
        return new Context(root, user, clientProjectId(machine, root));
    }

    static String clientProjectId(String machineId, Path root) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest((machineId + "\0" + root).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private ProjectState project(Context context) {
        return projects.computeIfAbsent(context.email + "\0" + context.clientId, ignored -> new ProjectState());
    }

    private String ensureProject(Context context, ProjectState project) throws IOException, InterruptedException {
        synchronized (project) {
            if (project.id == null) {
                // Omitting the profile recovers an existing project without changing its profile.
                project.id = requiredId(client.create(context.clientId, context.email, null));
            }
            return project.id;
        }
    }

    private static String requiredId(JsonNode body) throws IOException {
        String id = body.path("id").asString("");
        try { return java.util.UUID.fromString(id).toString(); }
        catch (IllegalArgumentException e) { throw new IOException("Cloud server returned an invalid project ID."); }
    }

    private Map<String, Object> base(Context context) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("projectRoot", context.root.toString());
        result.put("serverUrl", client.serverUrl());
        result.put("signedIn", context.email != null);
        result.put("email", context.email == null ? "" : context.email);
        result.put("canUpload", false);
        return result;
    }

    private static boolean uploadAllowed(JsonNode status) {
        return java.util.Set.of("CREATED", "TERMINATED").contains(status.path("status").asString(""));
    }

    private static boolean transitionInProgress(JsonNode status) {
        return java.util.Set.of("STARTING", "TERMINATING").contains(status.path("status").asString(""));
    }

    private static boolean retryEligible(JsonNode status) {
        return "FAILED".equals(status.path("status").asString(""))
                || java.util.Set.of("FAILED", "MISSING").contains(status.path("deploymentStatus").asString(""));
    }

    private static void addStatus(Map<String, Object> result, JsonNode body) throws IOException {
        result.put("projectId", requiredId(body));
        for (String key : new String[]{"status", "deploymentStatus", "previewUrl", "activeProfile", "expiresAt"}) {
            result.put(key, body.path(key).asString(""));
        }
        result.put("remainingSeconds", body.path("remainingSeconds").asLong(0));
        result.put("failure", body.path("failure").isObject() ? Map.of(
                "stage", body.path("failure").path("stage").asString(""),
                "message", body.path("failure").path("message").asString("")) : Map.of());
    }

    static Map<String, Object> error(Exception error) {
        String code = error instanceof CloudPreviewClient.ApiException api ? api.code
                : error instanceof LoginRequiredException ? "LOGIN_REQUIRED" : "PREVIEW_ERROR";
        String message = error instanceof java.net.ConnectException ? "Cannot connect to the cloud server."
                : error instanceof java.net.http.HttpTimeoutException ? "The cloud server request timed out."
                : error instanceof IOException || error instanceof IllegalArgumentException
                        || error instanceof IllegalStateException ? error.getMessage() : "The preview request failed.";
        return Map.of("error", message == null ? "The preview request failed." : message, "errorCode", code);
    }

    private record Context(Path root, String email, String clientId) {}

    private static final class ProjectState {
        String id;
        final AtomicBoolean uploading = new AtomicBoolean();
    }

    static final class LoginRequiredException extends IllegalStateException {
        LoginRequiredException() { super("Sign in with Vaadin before uploading a project."); }
    }
}
