package io.github.fileserver.ssg;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.annotation.Nullable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static io.github.fileserver.ssg.BuildJobProcessor.processedTimeStamp;

@ApplicationScoped
public class JUnitProcessor {

    private static final Logger LOG = Logger.getLogger(JUnitProcessor.class);

    // File markers (reuse from WatcherService)
    private static final String PROCESSING_MARKER = WatcherService.PROCESSING_MARKER;

    // Directory and file names
    private static final String TEST_RESULTS_DIR = WatcherService.TEST_RESULTS_DIR;
    private static final String XML_EXTENSION = WatcherService.XML_EXTENSION;

    @Inject
    ObjectMapper objectMapper;

    private final DocumentBuilderFactory docBuilderFactory;

    public JUnitProcessor() {
        // Reuse factory across all XML parsing to reduce overhead
        this.docBuilderFactory = DocumentBuilderFactory.newInstance();
        // Security consideration: disable external entities to prevent XXE
        try {
            docBuilderFactory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            docBuilderFactory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            docBuilderFactory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            docBuilderFactory.setExpandEntityReferences(false);
        } catch (Exception e) {
            LOG.warn("Could not set XML security features", e);
        }
    }

    public void processBuildsBatch(Path jobDir, List<Path> buildDirs) throws Exception {
        final List<Map<String, Object>> newBuilds = new ArrayList<>();
        // Process each build directory
        for (Path buildDir : buildDirs) {
            try {
                // Heartbeat: update .processing mtime to show we're alive (prevents false-positive reaping)
                final Path processing = buildDir.resolve(PROCESSING_MARKER);
                try {
                    Files.setLastModifiedTime(processing, java.nio.file.attribute.FileTime.from(java.time.Instant.now()));
                } catch (IOException e) {
                    // Not critical if heartbeat fails, just log
                    LOG.debugf("Failed to update .processing heartbeat for %s", buildDir);
                }
                final Map<String, Object> report = processOneBuild(buildDir);
                newBuilds.add(report);
                // Write individual build report
                final Path reportPath = buildDir.resolve("report.json");
                objectMapper.writerWithDefaultPrettyPrinter().writeValue(reportPath.toFile(), report);
                LOG.infof("Generated report: %s", reportPath);
            } catch (Exception e) {
                LOG.errorf(e, "Failed to process build %s", buildDir);
            }
        }
        // Update trend.json ONCE for all builds
        if (!newBuilds.isEmpty()) {
            updateTrendBatch(jobDir, newBuilds);
        }
    }

