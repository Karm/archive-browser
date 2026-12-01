package io.github.fileserver.ssg;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static java.time.Instant.ofEpochMilli;

@ApplicationScoped
public class BuildJobProcessor {

    private static final Logger LOG = Logger.getLogger(BuildJobProcessor.class);

    // File markers (reuse from WatcherService)
    private static final String DONE_MARKER = WatcherService.DONE_MARKER;
    private static final String PROCESSING_MARKER = WatcherService.PROCESSING_MARKER;

    // Directory and file names
    private static final String ARCHIVE_DIR = WatcherService.ARCHIVE_DIR;
    private static final String LOG_FILE = WatcherService.LOG_FILE;
    private static final String TESTED_MARKER = ".tested";
    private static final String BUILD_XML = "build.xml";

    // CSS resource paths
    private static final String BUILD_JOB_CSS_PATH = "css/build-job.css";
    private static final String FALLBACK_CSS_PATH = "css/fallback.css";

    // Template paths
    private static final String BUILD_JOB_TEMPLATE = "build-job.html";
    private static final String FALLBACK_TEMPLATE = "fallback.html";

    // Buffer size for reading log file tail
    private static final int LOG_TAIL_BUFFER_SIZE = 65_536;

    @Inject
    ObjectMapper objectMapper;

    @Inject
    io.quarkus.qute.Engine quteEngine;

    /**
     * Process build job (non-JUnit) - groups builds by number across configurations
     */
    public void processBuildJob(Path jobDir) throws Exception {
        LOG.infof("Processing build job: %s", jobDir);
        // Find all builds/ directories recursively (for matrix jobs)
        final List<BuildConfiguration> configs = new ArrayList<>();
        findBuildsDirectories(jobDir, jobDir, configs);
        if (configs.isEmpty()) {
            LOG.warnf("No builds/ directories found in %s", jobDir);
            return;
        }
        // Collect all builds from all configurations
        final Map<String, List<ConfigBuildData>> buildsByIdentifier = new HashMap<>();
        for (BuildConfiguration config : configs) {
            final List<String> buildIdentifiers = findBuildIdentifiers(config.buildsDir);
            for (String buildId : buildIdentifiers) {
                final ConfigBuildData buildData = processConfigBuild(config.buildsDir.resolve(buildId), buildId,
                        config.configPath);
                buildsByIdentifier.computeIfAbsent(buildId, k -> new ArrayList<>()).add(buildData);
            }
        }
        // Check if any builds have tar.gz/zip archives
        final boolean hasAnyArchives = buildsByIdentifier.values().stream()
                .flatMap(List::stream)
                .anyMatch(config -> config.archiveFiles.stream()
                        .anyMatch(f -> f.endsWith(".tar.gz") || f.endsWith(".zip")));
        if (!hasAnyArchives) {
            LOG.warnf("No builds with tar.gz/zip archives found in %s - generating fallback listing", jobDir);
            final List<Path> buildDirs = new ArrayList<>();
            for (BuildConfiguration config : configs) {
                try (Stream<Path> builds = Files.list(config.buildsDir)) {
                    builds.filter(Files::isDirectory).forEach(buildDirs::add);
                }
            }
            generateFallbackListing(jobDir, buildDirs);
            return;
        }
        generateGroupedJobSummary(jobDir, buildsByIdentifier);
        generateInlineHtmlPage(jobDir, buildsByIdentifier);
    }

    private void findBuildsDirectories(Path jobDir, Path currentDir, List<BuildConfiguration> configs) throws IOException {
        try (Stream<Path> entries = Files.list(currentDir)) {
            for (Path entry : entries.toList()) {
                if (Files.isDirectory(entry)) {
                    final String dirName = entry.getFileName().toString();
                    if (dirName.equals("builds")) {
                        // Found a builds directory - extract configuration path
                        String configPath = jobDir.relativize(entry.getParent()).toString();
                        if (configPath.isEmpty()) {
                            configPath = "."; // Root level
                        }
                        configs.add(new BuildConfiguration(configPath, entry));
                        LOG.debugf("Found builds directory: %s", entry);
                    } else if (!dirName.startsWith(".")) {
                        // Recurse into subdirectories (skip hidden dirs)
                        findBuildsDirectories(jobDir, entry, configs);
                    }
                }
            }
        }
    }

