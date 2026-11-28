package search.web;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import search.SearchConfig;
import search.SearchEngine;
import search.db.SearchHistoryRepository;

import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Starts searches on background threads and keeps recent jobs so browsers can follow or reload them. */
@Service
public class SearchJobService {
    private static final Logger log = LoggerFactory.getLogger(SearchJobService.class);
    /** Finished jobs kept in memory for page reloads; older ones are dropped (saved history stays in SQLite). */
    private static final int FINISHED_JOBS_KEPT = 20;

    private final SearchHistoryRepository history;
    private final int maxRunning;
    private final Map<String, SearchJob> jobs = new ConcurrentHashMap<>();
    private final AtomicInteger running = new AtomicInteger();
    private final ExecutorService coordinators;
    private final DemoMode demo;
    private final ScheduledExecutorService timeouts;

    public SearchJobService(SearchHistoryRepository history, @Value("${search.max-running:4}") int maxRunning,
                            DemoMode demo) {
        this.history = history;
        this.maxRunning = maxRunning;
        this.demo = demo;
        this.timeouts = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "search-timeouts");
            thread.setDaemon(true);
            return thread;
        });
        AtomicInteger counter = new AtomicInteger();
        this.coordinators = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "search-coordinator-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Validates the request, starts the search, and returns its job id. */
    public String start(SearchRequest request) {
        Path root = demo.enabled() ? demo.resolve(request.root()) : localRoot(request.root());
        if (demo.enabled()) {
            if (request.query().length() > demo.maxQueryLength()) {
                throw new IllegalArgumentException("Keep the query under " + demo.maxQueryLength() + " characters in the live demo.");
            }
            if (request.threads() > demo.maxThreads()) {
                throw new IllegalArgumentException("The live demo allows at most " + demo.maxThreads() + " threads.");
            }
        }
        // SearchConfig rejects empty queries, invalid regexes, and regexes that match empty text.
        SearchConfig config = new SearchConfig(root, request.query(), !request.ignoreCase(),
                new LinkedHashSet<>(request.extensions()), new LinkedHashSet<>(request.excludedDirectories()),
                request.regex());

        if (running.incrementAndGet() > maxRunning) {
            running.decrementAndGet();
            throw new TooManySearchesException(maxRunning);
        }
        // The demo never writes history: visitors would otherwise see each other's queries.
        boolean save = request.saveHistory() && !demo.enabled();
        SearchJob job = new SearchJob(UUID.randomUUID().toString(), config, request.threads(), save);
        jobs.put(job.id(), job);
        try {
            coordinators.execute(() -> run(job));
            if (demo.enabled()) timeouts.schedule(job::cancel, demo.timeoutSeconds(), TimeUnit.SECONDS);
        } catch (RuntimeException e) {
            jobs.remove(job.id());
            running.decrementAndGet();
            throw e;
        }
        evictOldJobs();
        return job.id();
    }

    private static Path localRoot(String requested) {
        if (requested == null || requested.isBlank()) throw new IllegalArgumentException("Choose a directory to search.");
        Path root;
        try {
            root = Path.of(requested.trim());
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Not a valid path: " + requested);
        }
        if (!Files.isDirectory(root)) throw new IllegalArgumentException("Not a directory: " + root.toAbsolutePath());
        return root;
    }

    public SearchJob get(String id) {
        SearchJob job = jobs.get(id);
        if (job == null) throw new NoSuchElementException("Unknown search: " + id);
        return job;
    }

    public void cancel(String id) {
        get(id).cancel();
    }

    private void run(SearchJob job) {
        try {
            // Demo visitors can send any regex, so a runaway pattern must stop when the job is cancelled.
            SearchEngine.SearchReport report = new SearchEngine(job.config(), demo.enabled())
                    .search(job.threads(), job.control());
            Long runId = null;
            if (job.saveHistory() && !report.cancelled()) {
                runId = history.save(job.config(), report, job.threads());
            }
            SearchJob.State state = report.cancelled() ? SearchJob.State.CANCELLED : SearchJob.State.COMPLETED;
            job.finish(state, SearchViews.Summary.of(state, job.config().root(), report, runId));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            job.finish(SearchJob.State.FAILED, SearchViews.Summary.failed("The server is shutting down."));
        } catch (Exception e) {
            log.warn("Search {} failed", job.id(), e);
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            job.finish(SearchJob.State.FAILED, SearchViews.Summary.failed(message));
        } finally {
            running.decrementAndGet();
        }
    }

    private void evictOldJobs() {
        var finished = jobs.values().stream().filter(j -> j.state() != SearchJob.State.RUNNING)
                .sorted(java.util.Comparator.comparingLong(SearchJob::finishedAt)).toList();
        int excess = finished.size() - FINISHED_JOBS_KEPT;
        // Oldest first. A dropped job is still in the SQLite history if it was saved.
        for (int i = 0; i < excess; i++) jobs.remove(finished.get(i).id());
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        jobs.values().forEach(SearchJob::cancel);
        timeouts.shutdownNow();
        coordinators.shutdown();
        coordinators.awaitTermination(10, TimeUnit.SECONDS);
    }

    static final class TooManySearchesException extends RuntimeException {
        TooManySearchesException(int limit) {
            super("Already running " + limit + " searches. Stop one or wait for it to finish.");
        }
    }
}