    private Map<String, Object> processOneBuild(Path buildDir) throws Exception {
        // get or create immutable processed timestamp
        final long processedTimestamp = getOrCreateProcessedTimestamp(buildDir);
        // Find all JUnit XML files
        final List<TestResult> failures = new ArrayList<>();
        int totalTests = 0;
        int failedTests = 0;
        int errorTests = 0;
        int skippedTests = 0;
        long duration = 0;
        try (Stream<Path> xmlFiles = Files.walk(buildDir)
                .filter(p -> {
                    try {
                        return p.toString().endsWith(XML_EXTENSION);
                    } catch (Exception e) {
                        // File deleted during walk, skip it
                        return false;
                    }
                })
                .filter(p -> !p.toString().endsWith("failsafe-summary" + XML_EXTENSION))  // Skip summary files
                .filter(p -> p.toString().contains(TEST_RESULTS_DIR) ||
                        p.toString().contains("failsafe-reports") ||
                        p.toString().contains("surefire-reports"))) {
            for (Path xmlFile : xmlFiles.toList()) {
                try {
                    // Reuse factory, create new builder per parse (required by API spec)
                    final DocumentBuilder builder = docBuilderFactory.newDocumentBuilder();
                    final Document doc = builder.parse(xmlFile.toFile());
                    final Element testsuite = doc.getDocumentElement();
                    // Skip if not a proper testsuite element
                    if (!testsuite.getTagName().equals("testsuite")) {
                        continue;
                    }
                    final String testsStr = testsuite.getAttribute("tests");
                    if (testsStr.isEmpty()) {
                        continue;  // Skip malformed XML
                    }
                    totalTests += Integer.parseInt(testsStr);
                    failedTests += Integer.parseInt(testsuite.getAttribute("failures"));
                    errorTests += parseIntOrZero(testsuite.getAttribute("errors"));
                    skippedTests += parseIntOrZero(testsuite.getAttribute("skipped"));
                    duration += (long) (Double.parseDouble(testsuite.getAttribute("time")) * 1000);
                    // Extract failures and errors
                    final NodeList testcases = testsuite.getElementsByTagName("testcase");
                    for (int i = 0; i < testcases.getLength(); i++) {
                        final Element testcase = (Element) testcases.item(i);
                        // Check for failure or error
                        final Element failureOrError = getElement(testcase);
                        if (failureOrError != null) {
                            // Extract system-out and system-err
                            String systemOut = "";
                            String systemErr = "";
                            final NodeList sysOutNodes = testcase.getElementsByTagName("system-out");
                            if (sysOutNodes.getLength() > 0) {
                                systemOut = sysOutNodes.item(0).getTextContent();
                            }
                            final NodeList sysErrNodes = testcase.getElementsByTagName("system-err");
                            if (sysErrNodes.getLength() > 0) {
                                systemErr = sysErrNodes.item(0).getTextContent();
                            }
                            // Store relative path from build directory
                            final String xmlPath = buildDir.relativize(xmlFile).toString();
                            failures.add(new TestResult(
                                    testcase.getAttribute("classname"),
                                    testcase.getAttribute("name"),
                                    failureOrError.getAttribute("message"),
                                    failureOrError.getTextContent(),
                                    xmlPath,
                                    systemOut,
                                    systemErr
                            ));
                        }
                    }
                } catch (Exception e) {
                    LOG.warnf("Failed to parse %s: %s", xmlFile, e.getMessage());
                }
            }
        }
        // Return build report
        final Map<String, Object> report = new java.util.HashMap<>();
        report.put("build", extractBuildIdentifier(buildDir));
        report.put("status", (failedTests + errorTests) > 0 ? "FAILURE" : "SUCCESS");
        report.put("total", totalTests);
        report.put("failed", failedTests);
        report.put("errors", errorTests);
        report.put("skipped", skippedTests);
        report.put("duration", formatDuration(duration));
        report.put("failedTests", failures);
        report.put("processedTimestamp", processedTimestamp);
        // Extract displayName from build.xml if present
        final String displayName = extractDisplayName(buildDir);
        if (displayName != null && !displayName.isEmpty()) {
            report.put("displayName", displayName);
        }
        return report;
    }

    private static Element getElement(Element testcase) {
        final NodeList failureNodes = testcase.getElementsByTagName("failure");
        final NodeList errorNodes = testcase.getElementsByTagName("error");
        Element failureOrError = null;
        if (failureNodes.getLength() > 0) {
            failureOrError = (Element) failureNodes.item(0);
        } else if (errorNodes.getLength() > 0) {
            failureOrError = (Element) errorNodes.item(0);
        }
        return failureOrError;
    }