    /**
     * Find build identifiers in a builds directory. Build identifiers are arbitrary strings (directory names), not necessarily
     * numeric. Skips hidden directories (starting with .).
     */
    private List<String> findBuildIdentifiers(Path buildsDir) throws IOException {
        final List<String> buildIdentifiers = new ArrayList<>();
        try (Stream<Path> builds = Files.list(buildsDir)) {
            builds.filter(Files::isDirectory)
                    .filter(p -> !p.getFileName().toString().startsWith("."))  // Skip hidden dirs
                    .forEach(buildDir -> {
                        buildIdentifiers.add(buildDir.getFileName().toString());
                    });
        }
        return buildIdentifiers;
    }

    private ConfigBuildData processConfigBuild(Path buildDir, String buildIdentifier, String configPath) throws IOException {
        // Determine status from log file
        String status = BuildStatus.UNKNOWN.name();
        final Path logFile = buildDir.resolve(LOG_FILE);
        if (Files.exists(logFile)) {
            status = parseLogStatus(logFile);
        }
        // Check for .tested file
        String testedStatus = "Untested";
        String testedUrl = null;
        final Path testedFile = buildDir.resolve(TESTED_MARKER);
        if (Files.exists(testedFile)) {
            final String content = Files.readString(testedFile).trim();
            if (content.startsWith("http://") || content.startsWith("https://")) {
                testedStatus = "Tested";
                testedUrl = content;
            } else {
                testedStatus = "Tested";
            }
        }
        // List archive files (exclude .done and .processing sentinel files)
        final List<String> archiveFiles = new ArrayList<>();
        final Path archiveDir = buildDir.resolve(ARCHIVE_DIR);
        if (Files.exists(archiveDir) && Files.isDirectory(archiveDir)) {
            try (Stream<Path> files = Files.list(archiveDir)) {
                files.filter(Files::isRegularFile)
                        .map(p -> p.getFileName().toString())
                        .filter(name -> !name.equals(DONE_MARKER) && !name.equals(PROCESSING_MARKER))
                        .sorted()
                        .forEach(archiveFiles::add);
            }
        }
        // Build relative paths for URLs
        final String buildPath = configPath.equals(".")
                ? "builds/" + buildIdentifier
                : configPath + "/builds/" + buildIdentifier;
        // Extract displayName from build.xml if present
        final String displayName = extractDisplayName(buildDir);
        // Get or create an immutable processed timestamp
        long processedTimestamp = getOrCreateProcessedTimestamp(buildDir);
        return new ConfigBuildData(configPath, status, testedStatus, testedUrl,
                Files.exists(logFile), archiveFiles, buildPath, displayName, processedTimestamp);
    }

    private String parseLogStatus(Path logFile) {
        try {
            final long fileSize = Files.size(logFile);
            if (fileSize == 0) {
                return BuildStatus.UNKNOWN.name();
            }
            // Read the last 64 KB (roughly 500-1000 lines) to find "Finished: " status
            final long tailSize = Math.min(fileSize, LOG_TAIL_BUFFER_SIZE);
            final long startPos = fileSize - tailSize;
            try (SeekableByteChannel channel = Files.newByteChannel(logFile, StandardOpenOption.READ)) {
                channel.position(startPos);
                final ByteBuffer buffer = ByteBuffer.allocate((int) tailSize);
                channel.read(buffer);
                buffer.flip();
                // Decode and split into lines (note: UTF8 and Windows?)
                final String content = StandardCharsets.UTF_8.decode(buffer).toString();
                final String[] lines = content.split("\n");
                // Search backwards from the end (skip first line if we started mid-file)
                final int startIdx = (startPos > 0 && lines.length > 0) ? 1 : 0;
                for (int i = lines.length - 1; i >= startIdx; i--) {
                    final String line = lines[i];
                    if (line.contains("Finished: " + BuildStatus.SUCCESS.name())) {
                        return BuildStatus.SUCCESS.name();
                    } else if (line.contains("Finished: " + BuildStatus.FAILURE.name())) {
                        return BuildStatus.FAILURE.name();
                    } else if (line.contains("Finished: " + BuildStatus.ABORTED.name())) {
                        return BuildStatus.ABORTED.name();
                    } else if (line.contains("Finished: " + BuildStatus.UNSTABLE.name())) {
                        return BuildStatus.UNSTABLE.name();
                    }
                }
            }
        } catch (Exception e) {
            LOG.warnf("Failed to parse log %s: %s", logFile, e.getMessage());
        }
        return BuildStatus.UNKNOWN.name();
    }

