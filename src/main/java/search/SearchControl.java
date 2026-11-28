package search;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Coordinates cancellation and lightweight progress updates for one search run. */
public final class SearchControl {
    private final AtomicBoolean cancellationRequested = new AtomicBoolean();
    private final Consumer<SearchProgress> progressListener;
    private final Consumer<SearchResult> resultListener;
    private final Object coordinatorLock = new Object();
    private Thread coordinator;

    public SearchControl() {
        this(progress -> { });
    }

    public SearchControl(Consumer<SearchProgress> progressListener) {
        this(progressListener, null);
    }

    /**
     * @param progressListener receives file counts as the search advances
     * @param resultListener   receives each matching file as soon as its worker finishes, so a UI can
     *                         show results while the search is still running
     */
    public SearchControl(Consumer<SearchProgress> progressListener, Consumer<SearchResult> resultListener) {
        this.progressListener = progressListener == null ? progress -> { } : progressListener;
        this.resultListener = resultListener == null ? result -> { } : resultListener;
    }

    public boolean isCancellationRequested() {
        return cancellationRequested.get();
    }

    /** Requests cancellation and wakes the coordinator if it is waiting for a worker. */
    public void cancel() {
        // The lock makes "check the coordinator, then interrupt it" atomic with unbinding, so a late
        // cancel can never interrupt the caller's thread after the search has already returned.
        synchronized (coordinatorLock) {
            if (cancellationRequested.compareAndSet(false, true)
                    && coordinator != null && coordinator != Thread.currentThread()) {
                coordinator.interrupt();
            }
        }
    }

    void bindCoordinator(Thread thread) {
        synchronized (coordinatorLock) {
            coordinator = thread;
        }
    }

    void reportProgress(int filesDiscovered, int filesScanned) {
        try {
            progressListener.accept(new SearchProgress(filesDiscovered, filesScanned));
        } catch (RuntimeException ignored) {
            // UI/reporting callbacks must not fail the search itself.
        }
    }

    void reportResult(SearchResult result) {
        try {
            resultListener.accept(result);
        } catch (RuntimeException ignored) {
            // Same rule as progress: a failing listener must not fail the search.
        }
    }

    public record SearchProgress(int filesDiscovered, int filesScanned) { }
}
