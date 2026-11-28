package search.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * Settings for running the web UI as a public demo (the {@code demo} Spring profile).
 *
 * <p>In demo mode every search is confined to one bundled directory: the "directory" in a request is read
 * as a path inside that directory, and anything that resolves outside it (absolute paths, {@code ..},
 * symbolic links) is rejected. Searches are also capped in threads, query length and running time, and
 * nothing is written to the history database, so visitors never see each other's queries.
 */
@Component
public class DemoMode {
    private final boolean enabled;
    private final Path root;
    private final String corpusLabel;
    private final int maxThreads;
    private final int timeoutSeconds;
    private final int maxQueryLength;

    public DemoMode(@Value("${search.demo.enabled:false}") boolean enabled,
                    @Value("${search.demo.root:}") String root,
                    @Value("${search.demo.corpus-label:a sample source tree}") String corpusLabel,
                    @Value("${search.demo.max-threads:4}") int maxThreads,
                    @Value("${search.demo.timeout-seconds:30}") int timeoutSeconds,
                    @Value("${search.demo.max-query-length:200}") int maxQueryLength) {
        this.enabled = enabled;
        this.corpusLabel = corpusLabel;
        this.maxThreads = maxThreads;
        this.timeoutSeconds = timeoutSeconds;
        this.maxQueryLength = maxQueryLength;
        if (!enabled) {
            this.root = null;
            return;
        }
        if (root.isBlank()) throw new IllegalStateException("search.demo.root must be set when demo mode is on.");
        try {
            this.root = Path.of(root).toRealPath();
        } catch (IOException e) {
            throw new UncheckedIOException("Demo corpus not found: " + root, e);
        }
        if (!Files.isDirectory(this.root)) throw new IllegalStateException("Demo corpus is not a directory: " + root);
    }

    public boolean enabled() { return enabled; }
    public Path root() { return root; }
    public String corpusLabel() { return corpusLabel; }
    public int maxThreads() { return maxThreads; }
    public int timeoutSeconds() { return timeoutSeconds; }
    public int maxQueryLength() { return maxQueryLength; }

    /**
     * Resolves a requested folder inside the corpus. Blank means the whole corpus. Throws
     * IllegalArgumentException (shown to the visitor) for anything outside it or missing.
     */
    public Path resolve(String requested) {
        String relative = requested == null ? "" : requested.trim().replace('\\', '/');
        while (relative.startsWith("./")) relative = relative.substring(2);
        if (relative.equals(".")) relative = "";
        Path candidate;
        try {
            Path given = Path.of(relative);
            if (given.isAbsolute() || relative.startsWith("/")) throw new IllegalArgumentException(outside(requested));
            candidate = root.resolve(given).normalize();
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Not a valid folder: " + requested);
        }
        if (!candidate.startsWith(root)) throw new IllegalArgumentException(outside(requested));
        Path real;
        try {
            real = candidate.toRealPath(); // follows symbolic links, so a link pointing out is caught below
        } catch (IOException e) {
            throw new IllegalArgumentException("No such folder in the demo corpus: " + relative);
        }
        if (!real.startsWith(root)) throw new IllegalArgumentException(outside(requested));
        if (!Files.isDirectory(real)) throw new IllegalArgumentException("Not a folder: " + relative);
        return real;
    }

    /** Top-level folders of the corpus, offered in the UI's folder picker. */
    public List<String> folders() {
        List<String> folders = new ArrayList<>();
        try (Stream<Path> children = Files.list(root)) {
            children.filter(Files::isDirectory).map(p -> p.getFileName().toString()).filter(n -> !n.startsWith("."))
                    .sorted().forEach(folders::add);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return folders;
    }

    private static String outside(String requested) {
        return "The live demo only searches its bundled files, so \"" + requested + "\" is not available. "
                + "Run the app locally to search your own folders.";
    }
}