    private String extractDisplayName(Path buildDir) {
        final Path buildXml = buildDir.resolve(BUILD_XML);
        if (!Files.exists(buildXml)) {
            return null;
        }
        try {
            final String displayName = JUnitProcessor.getStringDisplayName(buildXml, DocumentBuilderFactory.newInstance());
            if (displayName != null) {
                return displayName;
            }
        } catch (Exception e) {
            LOG.warnf("Failed to parse displayName from %s: %s", buildXml, e.getMessage());
        }
        return null;
    }

    private void generateGroupedJobSummary(Path jobDir, Map<String, List<ConfigBuildData>> buildsByIdentifier)
            throws IOException {
        // Convert to JSON-friendly structure
        final List<Map<String, Object>> buildsJson = new ArrayList<>();
        String latestSuccessfulPath = null;
        String latestSuccessfulBuild = null;
        // Sort builds by latest processed timestamp descending
        final List<Map.Entry<String, List<ConfigBuildData>>> sortedBuilds = sortBuilds(buildsByIdentifier);
        for (Map.Entry<String, List<ConfigBuildData>> entry : sortedBuilds) {
            final String buildId = entry.getKey();
            final List<ConfigBuildData> configs = entry.getValue();
            final List<Map<String, Object>> configsJson = new ArrayList<>();
            for (ConfigBuildData config : configs) {
                // Only include configurations that have tar.gz or zip archives
                final boolean hasTarGzOrZip = config.archiveFiles.stream()
                        .anyMatch(f -> f.endsWith(".tar.gz") || f.endsWith(".zip"));
                if (!hasTarGzOrZip) {
                    continue; // Skip configurations without tar.gz/zip files
                }
                final Map<String, Object> configMap = new LinkedHashMap<>();
                configMap.put("path", config.configPath);
                configMap.put("status", config.status);
                configMap.put("testedStatus", config.testedStatus);
                if (config.testedUrl != null) {
                    configMap.put("testedUrl", config.testedUrl);
                }
                configMap.put("hasLog", config.hasLog);
                configMap.put("archiveFiles", config.archiveFiles);
                configMap.put("buildPath", config.buildPath);
                configMap.put("processedTimestamp", config.processedTimestamp);
                configsJson.add(configMap);
                // Track latest successful build with archives (by timestamp, not identifier)
                if (BuildStatus.SUCCESS.name().equals(config.status)) {
                    if (latestSuccessfulBuild == null || config.processedTimestamp > getTimestampForBuild(buildsByIdentifier,
                            latestSuccessfulBuild)) {
                        latestSuccessfulBuild = buildId;
                        latestSuccessfulPath = config.buildPath;
                    }
                }
            }
            // Only add build if it has at least one configuration with archives
            if (!configsJson.isEmpty()) {
                final Map<String, Object> buildMap = new LinkedHashMap<>();
                buildMap.put("build", buildId);
                buildMap.put("configurations", configsJson);
                buildsJson.add(buildMap);
            }
        }
        final Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("jobType", "build");
        summary.put("builds", buildsJson);
        if (latestSuccessfulPath != null) {
            summary.put("latestSuccessfulBuild", latestSuccessfulBuild);
            summary.put("latestSuccessfulPath", latestSuccessfulPath);
        }
        final Path summaryPath = jobDir.resolve("job-summary.json");
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(summaryPath.toFile(), summary);
        LOG.infof("Generated job summary: %s", summaryPath);
    }

