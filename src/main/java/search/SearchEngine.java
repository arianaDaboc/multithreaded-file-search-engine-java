package search;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SearchEngine {
    /** Longest line text kept per match; longer lines are shortened for memory, display, and storage. */
    public static final int MAX_STORED_LINE_LENGTH = 500;
    /** Bytes inspected at the start of a file to decide whether it is binary. */
    static final int BINARY_SNIFF_BYTES = 8_192;

    private final SearchConfig config;
    private final Pattern pattern;
    private final boolean interruptibleMatching;

    public SearchEngine(SearchConfig config) {
        this(config, false);
    }

    /**
     * @param interruptibleMatching when true, a regex that is still matching a line stops as soon as its
     *     worker is interrupted. Java's regex engine never checks for interrupts on its own, so without this a
     *     catastrophically backtracking pattern such as {@code ((a+)+)+b} keeps a CPU busy after the search is
     *     cancelled. Costs a little speed, so it is meant for servers that accept patterns from strangers.
     */
    public SearchEngine(SearchConfig config, boolean interruptibleMatching) {
        this.config = config;
        this.interruptibleMatching = interruptibleMatching;
        int flags = config.caseSensitive() ? 0 : Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
        this.pattern = config.regex() ? Pattern.compile(config.query(), flags) : Pattern.compile(Pattern.quote(config.query()), flags);
    }

    public SearchReport search(int threads) throws IOException, InterruptedException {
        return search(threads, new SearchControl());
    }

    public SearchReport search(int threads, SearchControl control) throws IOException, InterruptedException {
        if (threads < 1) throw new IllegalArgumentException("Thread count must be at least 1.");
        if (control == null) throw new IllegalArgumentException("Search control cannot be null.");

        control.bindCoordinator(Thread.currentThread());
        List<Path> files;
        List<SearchError> errors = new ArrayList<>();
        try {
            files = discoverFiles(control, errors);
        } catch (InterruptedException e) {
            control.cancel();
            throw e;
        }
        control.reportProgress(files.size(), 0);

        long started = System.nanoTime();
        List<SearchResult> results = new ArrayList<>();
        MutableMetrics metrics = new MutableMetrics();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CompletionService<FileOutcome> completed = new ExecutorCompletionService<>(pool);
        // Only unfinished tasks are tracked, so memory stays bounded by maxInFlight, not by folder size.
        Set<Future<FileOutcome>> inFlight = new HashSet<>();
        int submitted = 0;
        int received = 0;
        int maxInFlight = Math.max(threads * 4, 16);
        boolean interruptedExternally = false;

        try {
            for (Path file : files) {
                if (control.isCancellationRequested()) break;
                Future<FileOutcome> future = completed.submit((Callable<FileOutcome>) () -> scan(file));
                inFlight.add(future);
                submitted++;
                if (submitted - received >= maxInFlight) {
                    collect(takeNext(completed, inFlight), results, errors, metrics, control);
                    received++;
                    control.reportProgress(files.size(), received);
                }
            }

            while (!control.isCancellationRequested() && received < submitted) {
                collect(takeNext(completed, inFlight), results, errors, metrics, control);
                received++;
                control.reportProgress(files.size(), received);
            }
        } catch (InterruptedException e) {
            if (!control.isCancellationRequested()) {
                interruptedExternally = true;
                control.cancel();
            }
        } finally {
            boolean cancelled = control.isCancellationRequested();
            if (cancelled) {
                for (Future<FileOutcome> future : inFlight) future.cancel(true);
                pool.shutdownNow();
            } else {
                pool.shutdown();
            }
            try {
                if (!pool.awaitTermination(5, TimeUnit.SECONDS)) pool.shutdownNow();
            } catch (InterruptedException e) {
                pool.shutdownNow();
                if (!control.isCancellationRequested()) interruptedExternally = true;
            }
            control.bindCoordinator(null);
            // A cancel() may have interrupted this thread just before unbinding; that interrupt belongs
            // to the search, so clear it rather than leak it into the caller's next blocking call.
            if (control.isCancellationRequested() && !interruptedExternally) Thread.interrupted();
        }

        if (interruptedExternally) {
            Thread.currentThread().interrupt();
            throw new InterruptedException("Search was interrupted.");
        }

        results.sort(Comparator.comparing(r -> config.root().relativize(r.file()).toString()));
        long occurrences = results.stream().mapToLong(SearchResult::occurrences).sum();
        return new SearchReport(received, results, occurrences, errors, System.nanoTime() - started,
                control.isCancellationRequested(), metrics.linesScanned, metrics.bytesScanned,
                metrics.totalFileProcessingNanos, metrics.binaryFilesSkipped);
    }

    private static Future<FileOutcome> takeNext(CompletionService<FileOutcome> completed,
                                                Set<Future<FileOutcome>> inFlight) throws InterruptedException {
        Future<FileOutcome> future = completed.take();
        inFlight.remove(future);
        return future;
    }

    private void collect(Future<FileOutcome> future, List<SearchResult> results, List<SearchError> errors,
                         MutableMetrics metrics, SearchControl control)
            throws InterruptedException {
        try {
            FileOutcome outcome = future.get();
            if (outcome.result() != null) {
                results.add(outcome.result());
                control.reportResult(outcome.result());
            }
            if (outcome.error() != null) errors.add(outcome.error());
            metrics.linesScanned += outcome.linesScanned();
            metrics.bytesScanned += outcome.bytesRead();
            metrics.totalFileProcessingNanos += outcome.processingNanos();
            if (outcome.binary()) metrics.binaryFilesSkipped++;
        } catch (CancellationException ignored) {
            // A cancelled file task has no result to aggregate.
        } catch (ExecutionException e) {
            errors.add(new SearchError(config.root(), "Unexpected worker error: " + e.getCause()));
        }
    }

    private List<Path> discoverFiles(SearchControl control, List<SearchError> errors) throws IOException, InterruptedException {
        if (!Files.isDirectory(config.root())) throw new IOException("Not a valid directory: " + config.root());
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(config.root(), new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (Thread.currentThread().isInterrupted() || control.isCancellationRequested()) return FileVisitResult.TERMINATE;
                if (!dir.equals(config.root()) && config.excludedDirectories().contains(dir.getFileName().toString())) return FileVisitResult.SKIP_SUBTREE;
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (Thread.currentThread().isInterrupted() || control.isCancellationRequested()) return FileVisitResult.TERMINATE;
                if (attrs.isRegularFile() && config.accepts(file)) files.add(file);
                return FileVisitResult.CONTINUE;
            }

            @Override public FileVisitResult visitFileFailed(Path file, IOException exc) {
                errors.add(new SearchError(file, describeError(exc)));
                return FileVisitResult.CONTINUE;
            }
        });
        if (Thread.currentThread().isInterrupted() && !control.isCancellationRequested()) {
            throw new InterruptedException("Search was interrupted during file discovery.");
        }
        return files;
    }

    private FileOutcome scan(Path file) {
        List<SearchResult.LineMatch> matches = new ArrayList<>();
        long count = 0;
        long lineNumber = 0;
        long started = System.nanoTime();
        CountingInputStream input = null;
        try {
            CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            input = new CountingInputStream(Files.newInputStream(file));
            try (LineReader reader = new LineReader(input, decoder)) {
                if (reader.looksBinary()) {
                    return new FileOutcome(null, null, 0, input.bytesRead(), System.nanoTime() - started, true);
                }
                String line;
                while (!Thread.currentThread().isInterrupted() && (line = reader.readLine()) != null) {
                    lineNumber++;
                    int found = countOccurrences(line);
                    if (found > 0) {
                        matches.add(new SearchResult.LineMatch(lineNumber, shorten(line), found));
                        count += found;
                    }
                }
            }
            return new FileOutcome(toResult(file, matches, count), null,
                    lineNumber, input.bytesRead(), System.nanoTime() - started, false);
        } catch (CharacterCodingException e) {
            // Keep the matches found before the bad bytes, and report where decoding stopped.
            return new FileOutcome(toResult(file, matches, count),
                    new SearchError(file, "File is not valid UTF-8 after line " + lineNumber + "."),
                    lineNumber, bytesRead(input), System.nanoTime() - started, false);
        } catch (IOException | SecurityException e) {
            return new FileOutcome(toResult(file, matches, count), new SearchError(file, describeError(e)),
                    lineNumber, bytesRead(input), System.nanoTime() - started, false);
        }
    }

    private static SearchResult toResult(Path file, List<SearchResult.LineMatch> matches, long count) {
        return count == 0 ? null : new SearchResult(file, matches, count);
    }

    static String shorten(String line) {
        if (line.length() <= MAX_STORED_LINE_LENGTH) return line;
        int end = MAX_STORED_LINE_LENGTH;
        if (Character.isHighSurrogate(line.charAt(end - 1))) end--;
        return line.substring(0, end) + "…";
    }

    private long bytesRead(CountingInputStream input) {
        return input == null ? 0 : input.bytesRead();
    }

    static String describeError(Exception error) {
        if (error instanceof AccessDeniedException || error instanceof SecurityException) return "Access denied.";
        if (error instanceof NoSuchFileException) return "File disappeared before or during reading.";
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private int countOccurrences(String line) {
        Matcher matcher = pattern.matcher(interruptibleMatching ? new InterruptibleText(line) : line);
        int count = 0;
        while (matcher.find()) {
            if (matcher.end() > matcher.start()) count++; // empty matches (e.g. lookarounds) are not occurrences
        }
        return count;
    }

    /** Text that throws once the reading thread is interrupted; the regex engine reads it through charAt. */
    static final class InterruptibleText implements CharSequence {
        private final CharSequence text;
        private int reads;

        InterruptibleText(CharSequence text) { this.text = text; }

        @Override public char charAt(int index) {
            // Checking every read would slow normal matching; every 4096 reads stops a runaway match quickly.
            if ((++reads & 4095) == 0 && Thread.currentThread().isInterrupted()) throw new MatchInterruptedException();
            return text.charAt(index);
        }

        @Override public int length() { return text.length(); }
        @Override public CharSequence subSequence(int start, int end) { return text.subSequence(start, end); }
        @Override public String toString() { return text.toString(); }
    }

    static final class MatchInterruptedException extends RuntimeException {
        MatchInterruptedException() { super("Regex matching was interrupted.", null, false, false); }
    }

    private record FileOutcome(SearchResult result, SearchError error, long linesScanned,
                               long bytesRead, long processingNanos, boolean binary) { }

    private static final class MutableMetrics {
        private long linesScanned;
        private long bytesScanned;
        private long totalFileProcessingNanos;
        private int binaryFilesSkipped;
    }

    /**
     * Splits a stream into lines at the byte level and decodes each line on its own, so invalid UTF-8 is
     * reported at the line where it occurs instead of failing a whole read-ahead chunk, and the matches
     * found before it are kept. Lines end in \n or \r\n.
     */
    static final class LineReader implements AutoCloseable {
        private final InputStream input;
        private final CharsetDecoder decoder;
        private final byte[] buffer = new byte[64 * 1024];
        private final ByteArrayOutputStream carry = new ByteArrayOutputStream(256);
        private int position;
        private int limit;
        private boolean started;

        LineReader(InputStream input, CharsetDecoder decoder) {
            this.input = input;
            this.decoder = decoder;
        }

        /** Treats a file as binary when its first bytes contain a NUL, the same heuristic grep and git use. */
        boolean looksBinary() throws IOException {
            fillFirst();
            int end = Math.min(limit, BINARY_SNIFF_BYTES);
            for (int i = 0; i < end; i++) if (buffer[i] == 0) return true;
            return false;
        }

        String readLine() throws IOException {
            fillFirst();
            while (true) {
                if (position == limit) {
                    int read = input.read(buffer, 0, buffer.length);
                    if (read <= 0) {
                        if (carry.size() == 0) return null;
                        String last = decodeCarry();
                        carry.reset();
                        return last;
                    }
                    position = 0;
                    limit = read;
                }
                for (int i = position; i < limit; i++) {
                    if (buffer[i] != '\n') continue;
                    String line;
                    if (carry.size() == 0) {
                        line = decode(buffer, position, i - position);
                    } else {
                        carry.write(buffer, position, i - position);
                        line = decodeCarry();
                        carry.reset();
                    }
                    position = i + 1;
                    return line;
                }
                carry.write(buffer, position, limit - position);
                position = limit;
            }
        }

        private void fillFirst() throws IOException {
            if (started) return;
            started = true;
            limit = input.readNBytes(buffer, 0, buffer.length);
        }

        private String decodeCarry() throws CharacterCodingException {
            byte[] bytes = carry.toByteArray();
            return decode(bytes, 0, bytes.length);
        }

        private String decode(byte[] bytes, int offset, int length) throws CharacterCodingException {
            if (length > 0 && bytes[offset + length - 1] == '\r') length--;
            return decoder.reset().decode(ByteBuffer.wrap(bytes, offset, length)).toString();
        }

        @Override public void close() throws IOException { input.close(); }
    }

    private static final class CountingInputStream extends FilterInputStream {
        private long bytesRead;

        private CountingInputStream(InputStream input) { super(input); }

        @Override public int read() throws IOException {
            int value = super.read();
            if (value >= 0) bytesRead++;
            return value;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            int count = super.read(buffer, offset, length);
            if (count > 0) bytesRead += count;
            return count;
        }

        long bytesRead() { return bytesRead; }
    }

    public record SearchReport(int filesScanned, List<SearchResult> results, long occurrences,
                               List<SearchError> errors, long elapsedNanos, boolean cancelled,
                               long linesScanned, long bytesScanned, long totalFileProcessingNanos,
                               int binaryFilesSkipped) {
        public SearchReport {
            results = List.copyOf(results);
            errors = List.copyOf(errors);
        }

        public SearchReport(int filesScanned, List<SearchResult> results, long occurrences,
                            List<SearchError> errors, long elapsedNanos, boolean cancelled,
                            long linesScanned, long bytesScanned, long totalFileProcessingNanos) {
            this(filesScanned, results, occurrences, errors, elapsedNanos, cancelled, linesScanned,
                    bytesScanned, totalFileProcessingNanos, 0);
        }

        public SearchReport(int filesScanned, List<SearchResult> results, long occurrences,
                            List<SearchError> errors, long elapsedNanos) {
            this(filesScanned, results, occurrences, errors, elapsedNanos, false, 0, 0, 0);
        }

        public SearchReport(int filesScanned, List<SearchResult> results, long occurrences,
                            List<SearchError> errors, long elapsedNanos, boolean cancelled) {
            this(filesScanned, results, occurrences, errors, elapsedNanos, cancelled, 0, 0, 0);
        }

        public double elapsedSeconds() { return elapsedNanos / 1_000_000_000.0; }
        public double filesPerSecond() { return elapsedNanos == 0 ? 0 : filesScanned * 1_000_000_000.0 / elapsedNanos; }
        public double averageFileSeconds() {
            return filesScanned == 0 ? 0 : totalFileProcessingNanos / (double) filesScanned / 1_000_000_000.0;
        }
        public int errorCount() { return errors.size(); }
    }
}
