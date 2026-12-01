package com.example.copilot.cloud;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Creates source archives without generated output, local credentials, or symlink targets. */
final class ProjectArchive implements AutoCloseable {
    private static final Set<String> EXCLUDED_DIRECTORIES = Set.of(".git", ".idea", ".vscode", "target", "build",
            "node_modules", ".gradle", ".vaadin", ".aws", ".ssh", ".codex", ".agents", ".claude", "data");
    private static final long MAX_ZIP = 100L * 1024 * 1024;
    private static final long MAX_SOURCE = 1024L * 1024 * 1024;
    private static final int MAX_FILES = 100_000;
    private final Path zip;

    private ProjectArchive(Path zip) {
        this.zip = zip;
    }

    static ProjectArchive create(Path detectedRoot) throws IOException {
        Path root = detectedRoot.toRealPath();
        if (!Files.isRegularFile(root.resolve("pom.xml"), LinkOption.NOFOLLOW_LINKS)
                && !Files.isRegularFile(root.resolve("build.gradle"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("The detected project root must contain pom.xml or build.gradle.");
        }
        Path zip = Files.createTempFile("copilot-cloud-source-", ".zip");
        try {
            try (var output = new ZipOutputStream(new LimitedOutputStream(Files.newOutputStream(zip), MAX_ZIP))) {
                Files.walkFileTree(root, new SimpleFileVisitor<>() {
                    long total;
                    int entries;

                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
                        return !dir.equals(root) && EXCLUDED_DIRECTORIES.contains(dir.getFileName().toString())
                                ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                        if (!attributes.isRegularFile() || excludedFile(file.getFileName().toString())) {
                            return FileVisitResult.CONTINUE;
                        }
                        if (++entries > MAX_FILES) throw new IOException("Project contains more than 100,000 files.");
                        String name = root.relativize(file).toString().replace('\\', '/');
                        output.putNextEntry(new ZipEntry(name));
                        if (BuildFileFilter.appliesTo(file.getFileName().toString())) {
                            if (attributes.size() > 4 * 1024 * 1024) throw new IOException("Build file exceeds 4 MB: " + name);
                            byte[] original;
                            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                                original = input.readNBytes(4 * 1024 * 1024 + 1);
                            }
                            if (original.length > 4 * 1024 * 1024) throw new IOException("Build file exceeds 4 MB: " + name);
                            byte[] filtered = BuildFileFilter.filter(file.getFileName().toString(), original);
                            total += filtered.length;
                            if (total > MAX_SOURCE) throw new IOException("Project source exceeds 1 GB.");
                            output.write(filtered);
                            output.closeEntry();
                            return FileVisitResult.CONTINUE;
                        }
                        // NOFOLLOW_LINKS also guards against a file replaced by a symlink during traversal.
                        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                            byte[] buffer = new byte[8192];
                            int count;
                            while ((count = input.read(buffer)) != -1) {
                                total += count;
                                if (total > MAX_SOURCE) throw new IOException("Project source exceeds 1 GB.");
                                output.write(buffer, 0, count);
                            }
                        }
                        output.closeEntry();
                        return FileVisitResult.CONTINUE;
                    }
                });
            }
            return new ProjectArchive(zip);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(zip);
            throw e;
        }
    }

    private static boolean excludedFile(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.equals(".env") || lower.startsWith(".env.") || lower.equals("prokey")
                || lower.equals("offlinekey") || lower.endsWith(".pem") || lower.endsWith(".key")
                || lower.endsWith(".p12") || lower.endsWith(".jks");
    }

    Path path() { return zip; }

    @Override
    public void close() throws IOException { Files.deleteIfExists(zip); }

    private static final class LimitedOutputStream extends java.io.FilterOutputStream {
        private final long limit;
        private long written;

        LimitedOutputStream(OutputStream output, long limit) { super(output); this.limit = limit; }

        @Override
        public void write(int value) throws IOException {
            check(1);
            out.write(value);
        }

        @Override
        public void write(byte[] bytes, int offset, int length) throws IOException {
            check(length);
            out.write(bytes, offset, length);
        }

        private void check(int length) throws IOException {
            written += length;
            if (written > limit) throw new IOException("Source ZIP exceeds the server's 100 MB upload limit.");
        }
    }
}
