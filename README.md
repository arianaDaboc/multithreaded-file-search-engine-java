# Multithreaded File Search Engine

[![CI](https://github.com/arianaDaboc/multithreaded-file-search-engine-java/actions/workflows/ci.yml/badge.svg)](https://github.com/arianaDaboc/multithreaded-file-search-engine-java/actions/workflows/ci.yml)
[![Coverage](https://raw.githubusercontent.com/arianaDaboc/multithreaded-file-search-engine-java/badges/jacoco.svg)](https://github.com/arianaDaboc/multithreaded-file-search-engine-java/actions/workflows/ci.yml)
[![Branches](https://raw.githubusercontent.com/arianaDaboc/multithreaded-file-search-engine-java/badges/branches.svg)](https://github.com/arianaDaboc/multithreaded-file-search-engine-java/actions/workflows/ci.yml)
![Java 17 | 21](https://img.shields.io/badge/Java-17%20%7C%2021-blue)
[![Latest release](https://img.shields.io/github/v/release/arianaDaboc/multithreaded-file-search-engine-java?display_name=tag&sort=semver)](https://github.com/arianaDaboc/multithreaded-file-search-engine-java/releases/latest)

**[▶ Try the live demo](https://file-search-demo.onrender.com)** · **[Watch the 40-second video](https://cdn.jsdelivr.net/gh/arianaDaboc/multithreaded-file-search-engine-java@gh-pages/walkthrough.mp4)**

A Java application that searches text recursively through local files. It runs from the CLI or a web interface (Spring Boot backend, live results in the browser), uses a fixed thread pool to scan files concurrently, and can save search history in SQLite.

[![Walkthrough of the web interface: a literal search streaming results, a regex search, stopping a search, and input validation](docs/demo/walkthrough.gif)](https://cdn.jsdelivr.net/gh/arianaDaboc/multithreaded-file-search-engine-java@gh-pages/walkthrough.mp4)

*40-second walkthrough recorded against the demo image. **[▶ Watch it in your browser](https://cdn.jsdelivr.net/gh/arianaDaboc/multithreaded-file-search-engine-java@gh-pages/walkthrough.mp4)** (plays right away, no download). Try it yourself with `docker run` or a one-click deploy, see [Live demo](#live-demo).*

## What it does

- Searches literal text or Java regular expressions, with optional case-insensitive matching.
- Filters by file extension and skips selected directories.
- Reports matching files, line numbers, occurrences, and scan statistics.
- Streams results to the browser while the search runs: each matching file appears as soon as a worker finishes it, with a live progress bar.
- Cancels an active search from the web UI (the search button becomes **Stop search** while running) or with `Ctrl+C` in the CLI. Completed results remain available; partial runs are not saved as completed history.
- Continues after unreadable files and reports the path and reason, including invalid UTF-8.
- Skips binary files (a NUL byte in the first 8 KB) and stores at most 500 characters of each matching line.
- Benchmarked with JMH on the Linux kernel source against GNU grep and ripgrep (see [Benchmark](#benchmark)).
- Saves completed searches and their matching lines to a local SQLite database.

## How it was built

1. **Recursive search:** added configuration and directory traversal, then implemented literal, regex, case, extension, and excluded-directory filters.
2. **Concurrency:** added a fixed `ExecutorService` pool with one file per task. A `CompletionService` collects completed tasks, while bounded submissions limit queued work.
3. **CLI and benchmark:** added command-line options, result summaries, worker-count comparisons, and CSV output.
4. **Persistence:** added a JDBC repository and SQLite tables for search runs, matched files, and matching lines. Writes use transactions; existing databases are upgraded with new metric columns when opened.
5. **Web interface:** replaced the original JavaFX desktop app with a Spring Boot backend and a browser UI. The backend reuses the same search engine and database repository; searches run on background threads and stream to the page over Server-Sent Events.
6. **Reliability and measurements:** added cancellation, per-file error reporting, UTF-8 validation, progress updates, and performance metrics.

## Web interface

The backend is a thin layer over the engine: it starts each search on its own coordinator thread and turns the engine's progress and result callbacks into Server-Sent Events.

| Endpoint | Purpose |
| --- | --- |
| `POST /api/searches` | Validates the form and starts a search; returns its id (`400` with a readable message for a bad path or regex, `429` when too many searches are running). |
| `GET /api/searches/{id}/events` | SSE stream: `progress` (files discovered / scanned), one `match` per matching file, then `done` with the final metrics and any unreadable files. |
| `DELETE /api/searches/{id}` | Stops the search. Results found so far stay visible; a stopped run is not saved as history. |
| `GET /api/history`, `GET /api/history/{id}/matches` | Saved runs from SQLite, and the matching files and lines of one run. |

Each job records its events before broadcasting them, under the same lock a new subscriber takes to replay the job so far. A browser that connects late, reconnects, or reloads the page therefore gets every match exactly once. Progress events are throttled to about ten per second; matches are never dropped.

SSE was chosen over WebSockets because the data flows one way (server to browser), it works over plain HTTP, and the browser's `EventSource` reconnects on its own. The frontend is plain HTML, CSS, and JavaScript served by Spring Boot, so there is no separate build step.

The server reads and lists files on the machine it runs on, so it listens on `127.0.0.1` only by default (`server.address` in `application.properties`). The public [live demo](#live-demo) runs in a locked-down mode instead.

## Live demo

The same app runs as a public demo in **demo mode** (Spring profile `demo`). It searches a bundled, read-only slice of the Linux 6.8 source (about 4,500 files, 64 MB: `kernel/`, `mm/`, `fs/ext4`, `net/ipv4`, `include/linux`, `lib`, `ipc`, `init`, `block`, `crypto`), so anyone can try it without being able to read the server's own files.

Run it locally:

```bash
docker build -t file-search-demo .
docker run --rm -p 8080:8080 file-search-demo   # http://localhost:8080
```

It is live at **<https://file-search-demo.onrender.com>** (free hosting: the first visit after a quiet period takes about a minute to wake the server, and searches are slower than on a laptop).

To deploy your own copy for free on Render: [![Deploy to Render](https://render.com/images/deploy-to-render-button.svg)](https://render.com/deploy?repo=https://github.com/arianaDaboc/multithreaded-file-search-engine-java) (uses [`render.yaml`](render.yaml); the free plan sleeps when idle, so the first visit after a while takes about a minute to wake up). The same image works on any host that runs a Dockerfile and sets `PORT`.

What demo mode locks down ([`DemoMode`](src/main/java/search/web/DemoMode.java), tested in [`DemoModeTest`](src/test/java/search/web/DemoModeTest.java)):

- **Only the bundled folder.** The UI offers a folder picker instead of a path box, and the server resolves every requested folder inside the corpus. Absolute paths, `..`, and symbolic links that lead outside are rejected with a readable message, and the corpus is read-only in the image.
- **Bounded work.** At most 4 threads per search and 3 searches at once, queries up to 200 characters, and every search is cancelled after 30 seconds.
- **No runaway regexes.** Java's regex engine never checks for interrupts, so a pattern like `((a+)+)+b` could keep a CPU busy forever. In demo mode the engine matches through a `CharSequence` that throws once its worker is interrupted, so the timeout really stops it.
- **No shared history.** Nothing is saved to SQLite and the History tab is hidden, so visitors never see each other's queries.

The walkthrough above is recorded by [`docs/demo/record_walkthrough.py`](docs/demo/record_walkthrough.py) (Playwright + ffmpeg), so it can be re-recorded after any UI change.

## Concurrency and error handling

Each worker reads one file and returns its own result. Workers do not write to a shared result list: the coordinating thread collects and sorts completed results. On cancellation, the engine stops submitting tasks, cancels outstanding futures, interrupts workers, and shuts down the pool.

Unreadable files do not stop the rest of the search. The report includes each affected path and reason. Invalid UTF-8 is reported with the line where decoding stopped, instead of being silently replaced, and matches found earlier in that file are kept. Regular expressions that can match empty text (such as `x*` or `^`) are rejected because they would count every position as a match.

Only unfinished tasks are tracked, so memory stays bounded by the in-flight limit rather than by the number of files. Cancellation interrupts the coordinating thread only while the search is running, and any leftover interrupt is cleared before `search` returns.

## Metrics

The CLI, web interface, benchmark CSV, and saved history include:

- files and lines scanned, matching files, and occurrences;
- bytes actually read and elapsed search time;
- files per second, average worker processing time per file, and error count.

Directory discovery is excluded from elapsed search time. Average file processing is the mean worker time per completed file, so it can differ from wall-clock time when tasks run concurrently.

## Benchmark

Measured on the Linux 6.8 source tree (83,546 text files, 1.40 GB) on a 4-vCPU Intel Xeon @ 2.1 GHz with 16 GB RAM, JDK 21. Everything needed to reproduce it is in [`benchmark/`](benchmark), raw results included.

![Search throughput vs. worker threads](docs/benchmark.svg)

**Method.** The engine is timed in-process with [JMH](https://github.com/openjdk/jmh) ([`SearchEngineBenchmark`](benchmark/src/main/java/search/bench/SearchEngineBenchmark.java)): each sample is one complete search, after 5 warm-up searches that let the JIT compile the hot paths and fill the OS page cache, and the chart plots the median of 10 samples. GNU grep and ripgrep are timed by [`compare.py`](benchmark/compare.py) as separate processes, again median of 10 after 3 warm-ups, writing their output to a file so neither can short-circuit on `/dev/null`. All tools search the same files (binary files skipped), and the match counts agree: 19,777 lines for the literal search; 22,669 for the regex (ripgrep: 22,664, a difference in how it treats a few files with invalid UTF-8).

**End-to-end comparison** (wall clock per search, median of 10, warm cache):

| Search | This engine, 4 threads (CLI, incl. JVM start) | This engine, 4 threads (JMH, in-process) | GNU grep 3.11, 1 thread | ripgrep 14.1, 1 thread | ripgrep 14.1, 4 threads |
| --- | ---: | ---: | ---: | ---: | ---: |
| Literal `EXPORT_SYMBOL_GPL` | 3.36 s | 2.33 s | 1.22 s | 0.64 s | 0.21 s |
| Regex `\b[a-z_]+_lock_irq(save)?\(` | 6.64 s | 5.76 s | 0.95 s | 0.68 s | 0.21 s |

**What the numbers say.**

- **Threads help up to the core count.** Going from 1 to 4 workers makes a search 3.2× faster (literal) and 3.6× faster (regex) on 4 cores. Past 4 there is no further gain: the work is CPU-bound and the extra threads only add scheduling overhead, which is why the default is one thread per core.
- **The dedicated tools are much faster, and the reasons are known.** grep and ripgrep search raw bytes with SIMD literal scanning and only look at the lines around a candidate match. This engine decodes every line to a Java `String` (it validates UTF-8 so it can report the exact line where a file stops being valid UTF-8) and runs `java.util.regex` on each line. That limits it to about 190 MB/s per core for the literal and 70 MB/s for the regex. Byte-level prefiltering of literals and skipping the per-line decode for ASCII-only blocks are the obvious next steps.
- **A cold CLI run costs about one extra second** (JVM start-up, JIT warm-up and printing the results). That matters for one-off searches, not for the long-running web server.

Reproduce it (about 30 minutes on 4 cores):

```bash
benchmark/fetch-linux.sh /tmp/corpus           # downloads and extracts Linux 6.8 from kernel.org
benchmark/run.sh /tmp/corpus/linux-6.8         # JMH, grep/ripgrep comparison, then redraws docs/benchmark.svg
```

The run used Ubuntu's `linux-source-6.8.0` package, the same tree plus Ubuntu's patches and one 418 MB prebuilt binary that every tool skips. The CLI's `--benchmark 1,2,4,8 --csv results.csv` option is still there for quick, unscientific comparisons on your own folders.

## Continuous integration

Every push and pull request runs [GitHub Actions](.github/workflows/ci.yml) on JDK 17 and JDK 21: compile, all tests, a JaCoCo coverage report, and an 80% line-coverage gate. The coverage table is posted to the run summary, and the coverage badges above are regenerated on every push to `main`.

Pushing a tag that matches the version in `pom.xml` (for example `v1.0.0`) runs the [release workflow](.github/workflows/release.yml), which tests the build again, publishes the runnable jar with its SHA-256 checksum as a GitHub release, and pushes the demo image to `ghcr.io/arianadaboc/multithreaded-file-search-engine-java`.

## Technologies

Java 17 · Maven · Spring Boot · Docker · Server-Sent Events · HTML/CSS/JavaScript · `ExecutorService` · `Callable`/`Future` · `CompletionService` · Java NIO · JDBC · SQLite · JUnit 5 · JMH · JaCoCo · GitHub Actions

## Project layout

```text
src/main/java/search/       Search engine, configuration, CLI, result and control models
src/main/java/search/db/    SQLite schema, repository, and history model
src/main/java/search/web/   Spring Boot REST + SSE API (search jobs, history)
src/main/resources/static/  Web interface (HTML, CSS, JavaScript)
src/test/java/search/       Search, cancellation, metrics, error, CLI, database, and web API tests
.github/workflows/           CI (JDK 17 + 21, coverage) and release pipelines
benchmark/                  JMH benchmark, grep/ripgrep comparison, chart script and raw results
docs/                       Benchmark chart, web UI screenshot, walkthrough video and its recording script
Dockerfile, render.yaml     Live demo image and Render blueprint
```

## Run and verify

Run the automated tests (`verify` also writes the JaCoCo report to `target/site/jacoco/index.html` and fails the build if line coverage drops below 80%):

```powershell
mvn verify
```

Or download the ready-built jar from the [latest release](https://github.com/arianaDaboc/multithreaded-file-search-engine-java/releases/latest) and skip the build.

Start the web interface, then open <http://localhost:8080>:

```powershell
mvn spring-boot:run
```

Or build a standalone jar and run it:

```powershell
mvn package
java -jar target/multithreaded-file-search-1.0.0.jar
```

Search history is saved to `search-history.db` in the working directory; change it with `--search.database=path/to/file.db`.

Example CLI search:

```powershell
mvn exec:java "-Dexec.args=src SearchEngine --extensions java --threads 4"
```
