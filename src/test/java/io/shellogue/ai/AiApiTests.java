package io.shellogue.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.shellogue.auth.AccountService;
import tools.jackson.databind.json.JsonMapper;

/** The assistant's front door: who may ask, what is sent on, what a demo account may spend, and that nothing secret leaks. */
@SpringBootTest
@AutoConfigureMockMvc
class AiApiTests {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
    static FakeProvider provider;
    static final JsonMapper JSON = JsonMapper.builder().build();

    @BeforeAll
    static void start() throws IOException {
        try {
            Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "no usable Docker environment");
        } catch (RuntimeException e) {
            Assumptions.abort("no usable Docker environment: " + e.getMessage());
        }
        POSTGRES.start();
        provider = new FakeProvider();
    }

    @AfterAll
    static void stop() { if (provider != null) provider.close(); }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("shellogue.ai.api-key", () -> "test-key-123");
        r.add("shellogue.ai.base-url", () -> provider.baseUrl());
        r.add("shellogue.ai.model", () -> "test-model");
        r.add("shellogue.ai.timeout", () -> "2s");
        r.add("shellogue.ai.demo-limit", () -> "3");
        r.add("shellogue.ai.requests-per-hour", () -> "1000");
    }

    @Autowired MockMvc mvc;
    @Autowired AccountService accounts;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void reset() { provider.answer = FakeProvider.DEFAULT_ANSWER; provider.stallAfterChunks = -1; provider.seen.clear(); provider.status.set(200); provider.headerDelayMillis = 0; provider.chunkDelayMillis = 0; provider.plainJson = false; provider.emptyStream = false; }

    private MockHttpSession signedIn(boolean demo) throws Exception {
        String name = "ai-" + UUID.randomUUID().toString().substring(0, 8);
        var created = accounts.createUser(name, name + "@example.com", false, demo);
        assertThat(accounts.changeCredentials(name, created.temporaryPassword(), "", "a long assistant passphrase", "a long assistant passphrase")).isNull();
        var result = mvc.perform(post("/login").with(csrf()).param("username", name).param("password", "a long assistant passphrase")).andReturn();
        return (MockHttpSession) result.getRequest().getSession();
    }

    private static String body(String question, boolean shell, List<Map<String, Object>> history) throws Exception {
        return body(question, shell, history, List.of());
    }

    private static String body(String question, boolean shell, List<Map<String, Object>> history, List<Map<String, String>> chat) throws Exception {
        return JSON.writeValueAsString(Map.of("question", question, "shell", shell, "host", "web-1", "history", history, "chat", chat));
    }

    record Event(String name, tools.jackson.databind.JsonNode data) { }

    /** The events of a streamed answer, in order. Comment lines (keep-alives) are skipped. */
    static List<Event> events(String sse) throws Exception {
        List<Event> out = new java.util.ArrayList<>();
        for (String block : sse.split("\n\n")) {
            String name = null, data = null;
            for (String line : block.split("\n")) {
                if (line.startsWith("event: ")) name = line.substring(7);
                else if (line.startsWith("data: ")) data = line.substring(6);
            }
            if (name != null && data != null) out.add(new Event(name, JSON.readTree(data)));
        }
        return out;
    }

    private String stream(MockHttpSession me, String body) throws Exception {
        return mvc.perform(post("/api/ai").session(me).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(content().contentTypeCompatibleWith("text/event-stream"))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    /** The final event, which must be a {@code done}. */
    private tools.jackson.databind.JsonNode done(MockHttpSession me, String body) throws Exception {
        List<Event> ev = events(stream(me, body));
        assertThat(ev.get(ev.size() - 1).name()).as(ev.toString()).isEqualTo("done");
        return ev.get(ev.size() - 1).data();
    }

    private static final List<Map<String, Object>> HISTORY = List.of(
            Map.of("command", "df -h", "output", "/dev/sda1 50G 49G 1G 98% /\nDB_PASSWORD=hunter2", "exit", 0),
            Map.of("command", "du -sh /var/*", "output", "45G /var/lib", "exit", 0));

    @Test
    void youHaveToBeSignedInAndPresentTheCsrfToken() throws Exception {
        mvc.perform(post("/api/ai").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body("why", false, List.of()))).andExpect(status().is3xxRedirection());
        MockHttpSession me = signedIn(false);
        mvc.perform(post("/api/ai").session(me).contentType(MediaType.APPLICATION_JSON).content(body("why", false, List.of()))).andExpect(status().isForbidden());
        mvc.perform(get("/api/ai")).andExpect(status().is3xxRedirection());
        assertThat(provider.seen).isEmpty();
    }

    @Test
    void statusSaysItIsAvailableAndWhereQuestionsGoButNeverTheKey() throws Exception {
        MockHttpSession me = signedIn(false);
        String json = mvc.perform(get("/api/ai").session(me)).andExpect(status().isOk())
                .andExpect(jsonPath("$.available").value(true)).andExpect(jsonPath("$.model").value("test-model"))
                .andExpect(jsonPath("$.endpoint").value("127.0.0.1:" + provider.server.getAddress().getPort()))
                .andExpect(jsonPath("$.remaining").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(json).doesNotContain("test-key-123");
    }

    @Test
    void aQuestionWithContextSendsTheRedactedCommandsAndGetsADocumentAndCommandsBack() throws Exception {
        MockHttpSession me = signedIn(false);
        String raw = stream(me, body("why is the disk full?", true, HISTORY));
        assertThat(raw).doesNotContain("test-key-123");
        List<Event> ev = events(raw);
        assertThat(ev.get(0).name()).isEqualTo("start");
        assertThat(ev.get(0).data().at("/sent/shell").asBoolean()).isTrue();
        assertThat(ev.stream().filter(e -> e.name().equals("delta")).count()).as("the answer arrives in pieces").isGreaterThan(1);
        var done = ev.get(ev.size() - 1);
        assertThat(done.name()).isEqualTo("done");
        assertThat(done.data().at("/dataset/kind").asString()).isEqualTo("document");
        assertThat(done.data().at("/commands/0").asString()).isEqualTo("df -h /var");
        assertThat(done.data().at("/sent/commands").asInt()).isEqualTo(2);
        assertThat(done.data().at("/sent/exchanges").asInt()).isZero();
        assertThat(done.data().at("/provider/model").asString()).isEqualTo("test-model");
        String joined = ev.stream().filter(e -> e.name().equals("delta")).map(e -> e.data().get("text").asString()).collect(java.util.stream.Collectors.joining());
        assertThat(joined).as("the pieces add up to the whole answer").isEqualTo(done.data().get("text").asString());
        assertThat(provider.seen).hasSize(1);
        FakeProvider.Seen s = provider.seen.get(0);
        assertThat(s.authorization()).isEqualTo("Bearer test-key-123");
        assertThat(s.body()).contains("df -h", "du -sh /var/*", "why is the disk full?", "[redacted]", "&lt;context".replace("&lt;", "<"))
                .doesNotContain("hunter2");
    }

    @Test
    void withoutContextOnlyTheQuestionIsSent() throws Exception {
        MockHttpSession me = signedIn(false);
        var done = done(me, body("what does chmod 755 mean?", false, HISTORY));
        assertThat(done.at("/sent/shell").asBoolean()).isFalse();
        assertThat(done.at("/sent/commands").asInt()).isZero();
        String sent = provider.seen.get(0).body();
        assertThat(sent).contains("what does chmod 755 mean?").doesNotContain("df -h", "du -sh", "hunter2", "<context host", "web-1");
    }

    @Test
    void earlierExchangesGoAsRealTurnsInBothModesAndAreRedactedOnTheWire() throws Exception {
        MockHttpSession me = signedIn(false);
        List<Map<String, String>> chat = List.of(
                Map.of("question", "what is df?", "answer", "df reports free space"),
                Map.of("question", "my DB_PASSWORD=hunter2 fails", "answer", "check the file"));
        for (boolean shell : new boolean[] {false, true}) {
            provider.seen.clear();
            var done = done(me, body("and /home?", shell, HISTORY, chat));
            assertThat(done.at("/sent/exchanges").asInt()).isEqualTo(2);
            assertThat(done.at("/sent/shell").asBoolean()).isEqualTo(shell);
            var messages = JSON.readTree(provider.seen.get(0).body()).get("messages");
            assertThat(messages.size()).isEqualTo(6); // system, two earlier exchanges, the new question
            assertThat(messages.get(1).get("role").asString()).isEqualTo("user");
            assertThat(messages.get(2).get("role").asString()).isEqualTo("assistant");
            assertThat(messages.get(2).get("content").asString()).isEqualTo("df reports free space");
            assertThat(provider.seen.get(0).body()).doesNotContain("hunter2");
            assertThat(provider.seen.get(0).body().contains("df -h")).as("shell commands only go in the full mode").isEqualTo(shell);
        }
    }

    @Test
    void aBlankOrOversizedQuestionIsRefusedBeforeTheProviderIsCalled() throws Exception {
        MockHttpSession me = signedIn(false);
        mvc.perform(post("/api/ai").session(me).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body("   ", false, List.of()))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/ai").session(me).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body("x".repeat(2001), false, List.of()))).andExpect(status().isBadRequest());
        assertThat(provider.seen).isEmpty();
    }

    @Test
    void aProviderFailureIsFriendlyAndLeaksNothing() throws Exception {
        MockHttpSession me = signedIn(false);
        provider.status.set(401);
        String raw = stream(me, body("hi", false, List.of()));
        List<Event> ev = events(raw);
        assertThat(ev.get(ev.size() - 1).name()).isEqualTo("error");
        assertThat(ev.get(ev.size() - 1).data().get("message").asString()).contains("refused the server's key");
        assertThat(raw).doesNotContain("test-key-123", "leaky", "sk-");
    }

    @Test
    void aDemoAccountHasAFixedNumberOfQuestionsAndAFailedOneIsNotCounted() throws Exception {
        MockHttpSession me = signedIn(true);
        mvc.perform(get("/api/ai").session(me)).andExpect(jsonPath("$.demoLimit").value(3)).andExpect(jsonPath("$.remaining").value(3));
        provider.status.set(500); // a question that fails is refunded
        assertThat(events(stream(me, body("one", false, List.of()))).get(1).name()).isEqualTo("error");
        mvc.perform(get("/api/ai").session(me)).andExpect(jsonPath("$.remaining").value(3));
        provider.status.set(200);
        for (int left = 2; left >= 0; left--) {
            assertThat(done(me, body("q", false, List.of())).get("remaining").asInt()).isEqualTo(left);
        }
        int calls = provider.seen.size();
        mvc.perform(post("/api/ai").session(me).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body("one too many", false, List.of())))
                .andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.kind").value("limit"))
                .andExpect(jsonPath("$.message").value("This demo account has used its 3 AI questions."));
        assertThat(provider.seen).as("the provider is not called once the allowance is gone").hasSize(calls);
    }

    @Test
    void theAllowanceBelongsToTheAccountSoAnotherDemoAccountIsUnaffected() throws Exception {
        MockHttpSession a = signedIn(true);
        MockHttpSession b = signedIn(true);
        for (int i = 0; i < 3; i++) done(a, body("q", false, List.of()));
        mvc.perform(post("/api/ai").session(a).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body("q", false, List.of()))).andExpect(status().isTooManyRequests());
        done(b, body("q", false, List.of()));
    }

    @Test
    void theAuditRecordsThatAQuestionWasAskedAndNeverWhatItSaid() throws Exception {
        MockHttpSession me = signedIn(false);
        done(me, body("my secret question text", true, HISTORY));
        List<String> rows = jdbc.queryForList("select detail from audit_event where action = 'ai.ask'", String.class);
        assertThat(rows).isNotEmpty();
        assertThat(String.join("\n", rows)).contains("shell 2 commands", "chat 0 earlier").doesNotContain("secret question", "df -h", "hunter2");
    }

    @Test
    void aStalledServiceEndsAsAnErrorEventAfterWhatHadArrivedNotAHungConnection() throws Exception {
        MockHttpSession me = signedIn(false);
        provider.answer = "x".repeat(70);
        provider.stallAfterChunks = 3;
        provider.stallMillis = 8000;
        long started = System.nanoTime();
        List<Event> ev;
        try {
            ev = events(stream(me, body("hi", false, List.of())));
        } finally {
            provider.stallAfterChunks = -1;
        }
        assertThat(ev.get(ev.size() - 1).name()).isEqualTo("error");
        assertThat(ev.get(ev.size() - 1).data().get("kind").asString()).isEqualTo("timeout");
        assertThat(ev.stream().filter(e -> e.name().equals("delta")).count()).isEqualTo(3);
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(7));
    }

    @Test
    void aServiceThatNeverStartsAnsweringEndsAsAnErrorEvent() throws Exception {
        MockHttpSession me = signedIn(false);
        provider.headerDelayMillis = 4000;
        mvc.perform(post("/api/ai").session(me).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body("hi", false, List.of())))
                .andExpect(status().isOk()).andExpect(result -> {
                    List<Event> ev = events(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
                    assertThat(ev.get(ev.size() - 1).name()).isEqualTo("error");
                });
    }
}
