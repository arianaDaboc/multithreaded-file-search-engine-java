package search.web;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

import java.util.List;

/** The form submitted by the browser to start a search. */
public record SearchRequest(
        String root, // blank is allowed in demo mode (the whole corpus); checked in SearchJobService
        @NotBlank(message = "Enter text to search for.") String query,
        boolean ignoreCase,
        boolean regex,
        List<String> extensions,
        List<String> excludedDirectories,
        @Min(value = 1, message = "Use at least 1 thread.") @Max(value = 128, message = "Use at most 128 threads.") int threads,
        boolean saveHistory) {

    public SearchRequest {
        extensions = clean(extensions);
        excludedDirectories = clean(excludedDirectories);
    }

    private static List<String> clean(List<String> values) {
        if (values == null) return List.of();
        return values.stream().filter(v -> v != null && !v.isBlank()).map(String::trim).distinct().toList();
    }
}
