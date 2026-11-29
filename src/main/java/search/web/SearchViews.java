package search.web;

import search.SearchEngine;
import search.SearchError;
import search.SearchResult;
import search.db.SavedMatchedFile;

import java.nio.file.Path;
import java.util.List;

/** JSON shapes sent to the browser. Paths are relative to the searched directory where possible. */
final class SearchViews {
    private SearchViews() { }

    record Progress(int filesDiscovered, int filesScanned) { }

    record Line(long lineNumber, String text, int occurrences) {
        static Line of(SearchResult.LineMatch match) {
            return new Line(match.lineNumber(), match.text(), match.occurrences());
        }
    }

    record FileMatch(String path, long occurrences, List<Line> lines) {
        static FileMatch of(Path root, SearchResult result) {
            return new FileMatch(relative(root, result.file()), result.occurrences(),
                    result.matches().stream().map(Line::of).toList());
        }

        static FileMatch of(SavedMatchedFile saved) {
            return new FileMatch(saved.relativePath().replace('\\', '/'), saved.occurrences(),
                    saved.lines().stream().map(Line::of).toList());
        }
    }

    record Problem(String path, String reason) {
        static Problem of(Path root, SearchError error) {
            return new Problem(relative(root, error.file()), error.reason());
        }
    }

    record Summary(String state, int filesScanned, int filesMatched, long occurrences, long linesScanned,
                   long bytesScanned, double elapsedSeconds, double filesPerSecond, double averageFileMillis,
                   int binaryFilesSkipped, List<Problem> errors, Long savedRunId, String failure) {

        static Summary of(SearchJob.State state, Path root, SearchEngine.SearchReport report, Long savedRunId) {
            return new Summary(state.name(), report.filesScanned(), report.results().size(), report.occurrences(),
                    report.linesScanned(), report.bytesScanned(), report.elapsedSeconds(), report.filesPerSecond(),
                    report.averageFileSeconds() * 1_000, report.binaryFilesSkipped(),
                    report.errors().stream().map(e -> Problem.of(root, e)).toList(), savedRunId, null);
        }

        static Summary failed(String message) {
            return new Summary(SearchJob.State.FAILED.name(), 0, 0, 0, 0, 0, 0, 0, 0, 0, List.of(), null, message);
        }
    }

    record Started(String id) { }

    /** demo is null outside demo mode. */
    record Defaults(String root, int threads, List<String> extensions, List<String> excludedDirectories, Demo demo) { }

    /** What the UI needs to show the demo banner and folder picker. */
    record Demo(String corpus, List<String> folders, int maxThreads, int timeoutSeconds) { }

    private static String relative(Path root, Path file) {
        String path = file.startsWith(root) && !file.equals(root) ? root.relativize(file).toString() : file.toString();
        return path.replace('\\', '/');
    }
}
