# Multithreaded File Search Engine

[![Watch the File Search Engine demo](docs/demo-preview.svg)](https://arianadaboc.github.io/multithreaded-file-search-engine-java/demo.html)

<p align="center">
  <a href="https://arianadaboc.github.io/multithreaded-file-search-engine-java/demo.html"><b>Watch the demo</b></a> (40 s, plays in the browser)
  &nbsp;·&nbsp;
  <a href="https://file-search-demo.onrender.com"><b>Try the live demo</b></a>
  &nbsp;·&nbsp;
  <a href="#benchmark"><b>Benchmark</b></a>
</p>

A Java application that searches text recursively through files, using a fixed thread pool to scan files concurrently. It runs from the CLI or a web interface (Spring Boot backend, results streamed live to the browser) and can save search history in SQLite.

[![Walkthrough of the web interface: a literal search streaming results, a regex search, stopping a search, and input validation](docs/demo/walkthrough.gif)](https://arianadaboc.github.io/multithreaded-file-search-engine-java/demo.html)

## What it does

- Searches literal text or Java regular expressions, optionally case-insensitive, filtered by file extension and skipping chosen directories.
- Reports matching files, line numbers, occurrences, and scan metrics (files, lines and bytes scanned, files/s, average time per file, errors).
- Streams each matching file to the browser as soon as a worker finishes it, with a live progress bar.
- Stops a running search from the web UI (**Stop search**) or with `Ctrl+C` in the CLI, keeping the results found so far.
- Keeps going after unreadable files and reports why, including the line where a file stops being valid UTF-8.
- Skips binary files (NUL byte in the first 8 KB), stores at most 500 characters per matching line, and rejects regexes that match empty text (`x*`, `^`).
- Saves completed searches and their matching lines to SQLite.

## How it works

**Concurrency.** A fixed `ExecutorService` scans one file per task, and a `CompletionService` hands finished results back to a single coordinating thread, so workers never share a result list. Only unfinished tasks are tracked, which keeps memory bounded by the in-flight limit rather than by the number of files. Cancelling stops submissions, cancels outstanding futures, interrupts workers and shuts down the pool; a leftover interrupt is cleared before `search` returns.

**Web interface.** The Spring Boot backend runs each search on its own thread and turns the engine's callbacks into Server-Sent Events. SSE fits because data only flows from server to browser, works over plain HTTP, and `EventSource` reconnects by itself. Each job records its events before broadcasting them, under the same lock a new subscriber takes to replay the job, so a browser that connects late or reloads gets every match exactly once. The frontend is plain HTML, CSS and JavaScript with no build step.

| Endpoint | Purpose |
| --- | --- |
| `POST /api/searches` | Validates and starts a search (`400` for a bad path or regex, `429` when too many are running). |
| `GET /api/searches/{id}/events` | SSE stream: `progress`, one `match` per file, then `done` with the final metrics. |
| `DELETE /api/searches/{id}` | Stops the search; a stopped run is not saved to history. |
| `GET /api/history`, `GET /api/history/{id}/matches` | Saved runs and the matches of one run. |

Because the server reads files on its own machine, it listens on `127.0.0.1` only by default.

## Live demo

The public demo runs the same app in **demo mode** (Spring profile `demo`) at **<https://file-search-demo.onrender.com>**. It searches a bundled, read-only slice of the Linux 6.8 source (about 4,500 files, 64 MB). It is on free hosting, so the first visit after a quiet period takes about a minute to wake up.

Demo mode ([`DemoMode`](src/main/java/search/web/DemoMode.java), tested in [`DemoModeTest`](src/test/java/search/web/DemoModeTest.java)) locks things down:

- **Only the bundled folder:** a folder picker replaces the path box, and absolute paths, `..` and symbolic links leading outside are rejected.
- **Bounded work:** at most 4 threads per search, 3 searches at once, 200-character queries, and a 30-second timeout.
- **No runaway regexes:** Java's regex engine ignores interrupts, so a pattern like `((a+)+)+b` could spin forever. In demo mode matching goes through a `CharSequence` that throws once the worker is interrupted, so the timeout really stops it.
- **No shared history:** nothing is saved, so visitors never see each other's queries.

Run it yourself with Docker, or deploy your own copy with [![Deploy to Render](https://render.com/images/deploy-to-render-button.svg)](https://render.com/deploy?repo=https://github.com/arianaDaboc/multithreaded-file-search-engine-java):

```bash
docker build -t file-search-demo .
docker run --rm -p 8080:8080 file-search-demo   # http://localhost:8080
```

The walkthrough video is recorded by [`docs/demo/record_walkthrough.py`](docs/demo/record_walkthrough.py) (Playwright + ffmpeg).

## Benchmark

Linux 6.8 source tree (83,546 text files, 1.40 GB), 4-vCPU Intel Xeon @ 2.1 GHz, JDK 21. Scripts and raw results are in [`benchmark/`](benchmark).

![Search throughput vs. worker threads](docs/benchmark.svg)

The engine is timed in-process with [JMH](https://github.com/openjdk/jmh): each sample is one full search, after 5 warm-ups, and the chart shows the median of 10. GNU grep and ripgrep are timed as separate processes by [`compare.py`](benchmark/compare.py) (median of 10 after 3 warm-ups, output written to a file so no tool can skip work). All tools search the same files and find the same matches (19,777 lines literal; 22,669 regex, 22,664 for ripgrep).

| Search (median, warm cache) | Engine, 4 threads (JMH) | Engine CLI, 4 threads | grep, 1 thread | ripgrep, 1 thread | ripgrep, 4 threads |
| --- | ---: | ---: | ---: | ---: | ---: |
| Literal `EXPORT_SYMBOL_GPL` | 2.33 s | 3.36 s | 1.22 s | 0.64 s | 0.21 s |
| Regex `\b[a-z_]+_lock_irq(save)?\(` | 5.76 s | 6.64 s | 0.95 s | 0.68 s | 0.21 s |

- **Threads help up to the core count:** 1 → 4 workers is 3.2× faster (literal) and 3.6× (regex). Past 4 cores there is no gain, so the default is one thread per core.
- **grep and ripgrep are faster, for known reasons:** they scan raw bytes with SIMD prefilters, while this engine decodes and validates every line as UTF-8 and runs `java.util.regex` per line (about 190 MB/s per core for the literal, 70 MB/s for the regex). Byte-level literal prefiltering is the obvious next step.
- **A cold CLI run adds about a second** (JVM start-up and JIT warm-up), which doesn't affect the long-running web server.

Reproduce it (about 30 minutes on 4 cores): `benchmark/fetch-linux.sh /tmp/corpus`, then `benchmark/run.sh /tmp/corpus/linux-6.8`.

## Continuous integration

Every push and pull request is built and tested on JDK 17 and 21 with [GitHub Actions](.github/workflows/ci.yml), including a JaCoCo report and an 80% line-coverage gate. Pushing a tag that matches the `pom.xml` version (e.g. `v1.0.0`) [publishes](.github/workflows/release.yml) the jar as a GitHub release and the demo image to GHCR.

## Run it

```powershell
mvn verify                 # tests + coverage report (target/site/jacoco/index.html)
mvn spring-boot:run        # web interface on http://localhost:8080
mvn package; java -jar target/multithreaded-file-search-1.0.0.jar   # standalone jar
mvn exec:java "-Dexec.args=src SearchEngine --extensions java --threads 4"   # CLI search
```

History goes to `search-history.db` in the working directory (change it with `--search.database=path/to/file.db`). CLI options: `--ignore-case --regex --threads N --extensions java,txt --exclude .git,target --benchmark 1,2,4,8 --csv results.csv --database history.db`.

## Technologies

Java 17 · Maven · Spring Boot · Server-Sent Events · `ExecutorService` / `CompletionService` · Java NIO · JDBC · SQLite · HTML/CSS/JavaScript · JUnit 5 · JMH · JaCoCo · Docker · GitHub Actions

## Project layout

```text
src/main/java/search/       Search engine, configuration, CLI
src/main/java/search/db/    SQLite schema and history repository
src/main/java/search/web/   Spring Boot REST + SSE API, demo mode
src/main/resources/static/  Web interface
src/test/java/search/       Engine, CLI, database, web API and demo-mode tests
benchmark/                  JMH benchmark, grep/ripgrep comparison, chart script, raw results
docs/                       Benchmark chart, walkthrough video and its recording script
.github/workflows/          CI and release pipelines
Dockerfile, render.yaml     Demo image and Render blueprint
```
