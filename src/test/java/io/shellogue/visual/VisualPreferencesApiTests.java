package io.shellogue.visual;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.shellogue.auth.AccountService;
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

/** A user's remembered Table/Chart choice: their own only, validated, protected, and audited. */
@SpringBootTest
@AutoConfigureMockMvc
class VisualPreferencesApiTests {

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

    private static final String TABLE = "{\"view\":\"table\"}";

    @Test
    void youHaveToBeSignedInAndPresentTheCsrfToken() throws Exception {
        mvc.perform(get("/api/preferences/visual")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login"));
        mvc.perform(put("/api/preferences/visual/df").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(TABLE))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login"));
        var me = signedIn();
        mvc.perform(put("/api/preferences/visual/df").session(me.session()).contentType(MediaType.APPLICATION_JSON).content(TABLE)).andExpect(status().isForbidden());
        mvc.perform(delete("/api/preferences/visual").session(me.session())).andExpect(status().isForbidden());
    }

    @Test
    void aChoiceIsKeptPerRecipeChangedAndForgotten() throws Exception {
        var me = signedIn();
        mvc.perform(get("/api/preferences/visual").session(me.session())).andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mvc.perform(put("/api/preferences/visual/df").session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(TABLE)).andExpect(status().isNoContent());
        mvc.perform(put("/api/preferences/visual/ps").session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"view\":\"chart\"}")).andExpect(status().isNoContent());
        mvc.perform(put("/api/preferences/visual/df").session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"view\":\"chart\"}")).andExpect(status().isNoContent());
        mvc.perform(get("/api/preferences/visual").session(me.session()))
                .andExpect(jsonPath("$.df").value("chart")).andExpect(jsonPath("$.ps").value("chart"));
        assertThat(jdbc.queryForObject("select count(*) from visual_preference p join app_user u on u.id = p.user_id where u.username = ?", Integer.class, me.name())).isEqualTo(2);
        mvc.perform(delete("/api/preferences/visual").session(me.session()).with(csrf())).andExpect(status().isNoContent());
        mvc.perform(get("/api/preferences/visual").session(me.session())).andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void oneUsersChoiceNeverShowsUpForAnotherAndClearingOnlyTouchesYours() throws Exception {
        var a = signedIn();
        var b = signedIn();
        mvc.perform(put("/api/preferences/visual/df").session(a.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(TABLE)).andExpect(status().isNoContent());
        mvc.perform(get("/api/preferences/visual").session(b.session())).andExpect(jsonPath("$").isEmpty());
        mvc.perform(delete("/api/preferences/visual").session(b.session()).with(csrf())).andExpect(status().isNoContent());
        mvc.perform(get("/api/preferences/visual").session(a.session())).andExpect(jsonPath("$.df").value("table"));
    }

    @Test
    void onlyKnownRecipesAndTableOrChartAreAccepted() throws Exception {
        var me = signedIn();
        for (String body : new String[] {"{\"view\":\"raw\"}", "{\"view\":\"\"}", "{\"view\":\"native\"}", "{\"view\":\"<script>\"}", "{}", "{\"view\":null}"}) {
            mvc.perform(put("/api/preferences/visual/df").session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        for (String recipe : new String[] {"nope", "DF", "df%27", "a-recipe-that-is-not-there"}) {
            assertThat(mvc.perform(put("/api/preferences/visual/" + recipe).session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(TABLE))
                    .andReturn().getResponse().getStatus()).as(recipe + " is refused, by the app (404) or before it (400)").isIn(400, 404);
        }
        mvc.perform(get("/api/preferences/visual").session(me.session())).andExpect(jsonPath("$").isEmpty());
    }

    @Test
    void changesAreWrittenToTheAuditLog() throws Exception {
        var me = signedIn();
        mvc.perform(put("/api/preferences/visual/free").session(me.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(TABLE)).andExpect(status().isNoContent());
        mvc.perform(delete("/api/preferences/visual").session(me.session()).with(csrf())).andExpect(status().isNoContent());
        assertThat(jdbc.queryForList("select action, target, detail from audit_event where actor = ? order by seq", me.name()).stream().map(r -> r.get("action") + ":" + r.get("target") + ":" + r.get("detail")).toList())
                .contains("visual.preference.set:free:table", "visual.preference.clear:all:1 removed");
    }
}
