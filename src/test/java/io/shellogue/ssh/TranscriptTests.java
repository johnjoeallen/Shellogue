package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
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

import com.jayway.jsonpath.JsonPath;

import io.shellogue.auth.AccountService;

/**
 * The saved history of a chat: what is kept, what is left out (secrets, demo accounts), how much, who may read or delete
 * it, and that it goes with the chat. Nothing here connects to a host.
 */
@SpringBootTest
@AutoConfigureMockMvc
class TranscriptTests {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    @BeforeAll
    static void start() {
        try {
            Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "no usable Docker environment");
        } catch (RuntimeException e) {
            Assumptions.abort("no usable Docker environment: " + e.getMessage());
        }
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired MockMvc mvc;
    @Autowired AccountService accounts;
    @Autowired HostService hosts;
    @Autowired JdbcTemplate jdbc;
    @Autowired Transcript transcript;

    private record Who(String name, UUID id, MockHttpSession session) { }

    private Who signedIn(boolean demo) throws Exception {
        String name = "tr-" + UUID.randomUUID().toString().substring(0, 8);
        var created = accounts.createUser(name, name + "@example.com", false, demo);
        assertThat(accounts.changeCredentials(name, created.temporaryPassword(), "", "a long history passphrase", "a long history passphrase")).isNull();
        var result = mvc.perform(post("/login").with(csrf()).param("username", name).param("password", "a long history passphrase")).andReturn();
        return new Who(name, created.user().id(), (MockHttpSession) result.getRequest().getSession());
    }

    private Host host() {
        Host h = hosts.add("tr-" + UUID.randomUUID().toString().substring(0, 8), "tr-host.example", 22, null, "ssh-ed25519 AAAA", "SHA256:x");
        hosts.addAccount(h.id(), "tester");
        return h;
    }

    /** A chat for the user, made through the API (so the user needs a grant) unless the account is a demo one. */
    private UUID chat(Who who, Host h, boolean viaApi) throws Exception {
        if (!viaApi) {
            UUID id = UUID.randomUUID();
            jdbc.update("insert into conversation (id, user_id, host_id, account, title) values (?,?,?,?,?)", id, who.id(), h.id(), "tester", "Chat 1");
            return id;
        }
        hosts.grant(h.id(), who.id(), "tester");
        var r = mvc.perform(post("/api/conversations").session(who.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"host\":\"" + h.name() + "\",\"account\":\"tester\"}")).andExpect(status().isOk()).andReturn();
        return UUID.fromString(JsonPath.read(r.getResponse().getContentAsString(), "$.id"));
    }

