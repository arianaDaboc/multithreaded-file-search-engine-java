package search;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Coordinates cancellation and lightweight progress updates for one search run. */
public final class SearchControl {
    private final AtomicBoolean cancellationRequested = new AtomicBoolean();
    private final Consumer<SearchProgress> progressListener;
    private final Object coordinatorLock = new Object();
    private Thread coordinator;

    public SearchControl() {
        this(progress -> { });
    }

    public SearchControl(Consumer<SearchProgress> progressListener) {
        this.progressListener = progressListener == null ? progress -> { } : progressListener;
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

    public record SearchProgress(int filesDiscovered, int filesScanned) { }
}
