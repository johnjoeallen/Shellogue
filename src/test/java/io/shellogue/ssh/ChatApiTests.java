package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import io.shellogue.auth.AccountService;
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

/**
 * Chats on a host account: opening several, naming and renaming them, closing them, and what a user may never do to
 * somebody else's. None of it needs a connection to a host, so no SSH server is started.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ChatApiTests {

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
        r.add("shellogue.chats.max-per-host-account", () -> "4"); // small, so the cap needs few requests
    }

    @Autowired MockMvc mvc;
    @Autowired AccountService accounts;
    @Autowired HostService hosts;
    @Autowired JdbcTemplate jdbc;

    private record Who(String name, UUID id, MockHttpSession session) { }

    private Who signedIn() throws Exception {
        String name = "chat-" + UUID.randomUUID().toString().substring(0, 8);
        var created = accounts.createUser(name, name + "@example.com", false);
        assertThat(accounts.changeCredentials(name, created.temporaryPassword(), "", "a long chat passphrase", "a long chat passphrase")).isNull();
        var result = mvc.perform(post("/login").with(csrf()).param("username", name).param("password", "a long chat passphrase")).andReturn();
        assertThat(result.getResponse().getRedirectedUrl()).isNotEqualTo("/login?error");
        return new Who(name, created.user().id(), (MockHttpSession) result.getRequest().getSession());
    }

    /** A host the user may use as "tester". Nothing here ever connects to it. */
    private String hostFor(Who who) {
        String name = "chat-" + UUID.randomUUID().toString().substring(0, 8);
        Host h = hosts.add(name, "chat-host.example", 22, null, "ssh-ed25519 AAAA", "SHA256:x");
        hosts.addAccount(h.id(), "tester");
        hosts.grant(h.id(), who.id(), "tester");
        return name;
    }

    private String create(Who who, String host, String title) throws Exception {
        String body = title == null ? "{\"host\":\"" + host + "\",\"account\":\"tester\"}"
                : "{\"host\":\"" + host + "\",\"account\":\"tester\",\"title\":" + new tools.jackson.databind.ObjectMapper().writeValueAsString(title) + "}";
        var r = mvc.perform(post("/api/conversations").session(who.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn();
        return JsonPath.read(r.getResponse().getContentAsString(), "$.id");
    }

    private static String json(String field, String value) throws Exception {
        return "{\"" + field + "\":" + new tools.jackson.databind.ObjectMapper().writeValueAsString(value) + "}";
    }

    @Test
    void youHaveToBeSignedInAndPresentTheCsrfToken() throws Exception {
        mvc.perform(patch("/api/conversations/" + UUID.randomUUID()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json("title", "x")))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login"));
        mvc.perform(delete("/api/conversations/" + UUID.randomUUID()).with(csrf())).andExpect(status().is3xxRedirection());
        var me = signedIn();
        String host = hostFor(me);
        mvc.perform(post("/api/conversations").session(me.session()).contentType(MediaType.APPLICATION_JSON).content("{\"host\":\"" + host + "\",\"account\":\"tester\"}"))
                .andExpect(status().isForbidden());
        String id = create(me, host, null);
        mvc.perform(patch("/api/conversations/" + id).session(me.session()).contentType(MediaType.APPLICATION_JSON).content(json("title", "x"))).andExpect(status().isForbidden());
        mvc.perform(delete("/api/conversations/" + id).session(me.session())).andExpect(status().isForbidden());
    }

    @Test
    void severalChatsOnOneHostAccountGetNumberedNamesAndTheLowestFreeNumberIsReused() throws Exception {
        var me = signedIn();
        String host = hostFor(me);
        String one = create(me, host, null);
        String two = create(me, host, null);
        mvc.perform(get("/api/conversations").session(me.session())).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id=='" + one + "')].title").value("Chat 1"))
                .andExpect(jsonPath("$[?(@.id=='" + two + "')].title").value("Chat 2"));
        mvc.perform(delete("/api/conversations/" + one).session(me.session()).with(csrf())).andExpect(status().isNoContent());
        String again = create(me, host, "   "); // a blank name is the same as none
        mvc.perform(get("/api/conversations").session(me.session()))
                .andExpect(jsonPath("$[?(@.id=='" + again + "')].title").value("Chat 1"));
    }

    @Test
    void aChatCanBeNamedAtOnceAndRenamedLaterButOnlyToOneLineOfPlainTextOfAtMost80Characters() throws Exception {
        var me = signedIn();
        String host = hostFor(me);
        String id = create(me, host, "  Build logs  ");
        mvc.perform(get("/api/conversations").session(me.session())).andExpect(jsonPath("$[?(@.id=='" + id + "')].title").value("Build logs"));

        mvc.perform(patch("/api/conversations/" + id).session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json("title", "<b>Deploys</b> & more")))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/conversations").session(me.session()))
                .andExpect(jsonPath("$[?(@.id=='" + id + "')].title").value("<b>Deploys</b> & more")); // stored as typed; the page shows it as text

        for (String bad : new String[] {"", "   ", "x".repeat(81), "two\nlines", "bell\u0007"}) {
            mvc.perform(patch("/api/conversations/" + id).session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json("title", bad)))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(patch("/api/conversations/" + id).session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json("title", "x".repeat(80))))
                .andExpect(status().isNoContent());
        mvc.perform(post("/api/conversations").session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"host\":\"" + host + "\",\"account\":\"tester\",\"title\":\"" + "y".repeat(81) + "\"}")).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForList("select action, detail from audit_event where actor = ? and action = 'chat.rename'", me.name())).hasSize(2);
    }

    @Test
    void theNumberOfChatsOnAHostAccountIsCappedAndClosingOneMakesRoom() throws Exception {
        var me = signedIn(); // the test setting is 4 (the default is 6)
        String host = hostFor(me);
        var ids = new java.util.ArrayList<String>();
        for (int i = 0; i < 4; i++) ids.add(create(me, host, null));
        mvc.perform(post("/api/conversations").session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"host\":\"" + host + "\",\"account\":\"tester\"}")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("already 4 chats")));
        mvc.perform(delete("/api/conversations/" + ids.get(0)).session(me.session()).with(csrf())).andExpect(status().isNoContent());
        create(me, host, null);
    }

    @Test
    void theLastChatOnAHostAccountCannotBeClosed() throws Exception {
        var me = signedIn();
        String host = hostFor(me);
        String only = create(me, host, null);
        mvc.perform(delete("/api/conversations/" + only).session(me.session()).with(csrf())).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("last chat")));
        String other = create(me, host, null);
        mvc.perform(delete("/api/conversations/" + only).session(me.session()).with(csrf())).andExpect(status().isNoContent());
        mvc.perform(delete("/api/conversations/" + other).session(me.session()).with(csrf())).andExpect(status().isConflict());
        assertThat(jdbc.queryForList("select detail from audit_event where actor = ? and action = 'chat.close'", me.name())).hasSize(1);
    }

    @Test
    void anotherUsersChatCannotBeRenamedClosedOrSeen() throws Exception {
        var owner = signedIn();
        var intruder = signedIn();
        String host = hostFor(owner);
        String mine = create(owner, host, "Private");
        create(owner, host, null);
        mvc.perform(patch("/api/conversations/" + mine).session(intruder.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json("title", "mine now")))
                .andExpect(status().isNotFound());
        mvc.perform(delete("/api/conversations/" + mine).session(intruder.session()).with(csrf())).andExpect(status().isNotFound());
        mvc.perform(get("/api/conversations").session(intruder.session())).andExpect(jsonPath("$[?(@.id=='" + mine + "')]").isEmpty());
        mvc.perform(get("/api/conversations").session(owner.session())).andExpect(jsonPath("$[?(@.id=='" + mine + "')].title").value("Private"));
        for (String junk : new String[] {"not-a-uuid", UUID.randomUUID().toString()}) {
            mvc.perform(patch("/api/conversations/" + junk).session(owner.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(json("title", "x"))).andExpect(status().isNotFound());
            mvc.perform(delete("/api/conversations/" + junk).session(owner.session()).with(csrf())).andExpect(status().isNotFound());
        }
    }

    @Test
    void aChatCanOnlyBeOpenedOnAHostAndAccountTheUserWasGranted() throws Exception {
        var me = signedIn();
        var other = signedIn();
        String theirs = hostFor(other);
        mvc.perform(post("/api/conversations").session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"host\":\"" + theirs + "\",\"account\":\"tester\"}")).andExpect(status().isForbidden());
        String mine = hostFor(me);
        mvc.perform(post("/api/conversations").session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"host\":\"" + mine + "\",\"account\":\"deploy\"}")).andExpect(status().isForbidden());
    }

    @Test
    void chatsStoredUnderTheOldDefaultNameAreNumberedInTheOrderTheyWereOpenedAndChosenNamesAreKept() throws Exception {
        var me = signedIn();
        String host = hostFor(me);
        UUID hostId = jdbc.queryForObject("select id from host where name = ?", UUID.class, host);
        String[][] rows = {{"New conversation on " + host, "2026-01-01T10:00:00Z"}, {"My own name", "2026-01-01T11:00:00Z"}, {"New conversation on " + host, "2026-01-01T12:00:00Z"}};
        for (String[] r : rows) {
            jdbc.update("insert into conversation (id, user_id, host_id, account, title, created_at) values (?, ?, ?, 'tester', ?, ?::timestamptz)",
                    UUID.randomUUID(), me.id(), hostId, r[0], r[1]);
        }
        String sql = new String(new org.springframework.core.io.ClassPathResource("db/migration/V10__chat_default_names.sql").getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        jdbc.execute(sql);
        assertThat(jdbc.queryForList("select title from conversation where user_id = ? order by created_at", String.class, me.id()))
                .containsExactly("Chat 1", "My own name", "Chat 3"); // numbered by position, so a name already taken is not reused
    }
}
