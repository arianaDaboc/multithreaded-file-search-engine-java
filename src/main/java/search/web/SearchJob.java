package search.web;

import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import search.SearchConfig;
import search.SearchControl;
import search.SearchResult;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * One search running in the background, and the browsers listening to it.
 *
 * <p>Every event is recorded before it is broadcast, under the same lock that new subscribers take to
 * replay what happened so far. A browser that connects late, or reloads the page, therefore gets the
 * full sequence of matches with no gaps and no duplicates.
 */
final class SearchJob {
    enum State { RUNNING, COMPLETED, CANCELLED, FAILED }

    /** Progress events are sent at most this often; matches and the final summary are never throttled. */
    private static final long PROGRESS_INTERVAL_NANOS = 100_000_000L;

    private final String id;
    private final SearchConfig config;
    private final int threads;
    private final boolean saveHistory;
    private final SearchControl control;
    private final List<SearchViews.FileMatch> matches = new ArrayList<>();
    private final List<SseEmitter> emitters = new CopyOnWriteArrayList<>();
    private SearchViews.Progress progress = new SearchViews.Progress(0, 0);
    private SearchViews.Summary summary;
    private State state = State.RUNNING;
    private long lastProgressSent;
    private long finishedAt;

    SearchJob(String id, SearchConfig config, int threads, boolean saveHistory) {
        this.id = id;
        this.config = config;
        this.threads = threads;
        this.saveHistory = saveHistory;
        this.control = new SearchControl(this::onProgress, this::onResult);
    }

    String id() { return id; }
    SearchConfig config() { return config; }
    int threads() { return threads; }
    boolean saveHistory() { return saveHistory; }
    SearchControl control() { return control; }

    synchronized State state() { return state; }
    synchronized long finishedAt() { return finishedAt; }

    void cancel() { control.cancel(); }

    /** Replays the job so far to a new browser, then keeps it subscribed until the job ends. */
    synchronized void subscribe(SseEmitter emitter) {
        emitter.onCompletion(() -> emitters.remove(emitter));
        emitter.onTimeout(() -> emitters.remove(emitter));
        emitter.onError(error -> emitters.remove(emitter));
        try {
            emitter.send(event("progress", progress));
            for (SearchViews.FileMatch match : matches) emitter.send(event("match", match));
            if (summary != null) {
                emitter.send(event("done", summary));
                emitter.complete();
                return;
            }
        } catch (IOException | IllegalStateException e) {
            emitter.completeWithError(e);
            return;
        }
        emitters.add(emitter);
    }

    synchronized void finish(State finalState, SearchViews.Summary finalSummary) {
        state = finalState;
        finishedAt = System.nanoTime();
        summary = finalSummary;
        broadcast("progress", progress);
        broadcast("done", summary);
        for (SseEmitter emitter : emitters) emitter.complete();
        emitters.clear();
    }

    private synchronized void onProgress(SearchControl.SearchProgress update) {
        progress = new SearchViews.Progress(update.filesDiscovered(), update.filesScanned());
        long now = System.nanoTime();
        boolean last = update.filesScanned() == update.filesDiscovered();
        if (last || now - lastProgressSent >= PROGRESS_INTERVAL_NANOS) {
            lastProgressSent = now;
            broadcast("progress", progress);
        }
    }

    private synchronized void onResult(SearchResult result) {
        SearchViews.FileMatch match = SearchViews.FileMatch.of(config.root(), result);
        matches.add(match);
        broadcast("match", match);
    }

    private void broadcast(String name, Object data) {
        for (SseEmitter emitter : emitters) {
            try {
                emitter.send(event(name, data));
            } catch (IOException | IllegalStateException e) {
                // The browser went away; drop it without disturbing the search or other listeners.
                emitters.remove(emitter);
            }
        }
    }

    private static SseEmitter.SseEventBuilder event(String name, Object data) {
        return SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON);
    }
}
