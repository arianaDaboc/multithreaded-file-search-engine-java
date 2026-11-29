package search.web;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import search.db.SearchHistoryRepository;
import search.db.SearchRunSummary;

import java.sql.SQLException;
import java.util.List;

@RestController
@RequestMapping("/api/history")
class HistoryController {
    private final SearchHistoryRepository history;
    private final DemoMode demo;

    HistoryController(SearchHistoryRepository history, DemoMode demo) {
        this.history = history;
        this.demo = demo;
    }

    record Run(long id, String createdAt, String query, int threads, int filesScanned, int filesMatched,
               long occurrences, long linesScanned, long bytesScanned, double elapsedSeconds,
               double filesPerSecond, double averageFileMillis, int errorCount) {
        static Run of(SearchRunSummary s) {
            return new Run(s.id(), s.createdAt(), s.query(), s.threads(), s.filesScanned(), s.filesMatched(),
                    s.occurrences(), s.linesScanned(), s.bytesScanned(), s.elapsedSeconds(), s.filesPerSecond(),
                    s.averageFileSeconds() * 1_000, s.errorCount());
        }
    }

    @GetMapping
    List<Run> latest(@RequestParam(defaultValue = "50") int limit) throws SQLException {
        if (demo.enabled()) return List.of(); // the public demo keeps no history
        return history.findLatest(Math.min(limit, 500)).stream().map(Run::of).toList();
    }

    @GetMapping("/{id}/matches")
    List<SearchViews.FileMatch> matches(@PathVariable long id) throws SQLException {
        if (demo.enabled()) return List.of();
        return history.findMatches(id).stream().map(SearchViews.FileMatch::of).toList();
    }
}
