package com.example.copilot.cloud;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class BuildFileFilterTest {
    @TempDir Path root;

    @Test
    void stripsMavenOptionalDependenciesOnlyFromArchiveIncludingModules() throws Exception {
        String pom = """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                  <dependencies>
                    <dependency><groupId>com.vaadin</groupId><artifactId>vaadin-dev</artifactId><optional>true</optional></dependency>
                    <dependency><groupId>com.example</groupId><artifactId>plugin</artifactId><optional> TRUE </optional></dependency>
                    <dependency><groupId>com.vaadin</groupId><artifactId>vaadin-core</artifactId><optional>false</optional></dependency>
                    <dependency><groupId>com.example</groupId><artifactId>required</artifactId></dependency>
                  </dependencies>
                </project>
                """;
        Files.writeString(root.resolve("pom.xml"), pom);
        Files.createDirectories(root.resolve("module"));
        Files.writeString(root.resolve("module/pom.xml"), pom);
        try (var archive = ProjectArchive.create(root); var zip = new ZipFile(archive.path().toFile())) {
            for (String path : new String[]{"pom.xml", "module/pom.xml"}) {
                String filtered = new String(zip.getInputStream(zip.getEntry(path)).readAllBytes(), StandardCharsets.UTF_8);
                assertFalse(filtered.contains("vaadin-dev"));
                assertFalse(filtered.contains("<artifactId>plugin</artifactId>"));
                assertTrue(filtered.contains("vaadin-core"));
                assertTrue(filtered.contains("required"));
            }
        }
        assertEquals(pom, Files.readString(root.resolve("pom.xml")));
        assertEquals(pom, Files.readString(root.resolve("module/pom.xml")));
    }

    @Test
    void filtersGroovyAndKotlinDeclarationsWithoutRemovingOrdinaryOrCompileOnlyDependencies() throws Exception {
        String source = """
                configurations { optional }
                // developmentOnly("keep-comment")
                def message = "developmentOnly('keep-string')"
                dependencies {
                    implementation("keep-runtime")
                    compileOnly("keep-compile")
                    developmentOnly("drop-dev")
                    optional 'drop-groovy'
                    optional(
                        project(":drop-project")
                    ) {
                        exclude(group = "example")
                    }
                    add("developmentOnly", "drop-add")
                    add('optional', 'drop-optional-add')
                    testImplementation("keep-test")
                }
                """;
        for (String filename : new String[]{"build.gradle", "build.gradle.kts"}) {
            String filtered = new String(BuildFileFilter.filter(filename, source.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
            assertFalse(filtered.contains("drop-"));
            assertFalse(filtered.contains("exclude(group"));
            assertTrue(filtered.contains("keep-runtime"));
            assertTrue(filtered.contains("keep-compile"));
            assertTrue(filtered.contains("keep-test"));
            assertTrue(filtered.contains("keep-comment"));
            assertTrue(filtered.contains("keep-string"));
            assertTrue(filtered.contains("configurations { optional }"));
        }
    }

    @Test
    void handlesMultipleDeclarationsOnOneLineAndBracesInsideCommentsOrStrings() throws Exception {
        String source = """
                dependencies { optional("drop"); implementation("keep") }
                dependencies {
                    developmentOnly("drop-{string}") /* { comment } */ {
                        exclude group: 'drop-group'
                    }
                    implementation("keep-{string}")
                }
                """;
        String result = new String(BuildFileFilter.filter("build.gradle", source.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
        assertFalse(result.contains("drop"));
        assertTrue(result.contains("implementation(\"keep\")"));
        assertTrue(result.contains("keep-{string}"));
    }

    @Test
    void unchangedBuildFilesKeepTheirExactBytesAndExternalXmlIsRejected() throws Exception {
        byte[] pom = "<project><dependencies/></project>".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(pom, BuildFileFilter.filter("pom.xml", pom));
        byte[] gradle = "dependencies { implementation('keep') }\n".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(gradle, BuildFileFilter.filter("build.gradle", gradle));
        byte[] external = "<!DOCTYPE project SYSTEM 'file:///etc/passwd'><project/>".getBytes(StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> BuildFileFilter.filter("pom.xml", external));
    }
}
