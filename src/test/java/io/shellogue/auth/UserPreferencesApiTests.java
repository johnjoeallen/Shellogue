package io.shellogue.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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

/** A user's own switches (visualisation, AI on, AI context): theirs only, known names and true/false only, protected, and audited. */
@SpringBootTest
@AutoConfigureMockMvc
class UserPreferencesApiTests {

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
    static void datasource(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired MockMvc mvc;
    @Autowired AccountService accounts;
    @Autowired JdbcTemplate jdbc;

    private record Who(String name, MockHttpSession session) { }

    private Who signedIn() throws Exception {
        String name = "pref-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        var created = accounts.createUser(name, name + "@example.com", false);
        assertThat(accounts.changeCredentials(name, created.temporaryPassword(), "", "a long preference passphrase", "a long preference passphrase")).isNull();
        var result = mvc.perform(post("/login").with(csrf()).param("username", name).param("password", "a long preference passphrase")).andReturn();
        assertThat(result.getResponse().getRedirectedUrl()).isNotEqualTo("/login?error");
        return new Who(name, (MockHttpSession) result.getRequest().getSession());
    }

    @Test
    void youHaveToBeSignedInAndPresentTheCsrfToken() throws Exception {
        mvc.perform(get("/api/preferences")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login"));
        mvc.perform(put("/api/preferences").with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"visual\":true}"))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login"));
        var me = signedIn();
        mvc.perform(put("/api/preferences").session(me.session()).contentType(MediaType.APPLICATION_JSON).content("{\"visual\":true}")).andExpect(status().isForbidden());
    }

    @Test
    void aSwitchIsRememberedAndOnlyTheOnesYouChangeMove() throws Exception {
        var me = signedIn();
        mvc.perform(get("/api/preferences").session(me.session())).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mvc.perform(put("/api/preferences").session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"visual\":true}")).andExpect(status().isNoContent());
        mvc.perform(get("/api/preferences").session(me.session())).andExpect(jsonPath("$.visual").value(true)).andExpect(jsonPath("$.aiOn").doesNotExist()).andExpect(jsonPath("$.aiShell").doesNotExist());
        mvc.perform(put("/api/preferences").session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"aiOn\":false,\"aiShell\":true}")).andExpect(status().isNoContent());
        mvc.perform(put("/api/preferences").session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"visual\":false}")).andExpect(status().isNoContent());
        mvc.perform(get("/api/preferences").session(me.session()))
                .andExpect(jsonPath("$.visual").value(false)).andExpect(jsonPath("$.aiOn").value(false)).andExpect(jsonPath("$.aiShell").value(true));
        assertThat(jdbc.queryForObject("select count(*) from user_preference p join app_user u on u.id = p.user_id where u.username = ?", Integer.class, me.name())).as("one row per user").isEqualTo(1);
    }

    @Test
    void oneUsersSwitchesNeverShowUpForAnother() throws Exception {
        var a = signedIn();
        var b = signedIn();
        mvc.perform(put("/api/preferences").session(a.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"visual\":true,\"aiOn\":false}")).andExpect(status().isNoContent());
        mvc.perform(get("/api/preferences").session(b.session())).andExpect(jsonPath("$").isEmpty());
        mvc.perform(get("/api/preferences").session(a.session())).andExpect(jsonPath("$.visual").value(true));
    }

    @Test
    void onlyTheThreeKnownNamesAndTrueOrFalseAreAccepted() throws Exception {
        var me = signedIn();
        for (String body : new String[] {"{}", "[]", "{\"visual\":\"yes\"}", "{\"visual\":1}", "{\"visual\":null}", "{\"admin\":true}", "{\"visual\":true,\"admin\":true}",
                "{\"ai_on\":true}", "{\"visual\":true,\"updated_at\":true}"}) {
            assertThat(mvc.perform(put("/api/preferences").session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse().getStatus())
                    .as(body).isIn(400);
        }
        mvc.perform(get("/api/preferences").session(me.session())).andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void changesAreWrittenToTheAuditLog() throws Exception {
        var me = signedIn();
        mvc.perform(put("/api/preferences").session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"aiOn\":false}")).andExpect(status().isNoContent());
        assertThat(jdbc.queryForList("select action, target, detail from audit_event where actor = ? order by seq", me.name()).stream().map(r -> r.get("action") + ":" + r.get("target") + ":" + r.get("detail")).toList())
                .contains("preference.set:user:aiOn=false");
    }
}
