package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.shellogue.auth.AccountService;
import io.shellogue.auth.AppUser;
import io.shellogue.auth.AppUserRepository;
import io.shellogue.auth.DemoSignupService;
import io.shellogue.auth.Mailer;

/** Self-service demos: an emailed link, a 24 hour account, and the limits that keep a public form safe. */
@SpringBootTest
@AutoConfigureMockMvc
class DemoSignupTests {

    static final String KEY_A = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIJYfuFbKb/fGXt9FR8B7iFdZERXKEBt1zXEB38F+wgH7";
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

    record Sent(String to, String subject, String body) { }

    static class RecordingMailer implements Mailer {
        final List<Sent> sent = new CopyOnWriteArrayList<>();
        @Override public boolean enabled() { return true; }
        @Override public void send(String to, String subject, String body) { sent.add(new Sent(to, subject, body)); }
        List<Sent> to(String address) { return sent.stream().filter(s -> s.to().equalsIgnoreCase(address)).toList(); }
    }

    static class FakeControl implements SandboxControl {
        final List<String> commands = new CopyOnWriteArrayList<>();
        Function<String, Result> script = c -> c.startsWith("create ")
                ? new Result(0, "state=created\nport=22007\nhostkey=" + KEY_A + "\n", "") : new Result(0, "ok\n", "");
        @Override public Result run(String command) { commands.add(command); return script.apply(command); }
    }

    @TestConfiguration
    static class Config {
        @Bean @Primary RecordingMailer recordingMailer() { return new RecordingMailer(); }
        @Bean @Primary FakeControl fakeControl() { return new FakeControl(); }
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

    @AfterAll
    static void stop() { POSTGRES.stop(); }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("shellogue.bootstrap.default-admin", () -> "false");
        r.add("shellogue.demo.enabled", () -> "true");
        r.add("shellogue.demo.signup", () -> "true");
        r.add("shellogue.demo.reap-interval", () -> "1h");
        r.add("shellogue.demo.sweep-interval", () -> "1h");
        r.add("shellogue.demo.max-requests-per-ip", () -> "1000");
        r.add("shellogue.public-url", () -> "https://public.example.test");
    }

    @Autowired MockMvc mvc;
    @Autowired RecordingMailer mailer;
    @Autowired FakeControl control;
    @Autowired AppUserRepository users;
    @Autowired AccountService accounts;
    @Autowired DemoSignupService signup;
    @Autowired DemoSandboxService sandboxes;
    @Autowired DemoAccountSweeper sweeper;
    @Autowired HostService hosts;
    @Autowired JdbcTemplate jdbc;

    String email;

    @BeforeEach
    void setUp() {
        email = "visitor-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        control.commands.clear();
    }

    private void ask(String address) throws Exception {
        mvc.perform(post("/demo").param("email", address).with(csrf()))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/demo?sent"));
    }

    /** Mail is sent in the background. */
    private Sent mailTo(String address, int count) throws Exception {
        for (int i = 0; i < 100 && mailer.to(address).size() < count; i++) Thread.sleep(50);
        assertThat(mailer.to(address)).as("mail to " + address).hasSize(count);
        return mailer.to(address).get(count - 1);
    }

    private static String tokenIn(Sent mail, String path) {
        Matcher m = Pattern.compile(Pattern.quote(path) + "\\?token=([A-Za-z0-9_-]+)").matcher(mail.body());
        assertThat(m.find()).as(mail.body()).isTrue();
        return m.group(1);
    }

    private AppUser activate(String address) throws Exception {
        int before = mailer.to(address).size();
        ask(address);
        String token = tokenIn(mailTo(address, before + 1), "/demo/activate");
        mvc.perform(post("/demo/activate").param("token", token).with(csrf())).andExpect(redirectedUrl("/"));
        return users.findByEmailIgnoreCase(address).orElseThrow();
    }