    @Test
    void aFinishedCommandComesBackWithItsOutputAndExitStatus() throws Exception {
        var me = signedIn(false);
        UUID c = chat(me, host(), true);
        transcript.recordCommand(c, "df -h", "Filesystem Size Used\n/dev/sda1 20G 5G\n", 0, "/home/tester", 12);
        transcript.recordCommand(c, "false", "", 1, "/home/tester", 3);
        mvc.perform(get("/api/conversations/" + c + "/transcript").session(me.session()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.entries.length()").value(2))
                .andExpect(jsonPath("$.entries[0].cmd").value("df -h"))
                .andExpect(jsonPath("$.entries[0].raw").value("Filesystem Size Used\n/dev/sda1 20G 5G\n"))
                .andExpect(jsonPath("$.entries[0].exit").value(0))
                .andExpect(jsonPath("$.entries[1].exit").value(1));
    }

    @Test
    void secretsAreRemovedBeforeAnythingIsStored() throws Exception {
        var me = signedIn(false);
        UUID c = chat(me, host(), true);
        transcript.recordCommand(c, "export API_TOKEN=abcd1234secretvalue", "password=hunter2hunter2\nok\n", 0, "/", 1);
        String stored = jdbc.queryForObject("select command || '|' || output from chat_entry where conversation_id = ?", String.class, c);
        assertThat(stored).doesNotContain("abcd1234secretvalue").doesNotContain("hunter2hunter2").contains("[redacted]").contains("ok");
    }

    @Test
    void aDemoAccountsChatIsNeverStored() throws Exception {
        var demo = signedIn(true);
        UUID c = chat(demo, host(), false);
        transcript.recordCommand(c, "ls", "a b c\n", 0, "/", 1);
        transcript.recordAi(demo.name(), c, "why?", "because", List.of("ls"));
        assertThat(jdbc.queryForObject("select count(*) from chat_entry where conversation_id = ?", Integer.class, c)).isZero();
    }

    @Test
    void outputPastTheLimitKeepsTheEndAndSaysSo() throws Exception {
        var me = signedIn(false);
        UUID c = chat(me, host(), true);
        transcript.recordCommand(c, "cat big", "line\n".repeat(30_000) + "THE END\n", 0, "/", 1);
        var e = transcript.entries(c).get(0);
        assertThat(e.truncated()).isTrue();
        assertThat(e.output().getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isLessThanOrEqualTo(Transcript.OUTPUT_LIMIT);
        assertThat(e.output()).endsWith("THE END\n");
    }

    @Test
    void aChatKeepsOnlyWhatFitsItsBudgetAndTheOldestGoFirst() throws Exception {
        var me = signedIn(false);
        UUID c = chat(me, host(), true);
        String chunk = "x".repeat(60_000);
        for (int i = 0; i < 50; i++) transcript.recordCommand(c, "cmd-" + i, chunk, 0, "/", 1);
        var all = transcript.entries(c);
        long total = all.stream().mapToLong(e -> e.output().length() + e.command().length()).sum();
        assertThat(total).isLessThanOrEqualTo(Transcript.CHAT_LIMIT);
        assertThat(all.get(all.size() - 1).command()).isEqualTo("cmd-49");
        assertThat(all.get(0).command()).isNotEqualTo("cmd-0");
    }

    @Test
    void anAiExchangeIsKeptOnlyForTheChatsOwner() throws Exception {
        var me = signedIn(false);
        var other = signedIn(false);
        UUID c = chat(me, host(), true);
        transcript.recordAi(other.name(), c, "not mine", "no", List.of());
        transcript.recordAi(me.name(), c, "how do I clean a rust project", "Run this:\n```sh\ncargo clean\n```", List.of("cargo clean"));
        mvc.perform(get("/api/conversations/" + c + "/transcript").session(me.session()))
                .andExpect(jsonPath("$.entries.length()").value(1))
                .andExpect(jsonPath("$.entries[0].kind").value("ai"))
                .andExpect(jsonPath("$.entries[0].question").value("how do I clean a rust project"))
                .andExpect(jsonPath("$.entries[0].commands[0]").value("cargo clean"));
    }

    @Test
    void onlyTheOwnerCanReadOrDeleteIt() throws Exception {
        var me = signedIn(false);
        var other = signedIn(false);
        UUID c = chat(me, host(), true);
        transcript.recordCommand(c, "ls", "a\n", 0, "/", 1);
        mvc.perform(get("/api/conversations/" + c + "/transcript").session(other.session())).andExpect(status().isNotFound());
        mvc.perform(delete("/api/conversations/" + c + "/transcript").session(other.session()).with(csrf())).andExpect(status().isNotFound());
        mvc.perform(delete("/api/conversations/" + c + "/transcript").session(me.session())).andExpect(status().isForbidden()); // no CSRF token
        assertThat(transcript.entries(c)).hasSize(1);
        mvc.perform(delete("/api/conversations/" + c + "/transcript").session(me.session()).with(csrf())).andExpect(status().isNoContent());
        assertThat(transcript.entries(c)).isEmpty();
    }

    @Test
    void closingAChatDeletesItsHistory() throws Exception {
        var me = signedIn(false);
        Host h = host();
        UUID first = chat(me, h, true);
        UUID second = chat(me, h, true);
        transcript.recordCommand(second, "ls", "a\n", 0, "/", 1);
        mvc.perform(delete("/api/conversations/" + second).session(me.session()).with(csrf())).andExpect(status().isNoContent());
        assertThat(jdbc.queryForObject("select count(*) from chat_entry where conversation_id = ?", Integer.class, second)).isZero();
        assertThat(first).isNotNull();
    }

    @Test
    void entriesPastTheRetentionPeriodAreSwept() throws Exception {
        var me = signedIn(false);
        UUID c = chat(me, host(), true);
        transcript.recordCommand(c, "old", "a\n", 0, "/", 1);
        transcript.recordCommand(c, "new", "b\n", 0, "/", 1);
        jdbc.update("update chat_entry set created_at = now() - interval '31 days' where conversation_id = ? and command = 'old'", c);
        transcript.sweep();
        assertThat(transcript.entries(c)).extracting(Transcript.Entry::command).containsExactly("new");
    }
}