    private List<Map.Entry<String, List<ConfigBuildData>>> sortBuilds(Map<String, List<ConfigBuildData>> buildsByIdentifier) {
        return buildsByIdentifier.entrySet().stream()
                .sorted((e1, e2) -> {
                    long timestamp1 = e1.getValue().stream().mapToLong(c -> c.processedTimestamp).max().orElse(0);
                    long timestamp2 = e2.getValue().stream().mapToLong(c -> c.processedTimestamp).max().orElse(0);
                    return Long.compare(timestamp2, timestamp1);
                })
                .toList();
    }

    private void generateInlineHtmlPage(Path jobDir, Map<String, List<ConfigBuildData>> buildsByIdentifier) throws IOException {
        final String jobName = jobDir.getFileName().toString();
        // Prepare template data
        final Map<String, Object> templateData = prepareTemplateData(jobName, buildsByIdentifier);
        // Render template
        final String html = quteEngine.getTemplate(BUILD_JOB_TEMPLATE).data(templateData).render();
        // Write to file
        final Path indexPath = jobDir.resolve("index.html");
        Files.writeString(indexPath, html);
        LOG.infof("Generated HTML from template: %s", indexPath);
    }

    private Map<String, Object> prepareTemplateData(String jobName, Map<String, List<ConfigBuildData>> buildsByIdentifier) {
        final Map<String, Object> data = new HashMap<>();
        data.put("jobName", jobName);
        data.put("cssContent", loadCssResource(BUILD_JOB_CSS_PATH));
        data.put("generatedTimestamp", ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyy MMM dd HH:mm:ss z")));
        // Find latest successful build (always set, null if none found)
        final Map<String, Object> latestSuccessful = findLatestSuccessfulBuild(buildsByIdentifier);
        data.put("latestSuccessfulBuild", latestSuccessful);
        // Prepare all builds list
        final List<Map<String, Object>> allBuilds = prepareAllBuilds(buildsByIdentifier);
        data.put("allBuilds", allBuilds);
        return data;
    }

    private Map<String, Object> findLatestSuccessfulBuild(Map<String, List<ConfigBuildData>> buildsByIdentifier) {
        String latestBuildId = null;
        long latestTimestamp = 0;
        String latestDisplayName = null;
        for (Map.Entry<String, List<ConfigBuildData>> entry : buildsByIdentifier.entrySet()) {
            for (ConfigBuildData config : entry.getValue()) {
                final boolean hasTarGzOrZip = config.archiveFiles.stream()
                        .anyMatch(f -> f.endsWith(".tar.gz") || f.endsWith(".zip"));
                if (BuildStatus.SUCCESS.name().equals(config.status) && hasTarGzOrZip
                        && config.processedTimestamp > latestTimestamp) {
                    latestBuildId = entry.getKey();
                    latestTimestamp = config.processedTimestamp;
                    latestDisplayName = config.displayName;
                }
            }
        }
        if (latestBuildId == null) {
            return null;
        }
        final Map<String, Object> result = new HashMap<>();
        result.put("buildId", latestBuildId);
        result.put("displayName", latestDisplayName);
        // Get configs for this build
        final List<Map<String, Object>> configs = new ArrayList<>();
        for (ConfigBuildData config : buildsByIdentifier.get(latestBuildId)) {
            final List<String> downloadFiles = config.archiveFiles.stream()
                    .filter(f -> f.endsWith(".tar.gz") || f.endsWith(".zip"))
                    .toList();
            if (downloadFiles.isEmpty()) {
                continue;
            }
            final Map<String, Object> configData = new HashMap<>();
            configData.put("displayPath", config.configPath.equals(".") ? "Main" : config.configPath.replace("/", " / "));
            configData.put("buildPath", config.buildPath);
            configData.put("downloadFiles", downloadFiles);
            putCommonProps(configs, config, configData);
        }
        result.put("configs", configs);
        return result;
    }

    private void putCommonProps(List<Map<String, Object>> configs, ConfigBuildData config,
            Map<String, Object> configData) {
        configData.put("status", config.status);
        configData.put("statusLower", config.status.toLowerCase());
        configData.put("testedStatus", config.testedStatus);
        configData.put("testedStatusLower", config.testedStatus.toLowerCase());
        configData.put("testedUrl", config.testedUrl);
        configData.put("hasLog", config.hasLog);
        configData.put("archiveFiles", config.archiveFiles);
        configData.put("hasArchiveFiles", !config.archiveFiles.isEmpty());
        configData.put("formattedTimestamp", formatTimestamp(config.processedTimestamp));
        configs.add(configData);
    }

    private List<Map<String, Object>> prepareAllBuilds(Map<String, List<ConfigBuildData>> buildsByIdentifier) {
        final List<Map<String, Object>> result = new ArrayList<>();
        final List<Map.Entry<String, List<ConfigBuildData>>> sortedBuilds = sortBuilds(buildsByIdentifier);
        for (Map.Entry<String, List<ConfigBuildData>> entry : sortedBuilds) {
            final List<ConfigBuildData> configsWithArchives = entry.getValue().stream()
                    .filter(c -> c.archiveFiles.stream().anyMatch(f -> f.endsWith(".tar.gz") || f.endsWith(".zip")))
                    .toList();
            if (configsWithArchives.isEmpty()) {
                continue;
            }
            final Map<String, Object> build = new HashMap<>();
            build.put("buildId", entry.getKey());
            build.put("configCount", configsWithArchives.size());
            build.put("displayName", configsWithArchives.getFirst().displayName);
            final List<Map<String, Object>> configs = new ArrayList<>();
            for (ConfigBuildData config : configsWithArchives) {
                final Map<String, Object> configData = new HashMap<>();
                configData.put("displayPath", config.configPath.equals(".") ? "Main" : config.configPath.replace("/", " / "));
                configData.put("buildPath", config.buildPath);
                putCommonProps(configs, config, configData);
            }
            build.put("configs", configs);
            result.add(build);
        }
        return result;
    }

    private String loadCssResource(String resourcePath) {
        try (InputStream is = getClass().getClassLoader().getResourceAsStream(resourcePath)) {
            if (is == null) {
                LOG.errorf("CSS resource not found: %s", resourcePath);
                return "";
            }
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.errorf(e, "Failed to load CSS resource: %s", resourcePath);
            return "";
        }
    }

    private static String formatTimestamp(long epochMillis) {
        final ZonedDateTime dateTime = ofEpochMilli(epochMillis)
                .atZone(java.time.ZoneId.systemDefault());
        return dateTime.format(DateTimeFormatter.ofPattern("MMM d, yyyy, h:mm a z", java.util.Locale.US));
    }

    /**
     * Helper to get the processed timestamp for a build identifier. Used to compare builds by timestamp when we only have the
     * identifier.
     */
    private static long getTimestampForBuild(Map<String, List<ConfigBuildData>> buildsByIdentifier, String buildId) {
        final List<ConfigBuildData> configs = buildsByIdentifier.get(buildId);
        if (configs == null || configs.isEmpty()) {
            return 0;
        }
        return configs.stream().mapToLong(c -> c.processedTimestamp).max().orElse(0);
    }

    /**
     * Get or create immutable .processed timestamp. The .processed file marks when this build was first processed by SSG. Once
     * created, it is never updated - preserving the original processing time across SSG redeployments and reprocessing.
     */
    private static long getOrCreateProcessedTimestamp(Path buildDir) {
        final Path processedFile = buildDir.resolve(".processed");
        return processedTimeStamp(buildDir, processedFile, LOG);
    }

    static long processedTimeStamp(Path buildDir, Path processedFile, Logger log) {
        try {
            if (Files.exists(processedFile)) {
                // read existing timestamp
                return Long.parseLong(Files.readString(processedFile).trim());
            }
        } catch (NumberFormatException e) {
            log.warnf("Invalid .processed file content in %s, regenerating", buildDir);
            // fall through to create new timestamp
        } catch (IOException e) {
            log.warnf(e, "Failed to read .processed file in %s, regenerating", buildDir);
            // fall through to create new timestamp (will attempt to fix the file)
        }
        // Create a new timestamp (either file doesn't exist; has invalid content or read failed)
        final long timestamp = System.currentTimeMillis();
        try {
            Files.writeString(processedFile, String.valueOf(timestamp));
            log.debugf("Created .processed timestamp: %d for %s", timestamp, buildDir);
        } catch (IOException ex) {
            log.errorf(ex, "Failed to write .processed file: %s - timestamp may be inconsistent on next scan", processedFile);
        }
        return timestamp;
    }

    /**
     * Generate fallback directory listing for unknown job types. Shows all builds/directories with a warning that this job type
     * is not yet supported.
     */
    public void generateFallbackListing(Path jobDir, List<Path> buildDirs) throws IOException {
        LOG.infof("Generating fallback listing for: %s", jobDir);
        final String jobName = jobDir.getFileName().toString();
        // Prepare template data
        final Map<String, Object> templateData = prepareFallbackTemplateData(jobName, jobDir, buildDirs);
        // Render template
        final String html = quteEngine.getTemplate(FALLBACK_TEMPLATE).data(templateData).render();
        // Write to file
        final Path indexPath = jobDir.resolve("index.html");
        Files.writeString(indexPath, html);
        LOG.infof("Generated fallback listing from template: %s", indexPath);
    }

    private Map<String, Object> prepareFallbackTemplateData(String jobName, Path jobDir, List<Path> buildDirs) {
        final Map<String, Object> data = new HashMap<>();
        data.put("jobName", jobName);
        data.put("cssContent", loadCssResource(FALLBACK_CSS_PATH));
        data.put("generatedTimestamp", ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyy MMM dd HH:mm:ss z")));
        // Collect build information
        final List<Map<String, Object>> builds = new ArrayList<>();
        for (Path buildDir : buildDirs) {
            try {
                final String buildIdentifier = buildDir.getFileName().toString();
                final Path logFile = buildDir.resolve(LOG_FILE);
                final Path archiveDir = buildDir.resolve(ARCHIVE_DIR);
                final String buildPath = jobDir.relativize(buildDir).toString();
                final long processedTimestamp = getOrCreateProcessedTimestamp(buildDir);
                final Map<String, Object> build = new HashMap<>();
                build.put("number", buildIdentifier);
                build.put("path", buildPath);
                build.put("hasLog", Files.exists(logFile));
                build.put("hasArchive", Files.exists(archiveDir) && Files.isDirectory(archiveDir));
                build.put("formattedTimestamp", formatTimestamp(processedTimestamp));
                build.put("processedTimestamp", processedTimestamp); // For sorting
                builds.add(build);
            } catch (Exception e) {
                LOG.warnf("Failed to read build directory: %s", buildDir);
            }
        }
        // Sort by processed timestamp descending (newest first)
        builds.sort((a, b) -> {
            final long tsA = (Long) a.getOrDefault("processedTimestamp", 0L);
            final long tsB = (Long) b.getOrDefault("processedTimestamp", 0L);
            return Long.compare(tsB, tsA);
        });
        data.put("builds", builds);
        return data;
    }

    @RegisterForReflection
    record BuildConfiguration(String configPath, Path buildsDir) {
    }

    @RegisterForReflection
    record ConfigBuildData(String configPath, String status, String testedStatus, String testedUrl, boolean hasLog,
                           List<String> archiveFiles, String buildPath, String displayName, long processedTimestamp) {
    }
}
