package search.web;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
class SearchWebApiTest {
    @TempDir static Path dataDir;
    @TempDir Path root;

    @Autowired MockMvc mvc;
    @Autowired SearchJobService searches;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("search.database", () -> dataDir.resolve("web-test.db").toString());
    }

    @BeforeEach
    void files() throws Exception {
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/A.java"), "class A { // TODO\n}\n// TODO again TODO\n");
        Files.writeString(root.resolve("B.txt"), "nothing here\n");
    }

    @Test
    void streamsMatchesAndSummaryThenSavesHistory() throws Exception {
        String id = start(body("TODO", false, true));
        awaitFinished(id);

        MvcResult events = mvc.perform(get("/api/searches/" + id + "/events").accept(MediaType.TEXT_EVENT_STREAM))
                .andReturn();
        String stream = events.getResponse().getContentAsString();
        assertTrue(stream.contains("event:match"), stream);
        assertTrue(stream.contains("\"path\":\"src/A.java\""), stream);
        assertTrue(stream.contains("\"occurrences\":3"), stream);
        assertTrue(stream.contains("event:done"), stream);
        assertTrue(stream.contains("\"state\":\"COMPLETED\""), stream);
        assertTrue(stream.indexOf("event:match") < stream.indexOf("event:done"), "matches come before the summary");

        mvc.perform(get("/api/history"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].query").value("TODO"))
                .andExpect(jsonPath("$[0].filesMatched").value(1));
        long runId = Long.parseLong(mvc.perform(get("/api/history")).andReturn().getResponse()
                .getContentAsString().replaceAll("^\\[\\{\"id\":(\\d+).*", "$1"));
        mvc.perform(get("/api/history/" + runId + "/matches"))
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].path").value("src/A.java"))
                .andExpect(jsonPath("$[0].lines", hasSize(2)));
    }

    @Test
    void stopCancelsARunningSearchAndKeepsItOutOfHistory() throws Exception {
        for (int i = 0; i < 2_000; i++) Files.writeString(root.resolve("f" + i + ".txt"), "needle\n".repeat(200));
        String id = start(body("needle-cancel-check", false, true).replace("\"threads\":2", "\"threads\":1"));
        mvc.perform(delete("/api/searches/" + id)).andExpect(status().isAccepted());
        awaitFinished(id);

        assertEquals(SearchJob.State.CANCELLED, searches.get(id).state());
        mvc.perform(get("/api/history"))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("needle-cancel-check"))));
    }

    @Test
    void rejectsBadInputWithReadableErrors() throws Exception {
        mvc.perform(post("/api/searches").contentType(MediaType.APPLICATION_JSON).content(body("x*", true, false)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("must not match empty text")));
        mvc.perform(post("/api/searches").contentType(MediaType.APPLICATION_JSON).content(body("(", true, false)))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/searches").contentType(MediaType.APPLICATION_JSON)
                        .content(body("TODO", false, false).replace(json(root.toString()), json(root.resolve("missing").toString()))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error", containsString("Not a directory")));
        mvc.perform(post("/api/searches").contentType(MediaType.APPLICATION_JSON).content(body("", false, false)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Enter text to search for."));
        mvc.perform(delete("/api/searches/does-not-exist")).andExpect(status().isNotFound());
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

    private String body(String query, boolean regex, boolean save) {
        return "{\"root\":" + json(root.toString()) + ",\"query\":" + json(query) + ",\"regex\":" + regex
                + ",\"ignoreCase\":false,\"extensions\":[\"java\",\"txt\"],\"excludedDirectories\":[\"target\"]"
                + ",\"threads\":2,\"saveHistory\":" + save + "}";
    }

    private static String json(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
}
