package io.shellogue.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Assumptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Boots the whole app against a real PostgreSQL. Skipped where there is no usable Docker. */
@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AuthTests {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    @BeforeAll
    static void startPostgres() {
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
    @Autowired BootstrapService bootstrap;
    @Autowired AppUserRepository users;
    @Autowired io.shellogue.ssh.CommandPolicy commandPolicy;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder encoder;

    private MockHttpSession login(String username, String password) throws Exception {
        var result = mvc.perform(post("/login").with(csrf()).param("username", username).param("password", password)).andReturn();
        assertThat(result.getResponse().getRedirectedUrl()).as("login of %s", username).isNotEqualTo("/login?error");
        return (MockHttpSession) result.getRequest().getSession();
    }

    @Test
    @Order(1)
    void everythingNeedsASignInExceptTheLoginPage() throws Exception {
        mvc.perform(get("/")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login"));
        mvc.perform(get("/js/app.js")).andExpect(status().is3xxRedirection());
        mvc.perform(get("/api/me")).andExpect(status().is3xxRedirection());
        mvc.perform(get("/login")).andExpect(status().isOk());
        mvc.perform(get("/api/version")).andExpect(status().isOk());
        // The logo and icons are public, so the sign-in page and browser tabs can show them.
        for (String asset : new String[] {"/favicon.ico", "/favicon.svg", "/apple-touch-icon.png", "/icon-192.png", "/icon-512.png", "/logo.svg", "/site.webmanifest"}) {
            mvc.perform(get(asset)).andExpect(status().isOk());
        }
    }

    @Test
    @Order(2)
    void emptyDatabaseGetsADefaultAdminWithNoEmailAndTheInitialPassword() throws Exception {
        var admin = users.findByUsernameIgnoreCase("admin").orElseThrow();
        assertThat(admin.admin()).isTrue();
        assertThat(admin.email()).isNull();
        assertThat(admin.mustChangePassword()).isTrue();
        assertThat(bootstrap.oneTimePassword()).isEqualTo("admin");
        mvc.perform(post("/login").with(csrf()).param("username", "admin").param("password", "admin")).andExpect(redirectedUrl("/"));
    }

    @Test
    @Order(3)
    void wrongPasswordIsRefused() throws Exception {
        mvc.perform(post("/login").with(csrf()).param("username", "admin").param("password", "wrong-password"))
                .andExpect(redirectedUrl("/login?error"));
        mvc.perform(post("/login").param("username", "admin").param("password", bootstrap.oneTimePassword()))
                .andExpect(status().isForbidden()); // no CSRF token
    }

    @Test
    @Order(4)
    void firstLoginIsForcedToSetEmailAndPasswordThenWorksNormally() throws Exception {
        String oneTime = bootstrap.oneTimePassword();
        MockHttpSession s = login("admin", oneTime);

        // Everything is redirected to the account page until the password is changed.
        mvc.perform(get("/").session(s)).andExpect(redirectedUrl("/account"));
        mvc.perform(get("/js/app.js").session(s)).andExpect(redirectedUrl("/account"));
        mvc.perform(get("/admin/users").session(s)).andExpect(redirectedUrl("/account"));
        mvc.perform(get("/api/me").session(s)).andExpect(status().isForbidden());
        mvc.perform(get("/account").session(s)).andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("Email address")));

        String strong = "correct horse battery staple";
        change(s, "admin@example.com", oneTime, "short", "short").andExpect(content().string(org.hamcrest.Matchers.containsString("at least 12")));
        change(s, "not-an-email", oneTime, strong, strong).andExpect(content().string(org.hamcrest.Matchers.containsString("valid email")));
        change(s, "admin@example.com", "wrong", strong, strong).andExpect(content().string(org.hamcrest.Matchers.containsString("current password is not correct")));
        change(s, "admin@example.com", oneTime, strong, strong + "x").andExpect(content().string(org.hamcrest.Matchers.containsString("do not match")));
        change(s, "admin@example.com", oneTime, oneTime, oneTime).andExpect(content().string(org.hamcrest.Matchers.containsString("at least 12")));
        change(s, "admin@example.com", oneTime, "admin", "admin").andExpect(content().string(org.hamcrest.Matchers.containsString("at least 12")));
        assertThat(users.findByUsernameIgnoreCase("admin").orElseThrow().mustChangePassword()).isTrue();

        change(s, "Admin@Example.com", oneTime, strong, strong).andExpect(status().is3xxRedirection());
        var admin = users.findByUsernameIgnoreCase("admin").orElseThrow();
        assertThat(admin.mustChangePassword()).isFalse();
        assertThat(admin.email()).isEqualTo("admin@example.com");

        // The one-time password no longer works; the new one does, by username or by email.
        mvc.perform(post("/login").with(csrf()).param("username", "admin").param("password", oneTime)).andExpect(redirectedUrl("/login?error"));
        MockHttpSession fresh = login("admin@example.com", strong);
        mvc.perform(get("/").session(fresh)).andExpect(status().isOk());
        mvc.perform(get("/admin/users").session(fresh)).andExpect(status().isOk());
    }

    private org.springframework.test.web.servlet.ResultActions change(MockHttpSession s, String email, String current, String next, String confirm) throws Exception {
        return mvc.perform(post("/account").session(s).with(csrf()).param("email", email).param("current", current).param("next", next).param("confirm", confirm));
    }

    @Test
    @Order(5)
    void aSingleAdminIsToldToCreateASecondOne() throws Exception {
        MockHttpSession s = login("admin", "correct horse battery staple");
        mvc.perform(get("/api/me").session(s)).andExpect(status().isOk())
                .andExpect(jsonPath("$.warnings[0]").value("single-admin"))
                .andExpect(jsonPath("$.csrf.token").isNotEmpty());
        mvc.perform(get("/admin/users").session(s)).andExpect(content().string(org.hamcrest.Matchers.containsString("Only one administrator")));

        var created = mvc.perform(post("/admin/users").session(s).with(csrf()).param("username", "second").param("email", "second@example.com").param("admin", "true"))
                .andExpect(status().isOk()).andReturn();
        assertThat(created.getResponse().getContentAsString()).contains("One-time password");

        mvc.perform(get("/api/me").session(s)).andExpect(jsonPath("$.warnings").isEmpty());
        var second = users.findByUsernameIgnoreCase("second").orElseThrow();
        assertThat(second.admin()).isTrue();
        assertThat(second.mustChangePassword()).isTrue();
    }

    @Test
    @Order(6)
    void ordinaryUsersCannotAdministerUsers() throws Exception {
        MockHttpSession s = login("admin", "correct horse battery staple");
        var created = mvc.perform(post("/admin/users").session(s).with(csrf()).param("username", "ordinary").param("email", "ordinary@example.com"))
                .andReturn().getResponse().getContentAsString();
        String temp = created.replaceAll("(?s).*<code>([^<]+)</code>.*", "$1");
        MockHttpSession u = login("ordinary", temp);
        mvc.perform(get("/account").session(u)).andExpect(status().isOk());
        var strong = "another long passphrase";
        mvc.perform(post("/account").session(u).with(csrf()).param("current", temp).param("next", strong).param("confirm", strong)).andExpect(status().is3xxRedirection());
        MockHttpSession u2 = login("ordinary", strong);
        mvc.perform(get("/admin/users").session(u2)).andExpect(status().isForbidden());
        mvc.perform(post("/admin/users").session(u2).with(csrf()).param("username", "x1").param("email", "x@example.com")).andExpect(status().isForbidden());
        mvc.perform(get("/api/me").session(u2)).andExpect(jsonPath("$.admin").value(false)).andExpect(jsonPath("$.warnings").isEmpty());
        mvc.perform(get("/login")).andExpect(header().exists("Content-Security-Policy"));
    }

    @Test
    @Order(7)
    void aLostAdminPasswordCanBeResetAtStartup() throws Exception {
        // The admin chose its own password in an earlier test and may have been locked out since.
        var before = users.findByUsernameIgnoreCase("admin").orElseThrow();
        assertThat(before.mustChangePassword()).isFalse();

        new BootstrapService(users, encoder, "admin", "", "admin", true, true).run(null);

        var after = users.findByUsernameIgnoreCase("admin").orElseThrow();
        assertThat(after.mustChangePassword()).isTrue();
        assertThat(after.admin()).isTrue();
        assertThat(after.email()).as("email is kept").isEqualTo("admin@example.com");
        mvc.perform(post("/login").with(csrf()).param("username", "admin").param("password", "correct horse battery staple"))
                .andExpect(redirectedUrl("/login?error"));
        MockHttpSession s = login("admin", "admin");
        mvc.perform(get("/").session(s)).andExpect(redirectedUrl("/account"));
        assertThat(users.count()).as("other accounts untouched").isGreaterThan(1);
        // Without the setting, a restart changes nothing.
        String hash = users.findByUsernameIgnoreCase("ordinary").orElseThrow().passwordHash();
        new BootstrapService(users, encoder, "admin", "", "admin", true, false).run(null);
        assertThat(users.findByUsernameIgnoreCase("ordinary").orElseThrow().passwordHash()).isEqualTo(hash);
    }

    @Test
    @Order(8)
    void aRestartNeverReplacesAnExistingAdminAccount() {
        // After the reset test the admin holds the initial password and is unclaimed, the case most tempting to "renew".
        var before = users.findByUsernameIgnoreCase("admin").orElseThrow();
        long count = users.count();

        new BootstrapService(users, encoder, "admin", "", "a-different-initial-password", true, false).run(null);

        var after = users.findByUsernameIgnoreCase("admin").orElseThrow();
        assertThat(after.id()).isEqualTo(before.id());
        assertThat(after.passwordHash()).as("password untouched").isEqualTo(before.passwordHash());
        assertThat(after.email()).isEqualTo(before.email());
        assertThat(users.count()).isEqualTo(count);
    }

    @Test
    @Order(9)
    void theConfiguredDefaultsDoNotBlockCommands() {
        // The property defaults in application.properties are what actually run; they once drifted from the code's own.
        assertThat(commandPolicy.enabled()).isFalse();
        assertThat(commandPolicy.allowed()).contains("cd");
    }
}
