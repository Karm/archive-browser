package io.github.fileserver.ssg;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class BuildJobProcessorTest {

    @Inject
    BuildJobProcessor processor;

    @Inject
    ObjectMapper objectMapper;

    private Path tempDir;

    @BeforeEach
    void setUp() throws IOException {
        tempDir = Files.createTempDirectory("build-job-test");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (tempDir != null && Files.exists(tempDir)) {
            Files.walk(tempDir)
                    .sorted(Comparator.reverseOrder()) // Delete files before directories
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException e) {
                            // Ignore
                        }
                    });
        }
    }

    @Test
    void testSimpleBuildJob() throws Exception {
        // Create simple job structure
        final Path jobDir = tempDir.resolve("simple-job");
        final Path buildsDir = jobDir.resolve("builds");
        Files.createDirectories(buildsDir);
        // Build 1: SUCCESS with archive
        createBuild(buildsDir, "1", "SUCCESS", true, 3, null);
        // Build 2: FAILURE no archive
        createBuild(buildsDir, "2", "FAILURE", false, 0, null);
        // Process
        processor.processBuildJob(jobDir);
        // Verify job-summary.json
        final Path summaryPath = jobDir.resolve("job-summary.json");
        assertTrue(Files.exists(summaryPath), "job-summary.json should exist");
        final Map<String, Object> summary = objectMapper.readValue(summaryPath.toFile(), Map.class);
        assertEquals("build", summary.get("jobType"));
        final List<Map<String, Object>> builds = (List<Map<String, Object>>) summary.get("builds");
        assertNotNull(builds, "builds array should exist");
        // Build 1 has archive, build 2 doesn't - only build 1 should be in output
        assertEquals(1, builds.size());
        assertEquals("builds/1", summary.get("latestSuccessfulPath"));
        assertEquals("1", summary.get("latestSuccessfulBuild"));
        // Verify index.html exists
        final Path indexPath = jobDir.resolve("index.html");
        assertTrue(Files.exists(indexPath), "index.html should exist");
    }

    @Test
    void testMatrixBuildJob() throws Exception {
        // Create matrix job structure
        final Path jobDir = tempDir.resolve("matrix-job");
        final Path config1 = jobDir.resolve("configurations/axis-OS/linux/axis-ARCH/x64/builds");
        final Path config2 = jobDir.resolve("configurations/axis-OS/linux/axis-ARCH/arm64/builds");
        Files.createDirectories(config1);
        Files.createDirectories(config2);
        // Config 1: Build 10
        createBuild(config1, "10", "SUCCESS", true, 2, null);
        // Config 2: Build 10 and 11
        createBuild(config2, "10", "FAILURE", false, 0, null);
        createBuild(config2, "11", "SUCCESS", true, 5, null);
        // Process
        processor.processBuildJob(jobDir);
        // Verify summary
        final Path summaryPath = jobDir.resolve("job-summary.json");
        final Map<String, Object> summary = objectMapper.readValue(summaryPath.toFile(), Map.class);
        final List<Map<String, Object>> builds = (List<Map<String, Object>>) summary.get("builds");
        assertNotNull(builds, "builds array should exist");
        assertEquals(2, builds.size(), "Should have 2 build numbers (10 and 11)");
        // Latest successful should be build 11 (most recent by timestamp)
        assertEquals("11", summary.get("latestSuccessfulBuild"));
        assertTrue(summary.get("latestSuccessfulPath").toString().contains("/11"));
    }

    @Test
    void testTestedStatus() throws Exception {
        final Path jobDir = tempDir.resolve("tested-job");
        final Path buildsDir = jobDir.resolve("builds");
        Files.createDirectories(buildsDir);
        // Build 1: Untested
        createBuild(buildsDir, "1", "SUCCESS", true, 1, null);
        // Build 2: Tested (no URL)
        createBuild(buildsDir, "2", "SUCCESS", true, 1, "");
        // Build 3: Tested (with URL)
        createBuild(buildsDir, "3", "SUCCESS", true, 1, "https://example.com/test");
        processor.processBuildJob(jobDir);
        final Path summaryPath = jobDir.resolve("job-summary.json");
        final Map<String, Object> summary = objectMapper.readValue(summaryPath.toFile(), Map.class);
        final List<Map<String, Object>> builds = (List<Map<String, Object>>) summary.get("builds");
        // All three builds have archives, so all should be present
        assertEquals(3, builds.size());
        // Find each build and check tested status
        final Map<String, Object> build3 = builds.get(0); // Most recent (by timestamp)
        final List<Map<String, Object>> configs3 = (List<Map<String, Object>>) build3.get("configurations");
        assertEquals("Tested", configs3.get(0).get("testedStatus"));
        assertEquals("https://example.com/test", configs3.get(0).get("testedUrl"));
        final Map<String, Object> build2 = builds.get(1);
        final List<Map<String, Object>> configs2 = (List<Map<String, Object>>) build2.get("configurations");
        assertEquals("Tested", configs2.get(0).get("testedStatus"));
        assertNull(configs2.get(0).get("testedUrl"));
        final Map<String, Object> build1 = builds.get(2); // Oldest
        final List<Map<String, Object>> configs1 = (List<Map<String, Object>>) build1.get("configurations");
        assertEquals("Untested", configs1.get(0).get("testedStatus"));
        assertNull(configs1.get(0).get("testedUrl"));
    }

    @Test
    void testBuildStatusParsing() throws Exception {
        final Path jobDir = tempDir.resolve("status-job");
        final Path buildsDir = jobDir.resolve("builds");
        Files.createDirectories(buildsDir);
        createBuild(buildsDir, "1", "SUCCESS", true, 1, null);
        createBuild(buildsDir, "2", "FAILURE", true, 1, null);
        createBuild(buildsDir, "3", "UNSTABLE", true, 1, null);
        createBuild(buildsDir, "4", "ABORTED", true, 1, null);
        processor.processBuildJob(jobDir);
        final Path summaryPath = jobDir.resolve("job-summary.json");
        final Map<String, Object> summary = objectMapper.readValue(summaryPath.toFile(), Map.class);
        final List<Map<String, Object>> builds = (List<Map<String, Object>>) summary.get("builds");
        // Sorted by timestamp descending (4, 3, 2, 1)
        assertEquals(4, builds.size());
        final List<Map<String, Object>> configs0 = (List<Map<String, Object>>) builds.get(0).get("configurations");
        assertEquals("ABORTED", configs0.get(0).get("status"));
        final List<Map<String, Object>> configs1 = (List<Map<String, Object>>) builds.get(1).get("configurations");
        assertEquals("UNSTABLE", configs1.get(0).get("status"));
        final List<Map<String, Object>> configs2 = (List<Map<String, Object>>) builds.get(2).get("configurations");
        assertEquals("FAILURE", configs2.get(0).get("status"));
        final List<Map<String, Object>> configs3 = (List<Map<String, Object>>) builds.get(3).get("configurations");
        assertEquals("SUCCESS", configs3.get(0).get("status"));
    }

    @Test
    void testLatestSuccessfulRequiresArchive() throws Exception {
        final Path jobDir = tempDir.resolve("archive-req-job");
        final Path buildsDir = jobDir.resolve("builds");
        Files.createDirectories(buildsDir);
        // Build 1: SUCCESS but no archive
        createBuild(buildsDir, "1", "SUCCESS", false, 0, null);
        // Build 2: SUCCESS with archive
        createBuild(buildsDir, "2", "SUCCESS", true, 1, null);
        processor.processBuildJob(jobDir);
        final Path summaryPath = jobDir.resolve("job-summary.json");
        final Map<String, Object> summary = objectMapper.readValue(summaryPath.toFile(), Map.class);
        // Latest successful should be build 2 (only one with archive)
        assertEquals("builds/2", summary.get("latestSuccessfulPath"));
        assertEquals("2", summary.get("latestSuccessfulBuild"));
        // Only build 2 should be in the builds list (build 1 has no archive)
        final List<Map<String, Object>> builds = (List<Map<String, Object>>) summary.get("builds");
        assertEquals(1, builds.size());
        assertEquals("2", builds.get(0).get("build"));
    }

    private void createBuild(Path buildsDir, String buildIdentifier, String status,
            boolean hasArchive, int archiveFileCount, String testedUrl) throws IOException {
        final Path buildDir = buildsDir.resolve(buildIdentifier);
        Files.createDirectories(buildDir);
        // Create log file
        final Path logFile = buildDir.resolve("log");
        final String logContent = String.format("Build log...\nFinished: %s\n", status);
        Files.writeString(logFile, logContent);
        // Create .processed timestamp file
        final Path processedFile = buildDir.resolve(".processed");
        Files.writeString(processedFile, String.valueOf(System.currentTimeMillis()));
        // Small delay to ensure timestamps are distinct
        try {
            Thread.sleep(5);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // Create archive directory
        if (hasArchive) {
            final Path archiveDir = buildDir.resolve("archive");
            Files.createDirectories(archiveDir);
            for (int i = 0; i < archiveFileCount; i++) {
                Files.writeString(archiveDir.resolve("file" + i + ".tar.gz"), "fake archive");
            }
        }
        // Create .tested file
        if (testedUrl != null) {
            final Path testedFile = buildDir.resolve(".tested");
            Files.writeString(testedFile, testedUrl);
        }
    }
}
