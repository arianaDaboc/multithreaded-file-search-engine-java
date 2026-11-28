package search;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SearchEngineTest {
    @TempDir Path temp;

    @Test void countsMatchesAndReportsLineNumbers() throws Exception {
        Path sample = temp.resolve("sample.txt");
        Files.writeString(sample, "cat cat\ndog\ncat\n");
        var report = new SearchEngine(new SearchConfig(temp, "cat", true, Set.of("txt"))).search(2);
        assertEquals(1, report.results().size());
        assertEquals(3, report.occurrences());
        assertEquals(3, report.results().get(0).matches().get(1).lineNumber());
        assertEquals(3, report.linesScanned());
        assertEquals(Files.size(sample), report.bytesScanned());
        org.junit.jupiter.api.Assertions.assertTrue(report.filesPerSecond() > 0);
        org.junit.jupiter.api.Assertions.assertTrue(report.averageFileSeconds() > 0);
        assertEquals(0, report.errorCount());
    }

    @Test void supportsCaseInsensitiveLiteralAndExtensionFilter() throws Exception {
        Files.writeString(temp.resolve("one.java"), "Hello hello");
        Files.writeString(temp.resolve("two.txt"), "hello");
        var report = new SearchEngine(new SearchConfig(temp, "HELLO", false, Set.of("java"))).search(1);
        assertEquals(2, report.occurrences());
    }

    @Test void supportsRegexAndExcludedDirectories() throws Exception {
        Files.createDirectories(temp.resolve("target"));
        Files.writeString(temp.resolve("kept.txt"), "error\nwarning\n");
        Files.writeString(temp.resolve("target/ignored.txt"), "error");
        var config = new SearchConfig(temp, "error$", true, Set.of(), Set.of("target"), true);
        var report = new SearchEngine(config).search(2);
        assertEquals(1, report.filesScanned());
        assertEquals(1, report.occurrences());
    }

    @Test void resultListenerReceivesEachMatchingFileWhileSearching() throws Exception {
        Files.writeString(temp.resolve("a.txt"), "needle\n");
        Files.writeString(temp.resolve("b.txt"), "nothing\n");
        Files.writeString(temp.resolve("c.txt"), "needle needle\n");
        var streamed = new java.util.concurrent.CopyOnWriteArrayList<SearchResult>();

        var report = new SearchEngine(new SearchConfig(temp, "needle", true, Set.of("txt")))
                .search(2, new SearchControl(null, streamed::add));

        assertEquals(2, streamed.size());
        assertEquals(report.results().size(), streamed.size());
        assertEquals(3, streamed.stream().mapToLong(SearchResult::occurrences).sum());
    }

    @Test void cancellationStopsAfterPartialProgressAndReturnsPartialResults() throws Exception {
        for (int i = 0; i < 200; i++) {
            Files.writeString(temp.resolve("file-" + i + ".txt"), "needle\n".repeat(100));
        }
        AtomicReference<SearchControl> controlRef = new AtomicReference<>();
        SearchControl control = new SearchControl(progress -> {
            if (progress.filesScanned() >= 1) controlRef.get().cancel();
        });
        controlRef.set(control);

        var report = new SearchEngine(new SearchConfig(temp, "needle", true, Set.of("txt")))
                .search(4, control);

        org.junit.jupiter.api.Assertions.assertTrue(report.cancelled());
        org.junit.jupiter.api.Assertions.assertTrue(report.filesScanned() >= 1);
        org.junit.jupiter.api.Assertions.assertTrue(report.filesScanned() < 200);
        org.junit.jupiter.api.Assertions.assertTrue(report.occurrences() > 0);
    }

    @Test void invalidUtf8IsReportedAndOtherFilesStillSearch() throws Exception {
        Files.write(temp.resolve("broken.txt"), new byte[] {(byte) 0xC3, (byte) 0x28});
        Files.writeString(temp.resolve("valid.txt"), "needle is still found\n");

        var report = new SearchEngine(new SearchConfig(temp, "needle", true, Set.of("txt"))).search(2);

        assertEquals(1, report.results().size());
        assertEquals(1, report.occurrences());
        assertEquals(1, report.errors().size());
        assertEquals(temp.resolve("broken.txt"), report.errors().get(0).file());
        assertEquals("File is not valid UTF-8 after line 0.", report.errors().get(0).reason());
        assertEquals(1, report.linesScanned());
        org.junit.jupiter.api.Assertions.assertTrue(report.bytesScanned() >= Files.size(temp.resolve("valid.txt")));
    }

    @Test void givesUsefulReasonsForPermissionAndDisappearingFiles() {
        assertEquals("Access denied.", SearchEngine.describeError(new AccessDeniedException("private.txt")));
        assertEquals("File disappeared before or during reading.",
                SearchEngine.describeError(new NoSuchFileException("vanished.txt")));
    }

    @Test void keepsMatchesFoundBeforeInvalidUtf8() throws Exception {
        Files.write(temp.resolve("mixed.txt"), new byte[] {'n', 'e', 'e', 'd', 'l', 'e', '\n', (byte) 0xFF, (byte) 0xFE, '\n'});

        var report = new SearchEngine(new SearchConfig(temp, "needle", true, Set.of("txt"))).search(1);

        assertEquals(1, report.occurrences());
        assertEquals(1, report.results().get(0).matches().get(0).lineNumber());
        assertEquals(1, report.errors().size());
        assertEquals("File is not valid UTF-8 after line 1.", report.errors().get(0).reason());
    }

    @Test void skipsBinaryFilesWithoutReportingErrors() throws Exception {
        Files.write(temp.resolve("image.bin"), new byte[] {'n', 'e', 'e', 'd', 'l', 'e', 0, (byte) 0xFF, 1, 2});
        Files.writeString(temp.resolve("notes.txt"), "needle\n");

        var report = new SearchEngine(new SearchConfig(temp, "needle", true, Set.of())).search(2);

        assertEquals(1, report.occurrences());
        assertEquals(temp.resolve("notes.txt"), report.results().get(0).file());
        assertEquals(1, report.binaryFilesSkipped());
        assertEquals(0, report.errorCount());
    }

    @Test void rejectsRegexThatMatchesEmptyText() {
        for (String regex : new String[] {"x*", "^", "$", "(a|)"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new SearchConfig(temp, regex, true, Set.of(), Set.of(), true), regex);
        }
    }

    @Test void doesNotCountEmptyLookaroundMatches() throws Exception {
        Files.writeString(temp.resolve("a.txt"), "foo bar foo\n");

        var report = new SearchEngine(new SearchConfig(temp, "(?=foo)", true, Set.of(), Set.of(), true)).search(1);

        assertEquals(0, report.occurrences());
    }

    @Test void shortensVeryLongMatchingLines() throws Exception {
        String longLine = "x".repeat(10_000) + " needle " + "y".repeat(10_000);
        Files.writeString(temp.resolve("min.js"), longLine + "\n");

        var report = new SearchEngine(new SearchConfig(temp, "needle", true, Set.of())).search(1);

        String stored = report.results().get(0).matches().get(0).text();
        assertEquals(SearchEngine.MAX_STORED_LINE_LENGTH + 1, stored.length());
        assertTrue(stored.endsWith("…"));
        assertEquals(1, report.occurrences());
    }

    @Test void handlesFarMoreFilesThanInFlightLimit() throws Exception {
        for (int i = 0; i < 1_000; i++) Files.writeString(temp.resolve("f" + i + ".txt"), "needle\n");

        var single = new SearchEngine(new SearchConfig(temp, "needle", true, Set.of("txt"))).search(1);
        var parallel = new SearchEngine(new SearchConfig(temp, "needle", true, Set.of("txt"))).search(8);

        assertEquals(1_000, parallel.filesScanned());
        assertEquals(single.occurrences(), parallel.occurrences());
        assertEquals(single.results().stream().map(SearchResult::file).toList(),
                parallel.results().stream().map(SearchResult::file).toList());
    }

    @Test void cancelAfterSearchFinishesDoesNotInterruptCaller() throws Exception {
        Files.writeString(temp.resolve("a.txt"), "needle\n");
        SearchControl control = new SearchControl();

        new SearchEngine(new SearchConfig(temp, "needle", true, Set.of("txt"))).search(2, control);
        Thread canceller = new Thread(control::cancel);
        canceller.start();
        canceller.join();

        assertFalse(Thread.currentThread().isInterrupted());
    }

    @Test void cancelledSearchDoesNotLeaveCallerInterrupted() throws Exception {
        for (int i = 0; i < 300; i++) Files.writeString(temp.resolve("f" + i + ".txt"), "needle\n".repeat(50));
        AtomicReference<SearchControl> ref = new AtomicReference<>();
        SearchControl control = new SearchControl(progress -> {
            if (progress.filesScanned() >= 1) new Thread(() -> ref.get().cancel()).start();
        });
        ref.set(control);

        var report = new SearchEngine(new SearchConfig(temp, "needle", true, Set.of("txt"))).search(4, control);

        assertTrue(report.cancelled());
        assertFalse(Thread.interrupted(), "cancellation interrupt leaked to the caller");
    }

    @Test void splitsLinesAcrossReadBuffersAndCrlfEndings() throws Exception {
        String filler = "a".repeat(70_000); // longer than the 64 KB read buffer
        Files.writeString(temp.resolve("w.txt"), "first needle\r\n" + filler + "needle\r\nlast needle");

        var report = new SearchEngine(new SearchConfig(temp, "needle$", true, Set.of(), Set.of(), true)).search(1);

        assertEquals(3, report.linesScanned());
        assertEquals(3, report.occurrences());
        assertEquals(List.of(1L, 2L, 3L), report.results().get(0).matches().stream()
                .map(SearchResult.LineMatch::lineNumber).toList());
    }

    @Test void cancelStopsACatastrophicallyBacktrackingRegexWhenMatchingIsInterruptible() throws Exception {
        Files.writeString(temp.resolve("evil.txt"), "a".repeat(40) + "!\n");
        SearchEngine engine = new SearchEngine(new SearchConfig(temp, "((a+)+)+b", true, Set.of(), Set.of(), true), true);
        SearchControl control = new SearchControl();
        Thread canceller = new Thread(() -> {
            try { Thread.sleep(300); } catch (InterruptedException ignored) { }
            control.cancel();
        });
        canceller.start();

        long started = System.nanoTime();
        SearchEngine.SearchReport report = engine.search(1, control);
        canceller.join();

        assertTrue(report.cancelled());
        assertTrue(System.nanoTime() - started < 5_000_000_000L, "the runaway match did not stop");
    }

    @Test void interruptibleMatchingFindsTheSameMatches() throws Exception {
        Files.writeString(temp.resolve("a.txt"), "spin_lock_irqsave(&x); raw_spin_lock_irq(&y);\n".repeat(2_000));
        SearchConfig config = new SearchConfig(temp, "\\b[a-z_]+_lock_irq(save)?\\(", true, Set.of(), Set.of(), true);
        assertEquals(new SearchEngine(config).search(2).occurrences(), new SearchEngine(config, true).search(2).occurrences());
        assertEquals(4_000, new SearchEngine(config, true).search(2).occurrences());
    }
}
