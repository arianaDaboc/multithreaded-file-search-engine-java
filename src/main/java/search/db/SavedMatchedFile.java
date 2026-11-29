package search.db;

import search.SearchResult;

import java.util.List;

/** A matching file stored for one saved search run, with its matching lines. */
public record SavedMatchedFile(String relativePath, long occurrences, List<SearchResult.LineMatch> lines) {
    public SavedMatchedFile { lines = List.copyOf(lines); }
}