    private static int parseIntOrZero(String value) {
        if (value == null || value.isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void updateTrendBatch(Path jobDir, List<Map<String, Object>> newReports) throws IOException {
        final Path trendPath = jobDir.resolve("trend.json");
        final List<Map<String, Object>> trends;
        if (Files.exists(trendPath)) {
            trends = objectMapper.readValue(trendPath.toFile(), List.class);
        } else {
            trends = new ArrayList<>();
        }
        // Remove existing entries for these build identifiers (to avoid duplicates when reprocessing)
        final Set<String> newBuildIdentifiers = newReports.stream()
                .map(r -> r.get("build").toString())
                .collect(java.util.stream.Collectors.toSet());
        trends.removeIf(entry -> {
            Object buildObj = entry.get("build");
            String buildId = buildObj.toString();
            return newBuildIdentifiers.contains(buildId);
        });
        // Add all new builds
        for (Map<String, Object> report : newReports) {
            final Map<String, Object> trendEntry = new java.util.HashMap<>();
            trendEntry.put("build", report.get("build"));
            trendEntry.put("status", report.get("status"));
            trendEntry.put("total", report.get("total"));
            trendEntry.put("failed", report.get("failed"));
            trendEntry.put("errors", report.getOrDefault("errors", 0));
            trendEntry.put("skipped", report.getOrDefault("skipped", 0));
            trendEntry.put("duration", report.get("duration"));
            trendEntry.put("processedTimestamp", report.get("processedTimestamp"));
            if (report.containsKey("displayName")) {
                trendEntry.put("displayName", report.get("displayName"));
            }
            trends.add(trendEntry);
        }
        // Sort by processed timestamp descending (newest first)
        trends.sort((a, b) -> {
            long timestampA = a.get("processedTimestamp") instanceof Long
                    ? (Long) a.get("processedTimestamp")
                    : Long.parseLong(a.get("processedTimestamp").toString());
            long timestampB = b.get("processedTimestamp") instanceof Long
                    ? (Long) b.get("processedTimestamp")
                    : Long.parseLong(b.get("processedTimestamp").toString());
            return Long.compare(timestampB, timestampA);
        });
        // Atomic write - SINGLE write for all builds
        final Path tempPath = trendPath.resolveSibling(".trend.json.tmp");
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(tempPath.toFile(), trends);
        Files.move(tempPath, trendPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        LOG.infof("Updated trend with %d new builds: %s", newReports.size(), trendPath);
        // Always copy webui files to ensure latest version (force update)
        copyWebuiFiles(jobDir);
        // Write generation timestamp
        writeGenerationTimestamp(jobDir);
    }

    private void copyWebuiFiles(Path jobDir) {
        final String[] webuiFiles = { "app.html", "app.js", "style.css" };
        final Path webuiSourceDir = Paths.get("/opt/webui");
        for (String file : webuiFiles) {
            try {
                final Path sourceFile = webuiSourceDir.resolve(file);
                final Path targetFile = jobDir.resolve(file);
                if (Files.exists(sourceFile)) {
                    Files.copy(sourceFile, targetFile, StandardCopyOption.REPLACE_EXISTING);
                    LOG.debugf("Updated webui file: %s", targetFile);
                } else {
                    LOG.warnf("Webui file not found: %s", sourceFile);
                }
            } catch (IOException e) {
                LOG.errorf(e, "Failed to copy webui file: %s", file);
            }
        }
    }

    private void writeGenerationTimestamp(Path jobDir) {
        try {
            final Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("generated", java.time.Instant.now().toString());
            metadata.put("generatedEpochMs", System.currentTimeMillis());
            final Path metadataPath = jobDir.resolve("generation-info.json");
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(metadataPath.toFile(), metadata);
        } catch (IOException e) {
            LOG.warnf(e, "Failed to write generation timestamp for %s", jobDir);
        }
    }

    /**
     * Extract build identifier from directory name. This is an arbitrary string chosen by the client, NOT necessarily a number.
     * Common patterns: "123", "123-1730000000", "v1.2.3-build-456"
     */
    private String extractBuildIdentifier(Path buildDir) {
        return buildDir.getFileName().toString();
    }

    private String extractDisplayName(Path buildDir) {
        final Path buildXml = buildDir.resolve("build.xml");
        if (!Files.exists(buildXml)) {
            return null;
        }
        try {
            final String displayName = getStringDisplayName(buildXml, docBuilderFactory);
            if (displayName != null) {
                return displayName;
            }
        } catch (Exception e) {
            LOG.warnf("Failed to parse displayName from %s: %s", buildXml, e.getMessage());
        }
        return null;
    }

    @Nullable
    static String getStringDisplayName(Path buildXml, DocumentBuilderFactory docBuilderFactory)
            throws ParserConfigurationException, SAXException, IOException {
        final DocumentBuilder builder = docBuilderFactory.newDocumentBuilder();
        final Document doc = builder.parse(buildXml.toFile());
        final NodeList displayNameNodes = doc.getElementsByTagName("displayName");
        if (displayNameNodes.getLength() > 0) {
            final String displayName = displayNameNodes.item(0).getTextContent();
            if (displayName != null && !displayName.trim().isEmpty()) {
                return displayName.trim();
            }
        }
        return null;
    }

    private String formatDuration(long millis) {
        long minutes = millis / 60000;
        long seconds = (millis % 60000) / 1000;
        return String.format("%dm %ds", minutes, seconds);
    }

    /**
     * Get or create immutable .processed timestamp. The .processed file marks when this build was first processed by SSG. Once
     * created, it is never updated - preserving the original processing time across SSG redeployments and reprocessing.
     */
    private long getOrCreateProcessedTimestamp(Path buildDir) {
        final Path processedFile = buildDir.resolve(".processed");
        return processedTimeStamp(buildDir, processedFile, LOG);
    }

    @RegisterForReflection
    record TestResult(String className, String methodName, String message,
                      String stackTrace, String xmlPath, String systemOut, String systemErr) {
    }
}
