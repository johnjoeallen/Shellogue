package io.shellogue.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The audit log, sign-in throttling and emailed links, against a real PostgreSQL with a recording mailer. */
@SpringBootTest
@AutoConfigureMockMvc
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AuditAndLoginTests {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    record Sent(String to, String subject, String body) { }

    static class RecordingMailer implements Mailer {
        final List<Sent> sent = new CopyOnWriteArrayList<>();
        @Override public boolean enabled() { return true; }
        @Override public void send(String to, String subject, String body) { sent.add(new Sent(to, subject, body)); }
    }

    @TestConfiguration
    static class Config {
        @Bean @Primary RecordingMailer recordingMailer() { return new RecordingMailer(); }
    }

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
        r.add("shellogue.bootstrap.default-admin", () -> "false");
        r.add("shellogue.login.max-failures", () -> "3");
        r.add("shellogue.login.max-failures-per-ip", () -> "1000");
        r.add("shellogue.mail.max-requests-per-ip", () -> "1000");
        r.add("shellogue.allowed-origins", () -> "https://*.zone.test");
        r.add("shellogue.public-url", () -> "https://public.example.test");
    }

    @Autowired MockMvc mvc;
    @Autowired AuditService audit;
    @Autowired AccountService accounts;
    @Autowired AppUserRepository users;
    @Autowired JdbcTemplate jdbc;
    @Autowired RecordingMailer mailer;

    private static final Pattern LINK = Pattern.compile("(https?://\\S+?)(/(?:login/link|password/reset)\\?token=[A-Za-z0-9_-]+)");

    private AppUser user(String name, String email, String password, boolean admin) {
        var created = accounts.createUser(name, email, admin);
        assertThat(accounts.changeCredentials(name, created.temporaryPassword(), "", password, password)).isNull();
        return users.findByUsernameIgnoreCase(name).orElseThrow();
    }

    private String lastLink(int expectedMails) throws Exception {
        for (int i = 0; i < 100 && mailer.sent.size() < expectedMails; i++) Thread.sleep(50);
        assertThat(mailer.sent).hasSize(expectedMails);
        Matcher m = LINK.matcher(mailer.sent.get(expectedMails - 1).body());
        assertThat(m.find()).as(mailer.sent.get(expectedMails - 1).body()).isTrue();
        return m.group(1) + m.group(2);
    }

    private static String pathOf(String link) { return link.substring(link.indexOf('/', 8)); }

    private MockHttpSession signIn(String name, String password) throws Exception {
        var result = mvc.perform(post("/login").with(csrf()).param("username", name).param("password", password)).andReturn();
        assertThat(result.getResponse().getRedirectedUrl()).isEqualTo("/");
        return (MockHttpSession) result.getRequest().getSession();
    }

    @Test
    @Order(1)
    void theChainVerifiesAndTheDatabaseRefusesEditsAndDeletes() {
        audit.record("tester", "test.one", "target", "first", "192.0.2.1");
        audit.record("tester", "test.two", "target", "second\nline", "192.0.2.1");
        var v = audit.verify();
        assertThat(v.ok()).isTrue();
        assertThat(v.events()).isGreaterThanOrEqualTo(2);

        assertThatThrownBy(() -> jdbc.update("update audit_event set actor = 'someone else'")).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("delete from audit_event")).hasMessageContaining("append-only");
        assertThatThrownBy(() -> jdbc.execute("truncate audit_event")).hasMessageContaining("append-only");
        assertThat(audit.verify().ok()).isTrue();
    }

    @Test
    @Order(2)
    void aTamperedRowIsDetectedEvenWhenSomeoneGetsAroundTheTriggers() {
        audit.record("tester", "test.three", "target", "original detail", "192.0.2.1");
        long seq = audit.recent(1, null).get(0).seq();
        jdbc.execute("alter table audit_event disable trigger audit_event_no_change");
        try {
            jdbc.update("update audit_event set detail = 'forged' where seq = ?", seq);
            var v = audit.verify();
            assertThat(v.ok()).isFalse();
            assertThat(v.brokenAt()).isEqualTo(seq);
            jdbc.update("update audit_event set detail = 'original detail' where seq = ?", seq);
        } finally {
            jdbc.execute("alter table audit_event enable trigger audit_event_no_change");
        }
        assertThat(audit.verify().ok()).as("restored").isTrue();
    }

    @Test
    @Order(3)
    void failedSignInsAreAuditedAndLockTheAccountEvenAgainstTheRightPassword() throws Exception {
        user("erin", "erin@example.com", "erin has a long passphrase", false);
        for (int i = 0; i < 3; i++) {
            mvc.perform(post("/login").with(csrf()).param("username", "erin").param("password", "wrong")).andExpect(redirectedUrl("/login?error"));
        }
        // Locked: even the correct password is refused until the failures age out.
        mvc.perform(post("/login").with(csrf()).param("username", "erin").param("password", "erin has a long passphrase")).andExpect(redirectedUrl("/login?locked"));
        // The email address counts toward the same account, so it is no way round the limit.
        mvc.perform(post("/login").with(csrf()).param("username", "erin@example.com").param("password", "erin has a long passphrase")).andExpect(redirectedUrl("/login?locked"));
        // An unknown name is limited the same way, so the response does not reveal which names exist.
        for (int i = 0; i < 3; i++) mvc.perform(post("/login").with(csrf()).param("username", "nobody-here").param("password", "x")).andExpect(redirectedUrl("/login?error"));
        mvc.perform(post("/login").with(csrf()).param("username", "nobody-here").param("password", "x")).andExpect(redirectedUrl("/login?locked"));

        var actions = audit.recent(60, null).stream().filter(e -> e.actor().equals("erin")).map(AuditService.Event::action).toList();
        assertThat(actions).containsExactlyInAnyOrder("login.failure", "login.failure", "login.failure", "login.lockout");
    }

    @Test
    @Order(4)
    void anEmailedLinkSignsYouInOnceEvenWhileLockedOut() throws Exception {
        mvc.perform(get("/forgot")).andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("Email me a sign-in link")));
        // A forged origin is ignored; an allowed one is used for the link's host.
        mvc.perform(post("/forgot").with(csrf()).header("Origin", "https://evil.example").param("identifier", "erin").param("kind", "login"))
                .andExpect(redirectedUrl("/forgot?sent"));
        String link = lastLink(1);
        assertThat(link).startsWith("https://public.example.test/login/link?token=");

        mvc.perform(get(pathOf(link))).andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("Sign in as")));
        // Merely opening it (as a mail scanner would) does not use it up.
        mvc.perform(get(pathOf(link))).andExpect(content().string(org.hamcrest.Matchers.containsString("Sign in as")));

        String token = link.substring(link.indexOf("token=") + 6);
        var signedIn = mvc.perform(post("/login/link").with(csrf()).param("token", token)).andExpect(redirectedUrl("/")).andReturn();
        var session = (MockHttpSession) signedIn.getRequest().getSession();
        mvc.perform(get("/api/me").session(session)).andExpect(status().isOk()).andExpect(jsonPath("$.username").value("erin"));

        // Used: a second try fails, and the lock-out was cleared by proving control of the mailbox.
        mvc.perform(post("/login/link").with(csrf()).param("token", token)).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("not valid")));
        signIn("erin", "erin has a long passphrase");

        mvc.perform(post("/forgot").with(csrf()).header("Origin", "https://app.zone.test").param("identifier", "erin").param("kind", "login")).andReturn();
        assertThat(lastLink(2)).startsWith("https://app.zone.test/login/link?token=");
    }

    @Test
    @Order(5)
    void aResetLinkChoosesANewPasswordOnceAndRejectsWeakOnes() throws Exception {
        user("frank", "frank@example.com", "frank has a long passphrase", false);
        int before = mailer.sent.size();
        mvc.perform(post("/forgot").with(csrf()).param("identifier", "FRANK@example.com").param("kind", "reset")).andExpect(redirectedUrl("/forgot?sent"));
        String link = lastLink(before + 1);
        assertThat(link).contains("/password/reset?token=");
        String token = link.substring(link.indexOf("token=") + 6);

        mvc.perform(post("/password/reset").with(csrf()).param("token", token).param("next", "short").param("confirm", "short"))
                .andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("at least 12")));
        mvc.perform(post("/password/reset").with(csrf()).param("token", token).param("next", "a brand new passphrase").param("confirm", "a different one"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("do not match")));
        mvc.perform(post("/password/reset").with(csrf()).param("token", token).param("next", "a brand new passphrase").param("confirm", "a brand new passphrase"))
                .andExpect(redirectedUrl("/login?reset"));

        mvc.perform(post("/login").with(csrf()).param("username", "frank").param("password", "frank has a long passphrase")).andExpect(redirectedUrl("/login?error"));
        signIn("frank", "a brand new passphrase");
        mvc.perform(post("/password/reset").with(csrf()).param("token", token).param("next", "yet another passphrase!").param("confirm", "yet another passphrase!"))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("not valid")));
        assertThat(audit.recent(40, null).stream().anyMatch(e -> e.actor().equals("frank") && e.action().equals("password.reset"))).isTrue();
    }

    @Test
    @Order(6)
    void theFormNeverRevealsWhetherAnAccountExistsAndRequestsAreLimitedPerAccount() throws Exception {
        int before = mailer.sent.size();
        mvc.perform(post("/forgot").with(csrf()).param("identifier", "no-such-person").param("kind", "reset")).andExpect(redirectedUrl("/forgot?sent"));
        mvc.perform(post("/forgot").with(csrf()).param("identifier", "").param("kind", "reset")).andExpect(redirectedUrl("/forgot?sent"));
        Thread.sleep(300);
        assertThat(mailer.sent).as("nothing sent for an unknown account").hasSize(before);

        user("gina", "gina@example.com", "gina has a long passphrase", false);
        for (int i = 0; i < 5; i++) mvc.perform(post("/forgot").with(csrf()).param("identifier", "gina").param("kind", "reset")).andExpect(redirectedUrl("/forgot?sent"));
        for (int i = 0; i < 100 && mailer.sent.size() < before + 3; i++) Thread.sleep(50);
        Thread.sleep(300);
        assertThat(mailer.sent.size() - before).as("three links an hour per account").isEqualTo(3);
        assertThat(audit.recent(60, null).stream().anyMatch(e -> e.actor().equals("gina") && e.action().equals("link.reset.refused"))).isTrue();
    }

    @Test
    @Order(7)
    void theAuditPageIsForAdministratorsOnlyAndShowsTheChainStatus() throws Exception {
        user("harry", "harry@example.com", "harry has a long passphrase", false);
        user("ivy", "ivy@example.com", "ivy has a long passphrase", true);
        mvc.perform(get("/admin/audit")).andExpect(status().is3xxRedirection());
        mvc.perform(get("/admin/audit").session(signIn("harry", "harry has a long passphrase"))).andExpect(status().isForbidden());
        mvc.perform(get("/admin/audit").session(signIn("ivy", "ivy has a long passphrase"))).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Chain verified")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("login.success")));
    }

    @Test
    @org.junit.jupiter.api.Order(50)
    void aBrowserThatSendsOriginNullStillGetsALinkToTheRightSite() throws Exception {
        user("ref-gina", "ref-gina@example.com", "gina has a long passphrase", false);
        int before = mailer.sent.size();
        // With a no-referrer policy browsers send "Origin: null" on a form post: the page it came from says where we are.
        mvc.perform(post("/forgot").with(csrf()).header("Origin", "null").header("Referer", "https://app.zone.test/forgot")
                .param("identifier", "ref-gina").param("kind", "login")).andReturn();
        assertThat(lastLink(before + 1)).startsWith("https://app.zone.test/login/link?token=");

        // A Referer from a site that is not on the allow-list is not trusted: the configured public address is used.
        user("ref-hank", "ref-hank@example.com", "hank has a long passphrase", false);
        before = mailer.sent.size();
        mvc.perform(post("/forgot").with(csrf()).header("Origin", "null").header("Referer", "https://evil.example/forgot")
                .param("identifier", "ref-hank").param("kind", "login")).andReturn();
        assertThat(lastLink(before + 1)).startsWith("https://public.example.test/login/link?token=");
    }

    @Test
    @org.junit.jupiter.api.Order(51)
    void theReferrerPolicyKeepsOriginOnFormPostsButSendsNothingToOtherSites() throws Exception {
        mvc.perform(get("/login")).andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Referrer-Policy", "same-origin"));
    }
}
