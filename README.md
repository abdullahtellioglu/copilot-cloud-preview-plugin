# Copilot Cloud Preview Plugin

> **Disclaimer:** This project is a proof of concept (POC) for experimentation and demonstration only. **Do not use it in production.** It is provided as-is, without warranties. Use it at your own risk. The author accepts no responsibility for any damage, data loss, security incidents, costs, or other adverse consequences resulting from its use.

A standalone JAR that adds **Cloud Preview** to **Vaadin Copilot Test mode**. It targets Vaadin 25.4.0-beta4 and uses the Vaadin BOM to select matching Copilot and Flow APIs. All platform dependencies are provided by the host; the plugin does not bundle or shade them. JSON operations reuse Flow's `JacksonUtils`.

## Use

1. Install with JDK 21 or newer and `./mvnw clean install`.
2. Add the dependency below to a Vaadin application and restart it in development mode.
3. Open Copilot, switch to **Test**, then open **Cloud Preview**.
4. Check the detected project root and profile (defaults to `prod`), then click **Upload**.

```xml
<dependency>
    <groupId>com.github.abdullahtellioglu</groupId>
    <artifactId>copilot-cloud-preview-plugin</artifactId>
    <version>0.0.1</version>
    <optional>true</optional>
</dependency>
```

The distributable is `target/copilot-cloud-plugin-1.0-SNAPSHOT.jar`. A host Vaadin application is required; this project is a plugin library.

The root field comes from `ProjectFileManager.get().getProjectRoot()` and is read-only. Upload stays disabled until root detection completes. Opening the panel detects local context first, then automatically fetches project information from the cloud server. It does not upload source until Upload is clicked. The backend always uses that detected root, ignoring any browser-supplied path or email. Profile names follow the server's 1–64 character letters/digits/underscore/hyphen format.

The fields and upload control use Vaadin components. While uploading or waiting on a deployment, the disabled upload button shows the current progress or project status. The panel header has a refresh icon for an immediate status check. The cloud server URL and last update time are plain text below the preview information. There is no help popover or client diagnostic logging.

When signed out, the button reads **Upload (Vaadin login required)**. Clicking it calls Copilot's existing `window.Vaadin.copilot._uiState.setLoginCheckActive(true)`. The panel reads Copilot's existing `userInfo` state; there is no plugin login handler, injected login script, separate popup, or credential form. The upload backend also requires user information verified by Copilot, and uses that account's email.


Add the JitPack repository to your pom.xml to add this repository as dependency:

```xml
<repositories>
    <repository>
        <id>jitpack.io</id>
        <url>https://jitpack.io</url>
    </repository>
</repositories>
```

## Cloud connection

Set `ENVIRONMENT=local` on the host application to use **http://localhost:8000**. Every other value, including an unset environment, uses **http://www.vaadinpreview-feature.win**. The JVM property `-Denvironment=local` is also supported and takes precedence over `ENVIRONMENT`.

An explicit server URL still overrides environment-based selection. Set either:

```sh
-Dcopilot.cloud.server-url=http://localhost:8000
# or
COPILOT_CLOUD_SERVER_URL=http://localhost:8000
```

The plugin uses controls already loaded by Copilot and does not add hidden components to the host UI or change its frontend dependencies when a panel opens. Upload and refresh buttons prevent form submission and event propagation.

The JVM property takes precedence. Network calls run from the host application's Java process, so localhost refers to that process's machine. No browser CORS configuration is needed.

The plugin uses the API in `~/Desktop/Vaadin/Projects/cloud-management-system`:

- `POST /api/v1/previews` creates or finds the project using a SHA-256 hash of Vaadin's machine ID and the canonical project root, scoped by the verified user's email. The hash input is the machine ID, a null byte separator, and the canonical absolute path. Raw machine ID and project path are not sent to the cloud server.
- `POST /api/v1/previews/{id}/upload` streams the source ZIP as multipart field `file`. Successful upload queues deployment on the server.
- `GET /api/v1/previews/{id}/status` returns lifecycle, deployment status, preview URL, and expiry information.

