#!/usr/bin/env python3
"""Records the README walkthrough video of the web UI with Playwright.

Start the app in demo mode first (for example `docker run --rm -p 8080:8080 file-search-demo`), then:
    pip install playwright && playwright install chromium
    python3 docs/demo/record_walkthrough.py http://localhost:8080 docs/demo
Frames are captured with the Chrome DevTools screencast and encoded by ffmpeg (must be on PATH) into
walkthrough.mp4 and a smaller walkthrough.gif preview.
"""
import base64
import os
import shutil
import subprocess
import sys
import tempfile

from playwright.sync_api import sync_playwright

URL = sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8080"
OUT = sys.argv[2] if len(sys.argv) > 2 else "docs/demo"
SIZE = {"width": 1280, "height": 760}

CAPTION_JS = """
(text) => {
  let el = document.getElementById('walkthrough-caption');
  if (!el) {
    el = document.createElement('div');
    el.id = 'walkthrough-caption';
    Object.assign(el.style, {
      position: 'fixed', left: '50%', bottom: '22px', transform: 'translateX(-50%)', zIndex: 9999,
      background: 'rgba(10,12,16,.88)', color: '#fff', padding: '10px 18px', borderRadius: '10px',
      font: '500 16px/1.4 system-ui, sans-serif', maxWidth: '80%', textAlign: 'center',
      boxShadow: '0 6px 24px rgba(0,0,0,.35)', transition: 'opacity .25s',
    });
    document.body.append(el);
  }
  el.style.opacity = text ? '1' : '0';
  if (text) el.textContent = text;
}
"""


def main():
    os.makedirs(OUT, exist_ok=True)
    with sync_playwright() as p:
        executable = os.environ.get("CHROME") or shutil.which("google-chrome") or None
        browser = p.chromium.launch(executable_path=executable)
        context = browser.new_context(viewport=SIZE, color_scheme="dark", device_scale_factor=1)
        page = context.new_page()
        frames_dir = tempfile.mkdtemp(prefix="walkthrough-")
        frames = []  # (timestamp, path)
        cdp = context.new_cdp_session(page)

        def on_frame(event):
            path = os.path.join(frames_dir, f"{len(frames):06d}.jpg")
            with open(path, "wb") as f:
                f.write(base64.b64decode(event["data"]))
            frames.append((event["metadata"]["timestamp"], path))
            cdp.send("Page.screencastFrameAck", {"sessionId": event["sessionId"]})

        cdp.on("Page.screencastFrame", on_frame)
        cdp.send("Page.startScreencast", {"format": "jpeg", "quality": 92,
                                          "maxWidth": SIZE["width"], "maxHeight": SIZE["height"]})
        caption = lambda text, wait=2200: (page.evaluate(CAPTION_JS, text), page.wait_for_timeout(wait))

        page.goto(URL)
        page.wait_for_selector("#demo-banner:not([hidden])", timeout=15000)
        caption("A multithreaded Java search engine with a Spring Boot + Server-Sent Events web UI", 3200)

        # 1. Literal search over everything, results streaming in.
        caption("Search ~4,000 kernel source files for a literal string with 4 worker threads")
        page.select_option("#demo-root", "")
        page.fill("#query", "")
        page.type("#query", "EXPORT_SYMBOL_GPL", delay=55)
        page.fill("#threads", "4")
        page.click("#search-button")
        caption("Each matching file is pushed to the browser the moment a worker finishes it", 1200)
        page.wait_for_selector("#search-button:not(.stop)", timeout=60000)
        page.wait_for_timeout(1500)
        caption("Files scanned, matches, occurrences and timing come from the engine's own metrics", 3000)
        page.fill("#filter", "")
        page.type("#filter", "mm/", delay=90)
        caption("Filter the result list by path", 2200)
        page.fill("#filter", "")

        # 2. Regex search in one folder, with highlighting.
        caption("Switch to a Java regular expression, limited to the kernel/ folder")
        page.select_option("#demo-root", "kernel")
        page.check("#regex")
        page.fill("#query", "")
        page.type("#query", r"\bspin_lock_irq(save)?\(", delay=45)
        page.click("#search-button")
        page.wait_for_selector("#search-button:not(.stop)", timeout=60000)
        page.wait_for_timeout(800)
        page.locator("#result-list .lines").first.scroll_into_view_if_needed()
        caption("Matching lines with line numbers, highlighted in place", 3000)

        # 3. Cancellation keeps partial results.
        caption("Start a broad single-threaded search, then stop it early")
        page.select_option("#demo-root", "")
        page.fill("#threads", "1")
        page.fill("#extensions", "")
        page.fill("#query", r"\w+\(\w+, \w+\)")
        page.click("#search-button")
        page.wait_for_function("document.querySelectorAll('#result-list > li').length >= 40", timeout=20000)
        page.click("#search-button")  # now labelled "Stop search"
        page.wait_for_selector("#search-button:not(.stop)", timeout=30000)
        caption("Cancelled cleanly: workers are interrupted, results found so far stay on screen", 3200)

        # 4. Validation.
        caption("Bad input gets a readable error instead of a stack trace")
        page.check("#regex")
        page.fill("#query", "(unclosed")
        page.click("#search-button")
        page.wait_for_selector("#form-error:not([hidden])", timeout=10000)
        page.wait_for_timeout(2600)
        page.fill("#query", "x*")
        page.click("#search-button")
        caption("Patterns that match empty text are rejected too, so counts stay meaningful", 3000)
        caption("", 600)

        cdp.send("Page.stopScreencast")
        context.close()
        browser.close()
    encode(frames, frames_dir)


def encode(frames, frames_dir):
    """Screencast frames arrive only when the page changes, so each one is held until the next arrives."""
    concat = os.path.join(frames_dir, "frames.txt")
    with open(concat, "w") as f:
        for (ts, path), nxt in zip(frames, frames[1:] + [(frames[-1][0] + 1.0, None)]):
            f.write(f"file '{path}'\nduration {max(nxt[0] - ts, 0.001):.3f}\n")
        f.write(f"file '{frames[-1][1]}'\n")
    mp4 = os.path.join(OUT, "walkthrough.mp4")
    gif = os.path.join(OUT, "walkthrough.gif")
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "concat", "-safe", "0", "-i", concat,
                    "-vf", "fps=30,format=yuv420p", "-c:v", "libx264", "-crf", "23", "-preset", "slow",
                    "-movflags", "+faststart", mp4], check=True)
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-i", mp4, "-vf",
                    "fps=10,scale=960:-1:flags=lanczos,split[a][b];[a]palettegen=max_colors=128[p];"
                    "[b][p]paletteuse=dither=bayer:bayer_scale=4", gif], check=True)
    shutil.rmtree(frames_dir)
    print("wrote", mp4, "and", gif)


if __name__ == "__main__":
    main()
