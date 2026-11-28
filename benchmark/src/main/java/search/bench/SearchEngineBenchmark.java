package search.bench;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import search.SearchConfig;
import search.SearchEngine;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * One full search of a directory tree per invocation, measured as wall-clock time.
 *
 * <p>Each measurement iteration is a single complete search ({@link Mode#SingleShotTime}), so JMH's raw
 * data holds one sample per search and the chart can use the median instead of the mean. Warm-up
 * iterations let the JIT compile the hot paths and fill the OS page cache: the numbers describe a warm
 * cache, which is also how grep and ripgrep are timed in {@code compare.py}.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 5)
@Measurement(iterations = 10)
@Fork(value = 1, jvmArgsAppend = {"-Xms2g", "-Xmx2g", "-XX:+UseParallelGC"})
public class SearchEngineBenchmark {
    /** Directory to search, e.g. an extracted Linux kernel source tree. Pass with -p corpus=/path. */
    @Param("")
    public String corpus;

    /** literal: a plain string; regex: a pattern with a word boundary, character class and repetition. */
    @Param({"literal", "regex"})
    public String query;

    @Param({"1", "2", "4", "8", "16"})
    public int threads;

    private SearchEngine engine;

    @Setup(Level.Trial)
    public void setUp() throws IOException {
        if (corpus.isBlank()) throw new IllegalArgumentException("Pass the directory to search: -p corpus=/path/to/tree");
        Path root = Path.of(corpus);
        if (!Files.isDirectory(root)) throw new IOException("Not a directory: " + root);
        engine = new SearchEngine(config(root, query));
    }

    static SearchConfig config(Path root, String query) {
        return switch (query) {
            case "literal" -> new SearchConfig(root, Queries.LITERAL, true, Set.of(), Set.of(".git"), false);
            case "regex" -> new SearchConfig(root, Queries.REGEX, true, Set.of(), Set.of(".git"), true);
            default -> throw new IllegalArgumentException("Unknown query: " + query);
        };
    }

    @Benchmark
    public SearchEngine.SearchReport search() throws Exception {
        SearchEngine.SearchReport report = engine.search(threads);
        if (report.filesScanned() == 0) throw new IllegalStateException("No files scanned under " + corpus);
        return report; // returned values are consumed by JMH, so the search cannot be optimised away
    }
}
