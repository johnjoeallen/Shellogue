package io.shellogue.visual;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.shellogue.auth.AccountService;

/**
 * The image endpoint's front door: who may use it, what it refuses before any network is touched, and that it is off
 * unless turned on. A real fetch is covered by {@link RemoteImagesTests}; nothing here leaves the machine.
 */
@SpringBootTest
@AutoConfigureMockMvc
class RemoteImageApiTests {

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
        r.add("shellogue.images.proxy", () -> "true");
    }

    @Autowired MockMvc mvc;
    @Autowired AccountService accounts;

    private MockHttpSession signedIn() throws Exception {
        String name = "img-" + UUID.randomUUID().toString().substring(0, 8);
        var created = accounts.createUser(name, name + "@example.com", false);
        assertThat(accounts.changeCredentials(name, created.temporaryPassword(), "", "a long image passphrase", "a long image passphrase")).isNull();
        var result = mvc.perform(post("/login").with(csrf()).param("username", name).param("password", "a long image passphrase")).andReturn();
        return (MockHttpSession) result.getRequest().getSession();
    }

    private static String body(String url) throws Exception {
        return new tools.jackson.databind.ObjectMapper().writeValueAsString(java.util.Map.of("url", url));
    }

    @Test
    void youHaveToBeSignedInAndPresentTheCsrfToken() throws Exception {
        mvc.perform(post("/api/image").with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body("https://example.com/a.png")))
                .andExpect(status().is3xxRedirection());
        MockHttpSession me = signedIn();
        mvc.perform(post("/api/image").session(me).contentType(MediaType.APPLICATION_JSON).content(body("https://example.com/a.png")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/image").session(me)).andExpect(status().is4xxClientError()); // never a GET: no other site can trigger it
    }

    @Test
    void addressesThatAreNotPlainHttpsHostNamesAreRefusedBeforeAnyConnection() throws Exception {
        MockHttpSession me = signedIn();
        for (String bad : new String[] {"http://example.com/a.png", "https://127.0.0.1/a.png", "https://localhost/a.png", "https://169.254.169.254/latest/meta-data/",
                "https://example.com:8080/a.png", "https://user:pw@example.com/a.png", "file:///etc/passwd", ""}) {
            mvc.perform(post("/api/image").session(me).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(body(bad)))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.kind").value("BAD_REQUEST"));
        }
    }

    @Test
    void theUserInterfaceIsToldTheProxyIsOn() throws Exception {
        mvc.perform(get("/api/me").session(signedIn())).andExpect(status().isOk()).andExpect(jsonPath("$.remoteImages").value(true));
    }
}
