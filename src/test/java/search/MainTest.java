package search;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercises the command-line entry point end to end: search, benchmark CSV, and saved history. */
class MainTest {
    @TempDir Path root;
    @TempDir Path out;

    private final ByteArrayOutputStream stdout = new ByteArrayOutputStream();
    private final ByteArrayOutputStream stderr = new ByteArrayOutputStream();
    private PrintStream originalOut;
    private PrintStream originalErr;

    @BeforeEach
    void setUp() throws Exception {
        originalOut = System.out;
        originalErr = System.err;
        System.setOut(new PrintStream(stdout, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
        Files.createDirectories(root.resolve("src"));
        Files.createDirectories(root.resolve("target"));
        Files.writeString(root.resolve("src/App.java"), "class App {\n  // TODO one\n  // todo two TODO\n}\n");
        Files.writeString(root.resolve("notes.txt"), "TODO in a text file\n");
        Files.writeString(root.resolve("target/Gen.java"), "// TODO generated\n");
        Files.write(root.resolve("src/bad.java"), new byte[] {'T', 'O', 'D', 'O', '\n', (byte) 0xC3, '\n'});
    }

    @AfterEach
    void restore() {
        System.setOut(originalOut);
        System.setErr(originalErr);
    }

    private String output() { return stdout.toString(StandardCharsets.UTF_8); }

    @Test
    void printsMatchesAndSkipsExcludedDirectories() {
        Main.main(new String[] {root.toString(), "TODO", "--extensions", "java", "--exclude", "target", "--threads", "2"});

        String text = output();
        assertTrue(text.contains("Files scanned: 2"), text);
        assertTrue(text.contains("src/App.java (2 occurrences)") || text.contains("src\\App.java (2 occurrences)"), text);
        assertTrue(text.contains("line 3 (1): ") , text);
        assertTrue(!text.contains("Gen.java"), text);
        assertTrue(stderr.toString(StandardCharsets.UTF_8).contains("not valid UTF-8"), "invalid UTF-8 is reported");
    }

    @Test
    void ignoreCaseAndRegexOptionsChangeTheMatchCount() {
        Main.main(new String[] {root.toString(), "to+do", "--regex", "--ignore-case", "--extensions", "java",
                "--exclude", "target"});

        assertTrue(output().contains("Occurrences: 4"), output());
    }

    @Test
    void benchmarkWritesOneCsvRowPerThreadCountAndSavesHistory() throws Exception {
        Path csv = out.resolve("bench/results.csv");
        Path db = out.resolve("history.db");
        Main.main(new String[] {root.toString(), "TODO", "--benchmark", "1,2,2,4", "--csv", csv.toString(),
                "--database", db.toString()});

        List<String> rows = Files.readAllLines(csv);
        assertEquals(4, rows.size(), "header + one row per distinct thread count");
        assertTrue(rows.get(0).startsWith("threads,time_seconds"));
        assertTrue(rows.get(1).startsWith("1,") && rows.get(3).startsWith("4,"), rows.toString());

        stdout.reset();
        Main.main(new String[] {"history", db.toString(), "--limit", "2"});
        String history = output();
        assertTrue(history.contains("Recent searches:"), history);
        assertEquals(2, history.lines().filter(l -> l.matches("^\\d+\\s+.*TODO.*")).count(), history);
    }

    @Test
    void emptyHistoryAndHelpArePrinted() {
        Main.main(new String[] {"history", out.resolve("empty.db").toString()});
        assertTrue(output().contains("No saved searches yet."));

        stdout.reset();
        Main.main(new String[] {"--help"});
        assertTrue(output().startsWith("Usage:"));
    }
}
