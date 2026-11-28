package search.web;

import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.file.Path;
import java.util.List;

@RestController
@RequestMapping("/api")
class SearchController {
    private final SearchJobService searches;

    SearchController(SearchJobService searches) {
        this.searches = searches;
    }

    @GetMapping("/defaults")
    SearchViews.Defaults defaults() {
        return new SearchViews.Defaults(Path.of("").toAbsolutePath().toString(),
                Math.max(1, Runtime.getRuntime().availableProcessors()),
                List.of("java", "txt", "md", "json", "xml", "py", "js", "cpp"),
                List.of(".git", "target", "node_modules"));
    }

    @PostMapping("/searches")
    @ResponseStatus(HttpStatus.CREATED)
    SearchViews.Started start(@Valid @RequestBody SearchRequest request) {
        return new SearchViews.Started(searches.start(request));
    }

    /** Streams progress, each matching file, and a final summary as Server-Sent Events. */
    @GetMapping(path = "/searches/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter events(@PathVariable String id) {
        SearchJob job = searches.get(id);
        SseEmitter emitter = new SseEmitter(0L); // no timeout: the job decides when the stream ends
        job.subscribe(emitter);
        return emitter;
    }

    @DeleteMapping("/searches/{id}")
    @ResponseStatus(HttpStatus.ACCEPTED)
    void cancel(@PathVariable String id) {
        searches.cancel(id);
    }
}
