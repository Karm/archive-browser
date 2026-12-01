package io.github.fileserver.ssg;

import io.quarkus.runtime.Shutdown;
import io.quarkus.runtime.Startup;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Startup
@ApplicationScoped
public class WatcherService {

    private static final Logger LOG = Logger.getLogger(WatcherService.class);

    // File markers
    public static final String DONE_MARKER = ".done";
    public static final String PROCESSING_MARKER = ".processing";

    // Directory names
    public static final String ARCHIVE_DIR = "archive";
    public static final String TEST_RESULTS_DIR = "test-results";
    public static final String LOG_FILE = "log";
    public static final String BUILDS_DIR = "builds";
    public static final String CONFIGURATIONS_DIR = "configurations";

    // Test file patterns
    public static final String TEST_FILE_PREFIX = "TEST-";
    public static final String XML_EXTENSION = ".xml";

    // Worker pool configuration
    private static final int WORKER_QUEUE_SIZE = 50;
    private static final long SHUTDOWN_TIMEOUT_SECONDS = 60;
    private static final long FORCED_SHUTDOWN_TIMEOUT_SECONDS = 10;

    // File walking limits
    private static final int MAX_WALK_DEPTH = 10;

    @Inject
    JUnitProcessor junitProcessor;

    @Inject
    BuildJobProcessor buildJobProcessor;

    @ConfigProperty(name = "ssg.worker.pool.size", defaultValue = "10")
    int workerPoolSize;

    @ConfigProperty(name = "ssg.watch.dir", defaultValue = "/jobs")
    String watchDirPath;

    @ConfigProperty(name = "ssg.reaper.age.minutes", defaultValue = "30")
    long reaperAgeMinutes;

    private ExecutorService workerPool;
    private Path watchDir;

    @PostConstruct
    void init() {
        // use bounded queue to prevent unbounded memory growth during bursts
        this.workerPool = new ThreadPoolExecutor(
                workerPoolSize, workerPoolSize,
                0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(WORKER_QUEUE_SIZE),
                new ThreadPoolExecutor.CallerRunsPolicy()
        );
        this.watchDir = Paths.get(watchDirPath);
        LOG.infof("Initialized watcher for: %s with %d workers (queue: %d)", watchDir, workerPoolSize, WORKER_QUEUE_SIZE);
    }