    @Test
    void theAccountExistsOnlyAfterTheLinkIsUsedAndThenLastsADay() throws Exception {
        ask(email);
        Sent mail = mailTo(email, 1);
        assertThat(mail.body()).contains("https://public.example.test/demo/activate?token=").contains("24 hours");
        String token = tokenIn(mail, "/demo/activate");
        assertThat(users.findByEmailIgnoreCase(email)).isEmpty();

        // Opening the link (as a mail scanner would) uses nothing up and creates nothing.
        for (int i = 0; i < 2; i++) mvc.perform(get("/demo/activate").param("token", token)).andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("Start my demo")));
        assertThat(users.findByEmailIgnoreCase(email)).isEmpty();

        var result = mvc.perform(post("/demo/activate").param("token", token).with(csrf())).andExpect(redirectedUrl("/")).andReturn();
        AppUser u = users.findByEmailIgnoreCase(email).orElseThrow();
        assertThat(u.demo()).isTrue();
        assertThat(u.admin()).isFalse();
        assertThat(u.enabled()).isTrue();
        assertThat(u.mustChangePassword()).isFalse();
        assertThat(u.username()).startsWith("demo-");
        assertThat(u.expiresAt()).isBetween(Instant.now().plus(Duration.ofHours(24)).minusSeconds(60), Instant.now().plus(Duration.ofHours(24)).plusSeconds(60));
        assertThat(result.getRequest().getSession(false)).as("signed in").isNotNull();

        // The same link keeps working: it signs in to the same demo, makes no second account and does not extend it.
        mvc.perform(get("/demo/activate").param("token", token)).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Back to my demo")));
        var again = mvc.perform(post("/demo/activate").param("token", token).with(csrf())).andExpect(redirectedUrl("/")).andReturn();
        assertThat(again.getRequest().getSession(false)).as("signed in again").isNotNull();
        assertThat(users.findAll().stream().filter(x -> email.equalsIgnoreCase(x.email())).count()).isEqualTo(1);
        assertThat(users.findByEmailIgnoreCase(email).orElseThrow().expiresAt()).isEqualTo(u.expiresAt());

        // And it ends with the demo.
        jdbc.update("update app_user set expires_at = now() - interval '1 minute' where id = ?", u.id());
        mvc.perform(post("/demo/activate").param("token", token).with(csrf())).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("has expired")));
    }

    @Test
    void anUnusedLinkIsGoodForADayAndAFullHouseDoesNotSpendIt() throws Exception {
        ask(email);
        Sent mail = mailTo(email, 1);
        assertThat(mail.body()).contains("keeps working");
        String token = tokenIn(mail, "/demo/activate");
        Instant expires = jdbc.queryForObject("select expires_at from demo_request where lower(email) = lower(?)", java.sql.Timestamp.class, email).toInstant();
        assertThat(expires).isBetween(Instant.now().plus(Duration.ofHours(24)).minusSeconds(60), Instant.now().plus(Duration.ofHours(24)).plusSeconds(60));

        activate("someone-else-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com"); // a live demo exists
        Object before = ReflectionTestUtils.getField(signup, "maxAccounts");
        ReflectionTestUtils.setField(signup, "maxAccounts", 1); // so a cap of one is already reached
        try {
            mvc.perform(post("/demo/activate").param("token", token).with(csrf())).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("Demos are full right now")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("Start my demo")));
            assertThat(users.findByEmailIgnoreCase(email)).isEmpty();
        } finally {
            ReflectionTestUtils.setField(signup, "maxAccounts", before);
        }
        // The refusal did not use the link up: it works once there is room.
        mvc.perform(post("/demo/activate").param("token", token).with(csrf())).andExpect(redirectedUrl("/"));
        assertThat(users.findByEmailIgnoreCase(email)).isPresent();
    }

    @Test
    void aRealAccountsAddressGetsNoMailAndTheSameAnswer() throws Exception {
        String real = "real-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        accounts.createUser("real-" + UUID.randomUUID().toString().substring(0, 8), real, false);
        ask(real); // identical response to any other address
        Thread.sleep(400);
        assertThat(mailer.to(real)).isEmpty();
        assertThat(users.findByEmailIgnoreCase(real).orElseThrow().demo()).isFalse();
    }

    @Test
    void anAddressWithALiveDemoGetsAFreshLinkIntoItThatLastsAsLongAsTheDemo() throws Exception {
        AppUser u = activate(email);
        ask(email);
        Sent again = mailTo(email, 2);
        assertThat(again.body()).contains("/demo/activate?token=").doesNotContain("/login/link");
        assertThat(users.findAll().stream().filter(x -> email.equalsIgnoreCase(x.email())).count()).isEqualTo(1);
        String token = tokenIn(again, "/demo/activate");
        Instant linkEnds = jdbc.queryForObject("select expires_at from demo_request where lower(email) = lower(?) and user_id is not null order by created_at desc limit 1",
                java.sql.Timestamp.class, email).toInstant();
        assertThat(linkEnds).isEqualTo(users.findByEmailIgnoreCase(email).orElseThrow().expiresAt()).isAfter(Instant.now().plus(Duration.ofHours(23)));

        // It signs back in, any number of times, to the same account.
        for (int i = 0; i < 2; i++) {
            var r = mvc.perform(post("/demo/activate").param("token", token).with(csrf())).andExpect(redirectedUrl("/")).andReturn();
            assertThat(r.getRequest().getSession(false)).isNotNull();
        }
        assertThat(users.findByEmailIgnoreCase(email).orElseThrow().id()).isEqualTo(u.id());

        // The forgot-password page, asked by name, does the same instead of sending a short sign-in link (a third request
        // for this address within the hour: the limit is three).
        mvc.perform(post("/forgot").param("identifier", u.username()).param("kind", "login").with(csrf())).andExpect(redirectedUrl("/forgot?sent"));
        Sent s = mailTo(email, 3);
        assertThat(s.body()).contains("/demo/activate?token=").doesNotContain("/login/link").doesNotContain("/password/reset");

        // When the demo has ended the link says so and offers another, rather than sending anyone to forgot-password.
        jdbc.update("update app_user set expires_at = now() - interval '1 minute' where id = ?", u.id());
        mvc.perform(get("/demo/activate").param("token", token)).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Send me a new link")))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("/forgot"))));
    }

    @Test
    void anAddressCannotBeUsedToFloodSomeoneWithMail() throws Exception {
        for (int i = 0; i < 6; i++) ask(email);
        mailTo(email, 3);
        Thread.sleep(400);
        assertThat(mailer.to(email)).hasSize(3);
    }

    @Test
    void nothingIsSentWhenDemosAreFull() throws Exception {
        activate(email); // one live demo account already exists
        String another = "another-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        Object before = ReflectionTestUtils.getField(signup, "maxAccounts");
        assertThat(signup.full()).as("no cap by default: as many demo accounts as you like").isFalse();
        ReflectionTestUtils.setField(signup, "maxAccounts", 1);
        try {
            assertThat(signup.full()).isTrue();
            mvc.perform(get("/demo")).andExpect(content().string(org.hamcrest.Matchers.containsString("All the demo machines are in use")));
            ask(another);
            Thread.sleep(400);
            assertThat(mailer.to(another)).isEmpty();
        } finally {
            ReflectionTestUtils.setField(signup, "maxAccounts", before);
        }
    }

    @Test
    void anExpiredLinkOffersToSendAnotherToTheSameAddressWithoutAskingForIt() throws Exception {
        ask(email);
        String token = tokenIn(mailTo(email, 1), "/demo/activate");
        jdbc.update("update demo_request set expires_at = now() - interval '1 minute' where lower(email) = lower(?)", email);
        String masked = email.charAt(0) + "***" + email.substring(email.indexOf('@'));

        for (var req : new org.springframework.test.web.servlet.RequestBuilder[] {
                get("/demo/activate").param("token", token), post("/demo/activate").param("token", token).with(csrf()) }) {
            mvc.perform(req).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("has expired")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("Send me a new link")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString(masked)))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString(email))))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("/forgot"))));
        }
        assertThat(users.findByEmailIgnoreCase(email)).isEmpty();

        // One press, no typing: a fresh link goes to the address the old one went to.
        mvc.perform(post("/demo/resend").param("token", token).with(csrf())).andExpect(redirectedUrl("/demo?sent"));
        Sent fresh = mailTo(email, 2);
        String newToken = tokenIn(fresh, "/demo/activate");
        assertThat(newToken).isNotEqualTo(token);
        mvc.perform(post("/demo/activate").param("token", newToken).with(csrf())).andExpect(redirectedUrl("/"));
        assertThat(users.findByEmailIgnoreCase(email)).isPresent();
    }

    @Test
    void aLinkWeDoNotKnowAsksForAnEmailAddressNotALoginOrAPasswordReset() throws Exception {
        for (String token : new String[] { "no-such-link-" + UUID.randomUUID(), "" }) {
            var page = mvc.perform(get("/demo/activate").param("token", token)).andExpect(status().isOk())
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("do not recognise this link")))
                    .andExpect(content().string(org.hamcrest.Matchers.containsString("action=\"/demo\"")))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("/forgot"))))
                    .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("Send me a new link"))))
                    .andReturn();
            assertThat(page.getResponse().getContentAsString()).doesNotContain("/login?");
        }
        // Resending an unknown link sends nothing, to anyone.
        int before = mailer.sent.size();
        mvc.perform(post("/demo/resend").param("token", "no-such-link").with(csrf())).andExpect(redirectedUrl("/demo?sent"));
        Thread.sleep(300);
        assertThat(mailer.sent).hasSize(before);
    }

    @Test
    void aLinkForADemoThatHasEndedOffersAnotherToo() throws Exception {
        AppUser u = activate(email);
        String token = tokenIn(mailTo(email, 1), "/demo/activate");
        jdbc.update("update app_user set expires_at = now() - interval '1 minute' where id = ?", u.id());
        mvc.perform(get("/demo/activate").param("token", token)).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("Send me a new link")));
    }

    @Test
    void anAccountPastItsTimeIsUnusableAtOnceAndTheSweeperRemovesItAndItsSandbox() throws Exception {
        AppUser expiring = activate(email);
        String otherMail = "live-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        AppUser live = activate(otherMail);
        Host mine = sandboxes.provision(expiring, "debian13");
        Host theirs = sandboxes.provision(live, "debian13");

        jdbc.update("update app_user set expires_at = now() - interval '1 minute' where id = ?", expiring.id());
        assertThat(users.findById(expiring.id()).orElseThrow().enabled()).as("unusable the moment it expires").isFalse();
        assertThat(hosts.canUse(expiring.id(), mine.id(), "demo")).isTrue(); // the grant still exists until the sweep...
        control.commands.clear();

        sweeper.sweep();

        assertThat(users.findById(expiring.id())).isEmpty();
        assertThat(hosts.find(mine.id())).isEmpty();
        assertThat(control.commands).containsExactly("destroy " + expiring.id() + " debian13");
        assertThat(users.findById(live.id())).isPresent();
        assertThat(hosts.find(theirs.id())).isPresent();

        // The address can be used for a new demo afterwards.
        assertThat(activate(email).id()).isNotEqualTo(expiring.id());
    }

    @Test
    void theSweeperStillEndsTheAccountWhenTheVmIsDown() throws Exception {
        AppUser u = activate(email);
        sandboxes.provision(u, "debian13");
        jdbc.update("update app_user set expires_at = now() - interval '1 minute' where id = ?", u.id());
        control.script = c -> { throw new SshFailure(SshFailure.Kind.UNREACHABLE, "down"); };
        try {
            sweeper.sweep();
        } finally {
            control.script = c -> new SandboxControl.Result(0, "ok\n", "");
        }
        assertThat(users.findById(u.id())).isEmpty();
    }

    @Test
    void theLoginPageOffersTheDemo() throws Exception {
        mvc.perform(get("/login")).andExpect(content().string(org.hamcrest.Matchers.containsString("Try a demo")));
        mvc.perform(get("/demo")).andExpect(status().isOk()).andExpect(content().string(org.hamcrest.Matchers.containsString("Email me a demo link")));
    }
}
