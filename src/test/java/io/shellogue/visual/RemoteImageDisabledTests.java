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

/** The image proxy is off unless an administrator turns it on: the default does not let the server fetch anything. */
@SpringBootTest
@AutoConfigureMockMvc
class RemoteImageDisabledTests {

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

    @Test
    void byDefaultTheServerFetchesNothingAndSaysSo() throws Exception {
        String name = "imgoff-" + UUID.randomUUID().toString().substring(0, 8);
        var created = accounts.createUser(name, name + "@example.com", false);
        assertThat(accounts.changeCredentials(name, created.temporaryPassword(), "", "a long image passphrase", "a long image passphrase")).isNull();
        var login = mvc.perform(post("/login").with(csrf()).param("username", name).param("password", "a long image passphrase")).andReturn();
        MockHttpSession me = (MockHttpSession) login.getRequest().getSession();

        mvc.perform(post("/api/image").session(me).with(csrf()).contentType(MediaType.APPLICATION_JSON).content("{\"url\":\"https://example.com/a.png\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/me").session(me)).andExpect(status().isOk()).andExpect(jsonPath("$.remoteImages").value(false));
    }
}