    @Shutdown
    void shutdown() {
        LOG.info("Shutting down worker pool...");
        workerPool.shutdown();
        try {
            if (!workerPool.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                LOG.warn("Worker pool did not terminate in " + SHUTDOWN_TIMEOUT_SECONDS + "s, forcing shutdown");
                workerPool.shutdownNow();
                if (!workerPool.awaitTermination(FORCED_SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    LOG.error("Worker pool did not terminate after forced shutdown");
                }
            } else {
                LOG.info("Worker pool shutdown cleanly");
            }
        } catch (InterruptedException e) {
            LOG.warn("Interrupted during shutdown, forcing immediate shutdown");
            workerPool.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Scheduled(cron = "{ssg.watch.cron}")
    void scanForDoneFiles() {
        LOG.debug("Scanning for " + DONE_MARKER + " files");
        try (Stream<Path> paths = Files.walk(watchDir)) {
            // Atomically claim .done files by renaming to .processing
            // Filter out nested builds inside archive/ directories to avoid false job detection
            final Map<Path, List<Path>> buildsByJob = paths
                    .filter(Files::isRegularFile)  // Handles missing files gracefully
                    .filter(p -> p.getFileName().toString().equals(DONE_MARKER))
                    .filter(p -> !p.toString().contains("/" + ARCHIVE_DIR + "/"))  // Ignore nested builds in archive/
                    .map(donePath -> {
                        try {
                            // Atomic rename acts as lock - prevents duplicate processing
                            final Path processing = donePath.resolveSibling(PROCESSING_MARKER);
                            Files.move(donePath, processing, StandardCopyOption.ATOMIC_MOVE);
                            return donePath.getParent();  // Return build directory
                        } catch (FileAlreadyExistsException e) {
                            // Another scan already claimed it, skip
                            LOG.debugf("Build already claimed: %s", donePath);
                            return null;
                        } catch (NoSuchFileException e) {
                            // Already processed or moved by another thread
                            return null;
                        } catch (IOException e) {
                            LOG.errorf(e, "Failed to claim " + DONE_MARKER + ": %s", donePath);
                            return null;
                        }
                    })
                    .filter(Objects::nonNull)
                    .collect(Collectors.groupingBy(
                            buildDir -> buildDir.getParent().getParent() // Group by job directory
                    ));
            // Process each job as a batch
            buildsByJob.forEach(this::processJobBuilds);
        } catch (IOException e) {
            LOG.error("Failed to scan directory", e);
        }
    }

    /**
     * Reaper for orphaned .processing files (crashed workers, hung builds). Runs on configured schedule, reverts .processing ->
     * .done for files older than threshold.
     */
    @Scheduled(cron = "{ssg.reaper.cron}")
    void reclaimOrphanedProcessing() {
        LOG.info("Running reaper for orphaned " + PROCESSING_MARKER + " files");
        try (Stream<Path> paths = Files.walk(watchDir)) {
            final List<Path> orphans = paths
                    .filter(Files::isRegularFile)  // Handles missing files gracefully
                    .filter(p -> p.getFileName().toString().equals(PROCESSING_MARKER))
                    .filter(p -> {
                        try {
                            final FileTime mtime = Files.getLastModifiedTime(p);
                            final Duration age = Duration.between(mtime.toInstant(), Instant.now());
                            return age.toMinutes() > reaperAgeMinutes;
                        } catch (IOException e) {
                            return false;
                        }
                    })
                    .toList();
            for (Path processing : orphans) {
                final Path done = processing.resolveSibling(DONE_MARKER);
                try {
                    LOG.warnf("Reclaiming orphaned " + PROCESSING_MARKER + " (age >%dmin): %s", reaperAgeMinutes, processing);
                    // Atomic revert to .done state - next scan will pick it up
                    Files.move(processing, done, StandardCopyOption.ATOMIC_MOVE);
                } catch (FileAlreadyExistsException e) {
                    // .done already exists (user re-triggered manually), just delete orphan
                    LOG.infof("Found " + DONE_MARKER + " for orphaned " + PROCESSING_MARKER + ", deleting orphan: %s",
                            processing);
                    try {
                        Files.deleteIfExists(processing);
                    } catch (IOException ex) {
                        LOG.errorf(ex, "Failed to delete orphaned " + PROCESSING_MARKER + ": %s", processing);
                    }
                } catch (NoSuchFileException e) {
                    // Already handled by another thread, ignore
                } catch (IOException e) {
                    LOG.errorf(e, "Failed to reclaim orphaned " + PROCESSING_MARKER + ": %s", processing);
                }
            }
            if (!orphans.isEmpty()) {
                LOG.infof("Reclaimed %d orphaned " + PROCESSING_MARKER + " files", orphans.size());
            }
        } catch (IOException e) {
            LOG.error("Failed to scan for orphaned " + PROCESSING_MARKER + " files", e);
        }
    }

    private void processJobBuilds(Path jobDir, List<Path> buildDirs) {
        workerPool.submit(() -> {
            try {
                LOG.infof("Processing %d builds for job: %s", buildDirs.size(), jobDir.getFileName());
                // Detect job type: JUnit (test-results/) or Build (archive/)
                final boolean hasJUnitXmls = buildDirs.stream().anyMatch(this::hasJUnitXmls);
                final boolean hasArchive = buildDirs.stream().anyMatch(this::hasArchive);
                if (hasJUnitXmls) {
                    // JUnit test job
                    LOG.infof("Detected JUnit test job: %s", jobDir.getFileName());
                    junitProcessor.processBuildsBatch(jobDir, buildDirs);
                } else if (hasArchive || hasLogFile(buildDirs)) {
                    // Build artifact job
                    LOG.infof("Detected build artifact job: %s", jobDir.getFileName());
                    buildJobProcessor.processBuildJob(jobDir);
                } else {
                    // Skip fallback for known internal directories (builds, configurations, etc.)
                    final String jobDirName = jobDir.getFileName().toString();
                    if (jobDirName.equals(BUILDS_DIR) || jobDirName.equals(CONFIGURATIONS_DIR)) {
                        LOG.debugf("Skipping fallback listing for internal directory: %s", jobDir);
                    } else {
                        // Unknown job type - generate fallback directory listing
                        LOG.warnf("Unknown job type for: %s - generating fallback listing", jobDir);
                        buildJobProcessor.generateFallbackListing(jobDir, buildDirs);
                    }
                }
                // Delete all .processing files after successful batch processing
                for (Path buildDir : buildDirs) {
                    try {
                        Files.deleteIfExists(buildDir.resolve(PROCESSING_MARKER));
                    } catch (IOException e) {
                        LOG.errorf(e, "Failed to delete " + PROCESSING_MARKER + ": %s", buildDir);
                    }
                }
                LOG.infof("Completed batch for: %s", jobDir.getFileName());
            } catch (Exception e) {
                LOG.errorf(e, "Failed to process job %s", jobDir);
            }
        });
    }

    private boolean hasJUnitXmls(Path buildDir) {
        try {
            // Check test-results/ directory recursively (supports nested structures like test-results/quarkus-25/)
            final Path testResults = buildDir.resolve(TEST_RESULTS_DIR);
            if (Files.exists(testResults) && Files.isDirectory(testResults)) {
                try (Stream<Path> files = Files.walk(testResults, MAX_WALK_DEPTH)) {
                    if (files.filter(Files::isRegularFile)
                            .anyMatch(p -> p.getFileName().toString().endsWith(XML_EXTENSION))) {
                        return true;
                    }
                }
            }
            // Also check for XMLs anywhere in archive/ (e.g., archive/quarkus/.../TEST-*.xml)
            final Path archive = buildDir.resolve(ARCHIVE_DIR);
            if (Files.exists(archive) && Files.isDirectory(archive)) {
                try (Stream<Path> files = Files.walk(archive, MAX_WALK_DEPTH)) {
                    return files.filter(Files::isRegularFile)
                            .map(p -> p.getFileName().toString())
                            .anyMatch(name -> name.startsWith(TEST_FILE_PREFIX) && name.endsWith(XML_EXTENSION));
                }
            }
        } catch (IOException e) {
            // Ignore
        }
        return false;
    }

    private boolean hasArchive(Path buildDir) {
        try {
            final Path archive = buildDir.resolve(ARCHIVE_DIR);
            return Files.exists(archive) && Files.isDirectory(archive);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean hasLogFile(List<Path> buildDirs) {
        return buildDirs.stream().anyMatch(dir -> Files.exists(dir.resolve(LOG_FILE)));
    }
}
