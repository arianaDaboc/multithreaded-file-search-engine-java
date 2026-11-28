package search.web;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The public demo must only ever search its bundled corpus, whatever a visitor sends. */
@SpringBootTest
@AutoConfigureMockMvc
class DemoModeTest {
    @TempDir static Path dataDir;
    @TempDir static Path corpus;
    @TempDir static Path outside;

    @Autowired MockMvc mvc;
    @Autowired SearchJobService searches;

    @DynamicPropertySource
    static void demo(DynamicPropertyRegistry registry) {
        registry.add("search.database", () -> dataDir.resolve("demo-test.db").toString());
        registry.add("search.demo.enabled", () -> "true");
        registry.add("search.demo.root", corpus::toString);
        registry.add("search.demo.corpus-label", () -> "a test corpus");
        registry.add("search.demo.max-threads", () -> "4");
        registry.add("search.demo.timeout-seconds", () -> "2");
    }

    @BeforeAll
    static void files() throws Exception {
        Files.createDirectories(corpus.resolve("kernel"));
        Files.createDirectories(corpus.resolve("mm"));
        Files.writeString(corpus.resolve("kernel/fork.c"), "int x; // needle\n");
        Files.writeString(corpus.resolve("mm/slab.c"), "needle needle\n");
        Files.writeString(outside.resolve("secret.txt"), "needle in a private file\n");
        Files.createSymbolicLink(corpus.resolve("escape"), outside);
    }

    @Test
    void defaultsDescribeTheDemoInsteadOfTheServerFolder() throws Exception {
        mvc.perform(get("/api/defaults"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.root").value(""))
                .andExpect(jsonPath("$.demo.corpus").value("a test corpus"))
                .andExpect(jsonPath("$.demo.folders", hasSize(3)))
                .andExpect(jsonPath("$.demo.folders[1]").value("kernel"))
                .andExpect(jsonPath("$.demo.maxThreads").value(4));
    }

    @Test
    void searchesTheWholeCorpusOrOneFolderAndNeverSavesHistory() throws Exception {
        String all = start(body("", 2, true));
        awaitFinished(all);
        String stream = events(all);
        assertTrue(stream.contains("\"path\":\"kernel/fork.c\""), stream);
        assertTrue(stream.contains("\"path\":\"mm/slab.c\""), stream);
        assertTrue(stream.contains("\"savedRunId\":null"), stream);
        assertTrue(!stream.contains("secret.txt"), "symbolic links are not followed during the walk");

        String one = start(body("./mm", 1, true));
        awaitFinished(one);
        assertTrue(!events(one).contains("fork.c"));

        mvc.perform(get("/api/history")).andExpect(jsonPath("$", hasSize(0)));
    }

    @Test
    void rejectsEveryPathOutsideTheCorpus() throws Exception {
        for (String root : new String[] {"/", outside.toString(), "..", "kernel/../..", "escape", "escape/", "missing"}) {
            mvc.perform(post("/api/searches").contentType(MediaType.APPLICATION_JSON).content(body(root, 2, false)))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post("/api/searches").contentType(MediaType.APPLICATION_JSON).content(body("/etc", 2, false)))
                .andExpect(jsonPath("$.error", containsString("only searches its bundled files")));
    }

    @Test
    void capsThreadsAndQueryLength() throws Exception {
        mvc.perform(post("/api/searches").contentType(MediaType.APPLICATION_JSON).content(body("", 16, false)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("at most 4 threads")));
        String longQuery = body("", 2, false).replace("\"needle\"", "\"" + "n".repeat(201) + "\"");
        mvc.perform(post("/api/searches").contentType(MediaType.APPLICATION_JSON).content(longQuery))
                .andExpect(status().isBadRequest());
    }

    @Test
    void aRunawayRegexIsStoppedByTheDemoTimeout() throws Exception {
        Files.writeString(corpus.resolve("mm/evil.txt"), "a".repeat(40) + "!\n");
        try {
            String id = start(body("mm", 1, false).replace("\"needle\"", "\"((a+)+)+b\"").replace("\"regex\":false", "\"regex\":true"));
            awaitFinished(id);
            assertEquals(SearchJob.State.CANCELLED, searches.get(id).state());
        } finally {
            Files.delete(corpus.resolve("mm/evil.txt"));
        }
    }

    private String events(String id) throws Exception {
        return mvc.perform(get("/api/searches/" + id + "/events").accept(MediaType.TEXT_EVENT_STREAM))
                .andReturn().getResponse().getContentAsString();
    }

    private String start(String body) throws Exception {
        String response = mvc.perform(post("/api/searches").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return response.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");
    }

    private void awaitFinished(String id) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (searches.get(id).state() == SearchJob.State.RUNNING) {
            if (System.nanoTime() > deadline) throw new AssertionError("Search did not finish in time");
            Thread.sleep(20);
        }
    }

    private static String body(String root, int threads, boolean save) {
        return "{\"root\":\"" + root.replace("\\", "\\\\") + "\",\"query\":\"needle\",\"regex\":false,\"ignoreCase\":false,"
                + "\"extensions\":[],\"excludedDirectories\":[],\"threads\":" + threads + ",\"saveHistory\":" + save + "}";
    }
}