Opening the panel or clicking the header refresh icon creates or finds the server record without changing an existing profile or uploading source. Existing preview links appear below the upload button, alongside explanations for queued, starting, failed, stopped, or missing-link states. Clicking **Upload** packages the project, prepares the selected profile, and uploads it. While open, the panel polls status every two seconds while visible in Test mode, with one status request at a time. Temporary failures retry with backoff up to 30 seconds. Polling pauses when the tab is hidden, the panel is closed, or another Copilot mode is active, and resumes when visible again. Running previews keep polling to track expiry and runtime changes.

An existing project's preview link is recovered through idempotent registration when the panel opens after a browser or application restart. **Upload again** reuses the same server project ID. The plugin packages and validates source before stopping a queued, running, or failed previous deployment, then updates the profile and uploads replacement source. **Retry deployment** on a failed or missing preview packages a fresh snapshot of the current project and uses the same replacement upload flow. It does not run an old server archive. Starting or terminating deployments must finish their transition before another upload, as required by the server API. Failed upload requests are not retried automatically; status polling continues so an accepted upload can still be detected after a response timeout.

The referenced cloud server currently has unauthenticated REST endpoints. The plugin requires Vaadin login before upload; it does not add authentication to the cloud server. Project registration includes the locally available `proKey` from `LocalProKey.get().getProKey()` and `offlineKey` from `LocalOfflineKey.get().getJwtData()`, alongside `clientProjectId`, `email`, and the selected profile when applicable. Keys are read on every registration; missing or blank keys are omitted to preserve previously stored server values. They are sent only from Java to the configured cloud server, never to the browser or inside the source ZIP, and are not logged.

## Source archive

The archive contains files relative to the detected root, which must contain `pom.xml` or `build.gradle` as required by the server. Maven/Gradle wrappers are included. Symbolic links are skipped. The plugin excludes directories named `.git`, `.idea`, `.vscode`, `target`, `build`, `node_modules`, `.gradle`, `.vaadin`, `.aws`, `.ssh`, `.codex`, `.agents`, `.claude`, and `data`. It also excludes `.env`/`.env.*`, `proKey`, `offlineKey`, and files ending in `.pem`, `.key`, `.p12`, or `.jks`.

Before adding build files to the ZIP, the plugin removes Maven dependencies marked `<optional>true</optional>`. In Gradle dependency blocks it removes `developmentOnly` and `optional` declarations, including `add("developmentOnly", ...)` and `add("optional", ...)`. This applies to nested module POMs and Gradle scripts, including Kotlin scripts inside a supported project. Ordinary, `compileOnly`, and test dependencies remain. Only the archived copies change; local build files are untouched. The current server still requires `pom.xml` or `build.gradle` at its build root, so Kotlin-only Gradle roots require server support.

These fixed exclusions do not interpret `.gitignore`. Other source files, including untracked files, are included. Source is capped at 100,000 files and 1 GB uncompressed; the ZIP is capped at 100 MB. Temporary archives are deleted after the upload attempt.

## Development and checks

- `CloudPreviewService`: registration, upload coordination, stable project identity, and status recovery.
- `CloudPreviewClient`: HTTP API and streaming multipart upload.
- `ProjectArchive`: source archive creation and cleanup.
- `CloudPreviewMessageHandler`: asynchronous development-tools commands for state and upload.
- `cloud-plugin.js`: Test-mode panel, native Copilot login check, and polling lifecycle.

```sh
./mvnw clean verify
node --test src/test/js/cloud-plugin.test.mjs
```

Java tests use a local HTTP fixture to exercise registration, real multipart ZIP bytes, lifecycle polling, existing link recovery, login enforcement, concurrency, and error recovery. They need permission to bind a localhost port. Browser-module contract tests require Node.js 20+ and check native login integration, Test-mode registration, polling, retry, visibility, and preview links without launching a browser. A real deployment is triggered only by clicking Upload in a host application.

## Server-side diagnostics

Java logs under `com.example.copilot.cloud` keep upload operations and progress at INFO and failures at WARN. Routine state commands, successful HTTP status polls, request-start details, and response metadata are DEBUG only. Set `logging.level.com.example.copilot.cloud=DEBUG` in the host application to see those details when troubleshooting. An `X-Request-ID` header correlates cloud requests. JSON bodies, account emails, license keys, and ZIP contents are not logged. Browser diagnostic logs are disabled.

Browser module URLs include a hash of the packaged JavaScript to avoid stale cached assets after a rebuild. Restart the host application and refresh its page once after updating the plugin JAR.
