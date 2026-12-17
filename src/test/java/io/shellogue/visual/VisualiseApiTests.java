package io.shellogue.visual;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import io.shellogue.auth.AccountService;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The endpoint the simulated demo shell uses: signed-in users only, CSRF protected, and it never fails a command. */
@SpringBootTest
@AutoConfigureMockMvc
class VisualiseApiTests {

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

    /** A real signed-in session: the app has its own sign-in rules, so a mock user would not get through them. */
    private MockHttpSession signedIn() throws Exception {
        String name = "vis-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        var created = accounts.createUser(name, name + "@example.com", false);
        assertThat(accounts.changeCredentials(name, created.temporaryPassword(), "", "a long visual passphrase", "a long visual passphrase")).isNull();
        var result = mvc.perform(post("/login").with(csrf()).param("username", name).param("password", "a long visual passphrase")).andReturn();
        assertThat(result.getResponse().getRedirectedUrl()).isNotEqualTo("/login?error");
        return (MockHttpSession) result.getRequest().getSession();
    }

    private static String body(String command, String output) {
        return "{\"command\":" + quote(command) + ",\"output\":" + quote(output) + "}";
    }

    private static String quote(String s) { return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""; }

    @Test
    void youHaveToBeSignedInAndPresentTheCsrfToken() throws Exception {
        String df = body("df -h", "Filesystem Size Used Avail Use% Mounted on\n/dev/sda1 100G 50G 50G 50% /\n");
        mvc.perform(post("/api/visualise").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(df))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login"));
        // Signed in, but without the CSRF token a page would carry: refused.
        mvc.perform(post("/api/visualise").session(signedIn()).contentType(MediaType.APPLICATION_JSON).content(df)).andExpect(status().isForbidden());
    }

    @Test
    void aRecipeThatFitsReturnsItsDatasetAndOneThatDoesNotReturnsNothing() throws Exception {
        var session = signedIn();
        mvc.perform(post("/api/visualise").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(body("df -h", "Filesystem Size Used Avail Use% Mounted on\n/dev/sda1 100G 50G 50G 50% /\n")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.adapter").value("df"))
                .andExpect(jsonPath("$.view.type").value("bars"))
                .andExpect(jsonPath("$.rows[0]['Use%%']").value(50))
                .andExpect(jsonPath("$.rows[0].Mounted").value("/"));
        mvc.perform(post("/api/visualise").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body("ls", "a\nb\n")))
                .andExpect(status().isNoContent());
        mvc.perform(post("/api/visualise").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body("df -h", "garbage")))
                .andExpect(status().isNoContent());
    }

    private static String bodyAs(String command, String output, String as) {
        return "{\"command\":" + quote(command) + ",\"output\":" + quote(output) + ",\"as\":" + quote(as) + "}";
    }

    @Test
    void renderAsRunsTheNamedRecipeOnOutputFromAnyCommand() throws Exception {
        var session = signedIn();
        mvc.perform(post("/api/visualise").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(bodyAs("curl -s https://example.org/README", "# Hi\n\nSome *text*.\n", "md")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.kind").value("document"))
                .andExpect(jsonPath("$.adapter").value("markdown"))
                .andExpect(jsonPath("$.blocks[0].t").value("h"));
        mvc.perform(post("/api/visualise").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(bodyAs("whatever", "a,b\n1,2\n", "csv")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.kind").value("table")).andExpect(jsonPath("$.rows[0].a").value(1));
        // Output that is not what was asked for: nothing, so the page keeps the text.
        mvc.perform(post("/api/visualise").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(bodyAs("whatever", "just some words", "csv")))
                .andExpect(status().isNoContent());
        // A name that is not one of the render names (a recipe id is not a name) is not found, so the page can say so.
        for (String name : new String[] { "nope", "df", "document", "../x" }) {
            mvc.perform(post("/api/visualise").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                            .content(bodyAs("df -h", "Filesystem Size Used Avail Use% Mounted on\n/dev/sda1 100G 50G 50G 50% /\n", name)))
                    .andExpect(status().isNotFound());
        }
        // An empty name means "no name": the command is matched as usual.
        mvc.perform(post("/api/visualise").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(bodyAs("df -h", "Filesystem Size Used Avail Use% Mounted on\n/dev/sda1 100G 50G 50G 50% /\n", "")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.adapter").value("df"));
    }

    @Test
    void badOrOversizedRequestsAreRefusedNotParsed() throws Exception {
        var session = signedIn();
        mvc.perform(post("/api/visualise").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"command\":\"df\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/visualise").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("not json"))
                .andExpect(status().is4xxClientError());
        mvc.perform(post("/api/visualise").session(session).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                        .content(body("df -h", "x".repeat(Visualiser.MAX_OUTPUT + 1))))
                .andExpect(status().isContentTooLarge());
    }
}
