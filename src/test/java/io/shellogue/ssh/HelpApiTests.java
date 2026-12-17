package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.shellogue.auth.AccountService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * /man and /info against a real SSH host. The host has a stand-in man and info that print what they were given and
 * log every call, so these tests can say exactly what was run, and that a refused request never reached the host.
 */
@SpringBootTest
@AutoConfigureMockMvc
class HelpApiTests {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
    static GenericContainer<?> target;

    private static final String FAKE_MAN = """
            #!/bin/sh
            echo "$*" >> /tmp/man.calls
            case "$*" in
              *nosuch*) echo "No manual entry for nosuch" >&2; exit 16 ;;
              *slow*) sleep 30 ;;
              *big*) head -c 3000000 /dev/zero | tr '\\0' 'x'; exit 0 ;;
            esac
            printf 'LS(1)\\t\\tUser Commands\\t\\tLS(1)\\n\\nN\\bNA\\bAM\\bME\\bE\\n       l\\bls\\bs - list\\n\\n'
            printf 'ARGS: %s\\nWIDTH: %s\\nPAGER: %s\\n\\nSEE ALSO\\n       chmod(1), sort(1)  https://example.org/x.\\n' "$*" "$MANWIDTH" "$PAGER"
            """;

    private static final String FAKE_INFO = """
            #!/bin/sh
            echo "$*" >> /tmp/info.calls
            printf 'File: coreutils.info,  Node: ls invocation,  Next: dir invocation,  Prev: Operating on characters,  Up: Directory listing\\n\\n'
            printf 'ARGS: %s\\n\\n* Menu:\\n\\n* General output formatting::\\n* Sorting: Sorting the output.\\n\\nSee *Note Formatting file names::.\\n' "$*"
            """;

    @BeforeAll
    static void start() throws Exception {
        try {
            Assumptions.assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "no usable Docker environment");
        } catch (RuntimeException e) {
            Assumptions.abort("no usable Docker environment: " + e.getMessage());
        }
        POSTGRES.start();
        target = new GenericContainer<>(new ImageFromDockerfile("shellogue-test-target", false)
                .withFileFromPath(".", Path.of("harness/target-host")))
                .withExposedPorts(22).waitingFor(Wait.forListeningPort());
        target.start();
        install("/usr/bin/man", FAKE_MAN);
        install("/usr/bin/info", FAKE_INFO);
    }

    private static void install(String path, String script) throws Exception {
        String b64 = java.util.Base64.getEncoder().encodeToString(script.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        target.execInContainer("sh", "-c", "echo " + b64 + " | base64 -d > " + path + " && chmod 755 " + path);
    }

    @AfterAll
    static void stop() {
        if (target != null) target.stop();
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("shellogue.ssh.allow-loopback", () -> "true");
        r.add("shellogue.bootstrap.default-admin", () -> "false");
        r.add("server.servlet.session.cookie.secure", () -> "false");
    }

    @Autowired MockMvc mvc;
    @Autowired HostService hosts;
    @Autowired SshConnector connector;
    @Autowired ConversationRepository conversations;
    @Autowired AccountService accounts;
    @Autowired ShellSessions sessions;
    @Autowired io.shellogue.auth.AuditService audit;
    private final JsonMapper json = JsonMapper.builder().build();

    private record Fixture(Host host, UUID userId, Conversation conv, MockHttpSession session) { }

    private Fixture fixture(String user, String hostName) throws Exception {
        var scanned = connector.scan("127.0.0.1", target.getMappedPort(22), "tester");
        Host host = hosts.add(hostName, "127.0.0.1", target.getMappedPort(22), null, scanned.key(), scanned.fingerprint());
        hosts.addAccount(host.id(), "tester");
        var created = accounts.createUser(user, user + "@example.com", false);
        String password = "a long " + user + " passphrase";
        assertThat(accounts.changeCredentials(user, created.temporaryPassword(), "", password, password)).isNull();
        hosts.grant(host.id(), created.user().id(), "tester");
        String pub = connector.publicKeyFor(host, created.user().id());
        target.execInContainer("sh", "-c", "mkdir -p /home/tester/.ssh && echo '" + pub + "' >> /home/tester/.ssh/authorized_keys && chown -R tester /home/tester/.ssh && chmod 700 /home/tester/.ssh && chmod 600 /home/tester/.ssh/authorized_keys");
        Conversation conv = conversations.save(new Conversation(created.user().id(), host.id(), "tester", "t"));
        MvcResult login = mvc.perform(post("/login").with(csrf()).param("username", user).param("password", password)).andReturn();
        assertThat(login.getResponse().getRedirectedUrl()).isNotEqualTo("/login?error");
        return new Fixture(host, created.user().id(), conv, (MockHttpSession) login.getRequest().getSession());
    }

    private MvcResult ask(Fixture f, Map<String, Object> body) throws Exception {
        return mvc.perform(post("/api/help").session(f.session()).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body))).andReturn();
    }

    private JsonNode ok(Fixture f, Map<String, Object> body) throws Exception {
        MvcResult r = ask(f, body);
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return json.readTree(r.getResponse().getContentAsString());
    }

    private static Map<String, Object> man(Fixture f, String topic, String section) {
        var m = new java.util.LinkedHashMap<String, Object>();
        m.put("conv", f.conv().id().toString()); m.put("kind", "man"); m.put("topic", topic);
        if (section != null) m.put("section", section);
        return m;
    }

    private String calls(String file) throws Exception {
        return target.execInContainer("sh", "-c", "cat " + file + " 2>/dev/null; true").getStdout();
    }

    // ------------------------------------------------------------------ man

    @Test
    void aManualPageIsFetchedCleanedAndItsReferencesAreLinks() throws Exception {
        Fixture f = fixture("mina", "help-host-1");
        var body = man(f, "ls", "1");
        body.put("cols", 100);
        JsonNode page = ok(f, body);

        assertThat(page.path("found").asBoolean()).isTrue();
        assertThat(page.path("title").asString()).isEqualTo("ls(1)");
        assertThat(page.path("host").asString()).isEqualTo("help-host-1");
        String text = page.path("text").asString();
        assertThat(text).as("bold and underline overstrikes are gone").contains("NAME").contains("ls - list").doesNotContain("\u0008");
        // Exactly what was run: man, section then name, with the width and no pager.
        assertThat(text).contains("ARGS: 1 ls").contains("WIDTH: 100").contains("PAGER: cat");

        var links = page.path("links");
        String chmod = null, url = null;
        for (JsonNode l : links) {
            String shown = text.substring(l.path("s").asInt(), l.path("e").asInt());
            if (shown.equals("chmod(1)")) { chmod = l.path("to").toString(); }
            if (shown.startsWith("https://")) url = l.path("to").path("url").asString();
        }
        assertThat(text.substring(0, 5)).isEqualTo("LS(1)");
        for (JsonNode l : links) assertThat(text.substring(l.path("s").asInt(), l.path("e").asInt())).as("the page does not link to itself").isNotEqualTo("LS(1)");
        assertThat(chmod).contains("\"kind\":\"man\"").contains("\"topic\":\"chmod\"").contains("\"section\":\"1\"");
        assertThat(url).isEqualTo("https://example.org/x");
        // Following a link is just another request.
        JsonNode next = ok(f, man(f, "chmod", "1"));
        assertThat(next.path("text").asString()).contains("ARGS: 1 chmod");
        assertThat(audit.recent(50, null)).anyMatch(e -> e.actor().equals("mina") && e.action().equals("help.view") && e.detail().equals("man 1 ls") && e.target().equals("tester@help-host-1"));
    }

    @Test
    void aTopicWithNoSectionAndTheWidthIsClamped() throws Exception {
        Fixture f = fixture("nell", "help-host-2");
        var body = man(f, "ls", null);
        body.put("cols", 5000);
        JsonNode page = ok(f, body);
        assertThat(page.path("text").asString()).contains("ARGS: ls").contains("WIDTH: " + HelpService.MAX_COLS);
        body.put("cols", 1);
        assertThat(ok(f, body).path("text").asString()).contains("WIDTH: " + HelpService.MIN_COLS);
    }

    @Test
    void aMissingPageOrAMissingProgramIsExplainedNotAnError() throws Exception {
        Fixture f = fixture("omar", "help-host-3");
        JsonNode missing = ok(f, man(f, "nosuch", null));
        assertThat(missing.path("found").asBoolean()).isFalse();
        assertThat(missing.path("note").asString()).contains("No manual entry for nosuch");

        target.execInContainer("sh", "-c", "mv /usr/bin/info /usr/bin/info.away");
        try {
            var body = new java.util.LinkedHashMap<String, Object>(Map.of("conv", f.conv().id().toString(), "kind", "info", "topic", "ls"));
            JsonNode gone = ok(f, body);
            assertThat(gone.path("found").asBoolean()).isFalse();
            assertThat(gone.path("note").asString()).isEqualTo("info is not installed on help-host-3.");
        } finally {
            target.execInContainer("sh", "-c", "mv /usr/bin/info.away /usr/bin/info");
        }
    }

    @Test
    void aHugePageIsCutAtTheLimit() throws Exception {
        Fixture f = fixture("pia", "help-host-4");
        JsonNode big = ok(f, man(f, "big", null));
        assertThat(big.path("truncated").asBoolean()).isTrue();
        assertThat(big.path("text").asString().length()).isLessThanOrEqualTo(HelpService.MAX_BYTES);
    }

    // ------------------------------------------------------------------ info

    @Test
    void anInfoNodeComesWithItsNavigationAndLinks() throws Exception {
        Fixture f = fixture("quin", "help-host-5");
        var body = new java.util.LinkedHashMap<String, Object>();
        body.put("conv", f.conv().id().toString()); body.put("kind", "info"); body.put("manual", "coreutils"); body.put("node", "ls invocation");
        JsonNode page = ok(f, body);

        assertThat(page.path("found").asBoolean()).isTrue();
        assertThat(page.path("title").asString()).isEqualTo("ls invocation (coreutils)");
        assertThat(page.path("manual").asString()).isEqualTo("coreutils");
        assertThat(page.path("node").asString()).isEqualTo("ls invocation");
        assertThat(page.path("text").asString()).contains("ARGS: --output=- --file=coreutils --node=ls invocation");
        assertThat(page.path("nav").path("next").toString()).contains("\"node\":\"dir invocation\"").contains("\"manual\":\"coreutils\"");
        assertThat(page.path("nav").path("prev").path("node").asString()).isEqualTo("Operating on characters");
        assertThat(page.path("nav").path("up").path("node").asString()).isEqualTo("Directory listing");
        String text = page.path("text").asString();
        var shown = new java.util.ArrayList<String>();
        for (JsonNode l : page.path("links")) shown.add(text.substring(l.path("s").asInt(), l.path("e").asInt()));
        assertThat(shown).contains("General output formatting", "Sorting", "*Note Formatting file names::");

        // A bare topic is a lookup by name, not a node.
        var topic = new java.util.LinkedHashMap<String, Object>(Map.of("conv", f.conv().id().toString(), "kind", "info", "topic", "ls"));
        assertThat(ok(f, topic).path("text").asString()).contains("ARGS: --output=- ls");
        assertThat(audit.recent(50, null)).anyMatch(e -> e.actor().equals("quin") && e.action().equals("help.view") && e.detail().equals("info coreutils 'ls invocation'"));
    }

    // ------------------------------------------------------------------ what is refused

    @Test
    void nothingButPlainWordsEverReachesTheHostAndRefusedRequestsAreNotRecorded() throws Exception {
        Fixture f = fixture("rex", "help-host-6");
        target.execInContainer("sh", "-c", "rm -f /tmp/man.calls /tmp/info.calls /tmp/pwned");
        String[] badTopics = { "ls;touch /tmp/pwned", "$(touch /tmp/pwned)", "`touch /tmp/pwned`", "-k", "--help", "../../etc/passwd", "/bin/sh", "a b", "ls\ntouch /tmp/pwned",
                "ls|cat", "ls&&id", "'ls'", "ls>/tmp/pwned", "", "x".repeat(65) };
        for (String topic : badTopics) {
            MvcResult r = ask(f, man(f, topic, null));
            assertThat(r.getResponse().getStatus()).as("topic " + topic).isEqualTo(400);
        }
        for (String section : new String[] { "1;id", "0", "10", "-a", "a b", "all", "1\n2" }) {
            assertThat(ask(f, man(f, "ls", section)).getResponse().getStatus()).as("section " + section).isEqualTo(400);
        }
        for (String node : new String[] { "x'; touch /tmp/pwned; echo '", "$(id)", "`id`", "a;b", "a|b", "a\\b", "-x", "a\nb", "a>b", "x".repeat(101) }) {
            var body = new java.util.LinkedHashMap<String, Object>();
            body.put("conv", f.conv().id().toString()); body.put("kind", "info"); body.put("manual", "coreutils"); body.put("node", node);
            assertThat(ask(f, body).getResponse().getStatus()).as("node " + node).isEqualTo(400);
        }
        for (String manual : new String[] { "core utils", "-f", "a;b", "$(id)" }) {
            var body = new java.util.LinkedHashMap<String, Object>();
            body.put("conv", f.conv().id().toString()); body.put("kind", "info"); body.put("manual", manual); body.put("node", "Top");
            assertThat(ask(f, body).getResponse().getStatus()).as("manual " + manual).isEqualTo(400);
        }
        assertThat(ask(f, Map.of("conv", f.conv().id().toString(), "kind", "rm", "topic", "ls")).getResponse().getStatus()).isEqualTo(400);
        assertThat(ask(f, Map.of("conv", "nope", "kind", "man", "topic", "ls")).getResponse().getStatus()).isEqualTo(400);

        assertThat(calls("/tmp/man.calls")).as("man was never run").isEmpty();
        assertThat(calls("/tmp/info.calls")).as("info was never run").isEmpty();
        assertThat(target.execInContainer("sh", "-c", "ls /tmp/pwned 2>&1; true").getStdout()).contains("No such file");
        assertThat(audit.recent(200, null)).noneMatch(e -> e.actor().equals("rex") && e.action().equals("help.view"));
    }

    @Test
    void aUserCanOnlyAskThroughTheirOwnConversationAndMustBeSignedInWithTheToken() throws Exception {
        Fixture mine = fixture("sam", "help-host-7");
        Fixture theirs = fixture("tess", "help-host-8");

        // Someone else's conversation id.
        var body = man(mine, "ls", "1");
        body.put("conv", theirs.conv().id().toString());
        assertThat(ask(mine, body).getResponse().getStatus()).isEqualTo(403);
        body.put("conv", UUID.randomUUID().toString());
        assertThat(ask(mine, body).getResponse().getStatus()).isEqualTo(403);

        // Signed in but without the CSRF token a page would carry.
        assertThat(mvc.perform(post("/api/help").session(mine.session()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(man(mine, "ls", "1")))).andReturn().getResponse().getStatus()).isEqualTo(403);
        // Not signed in at all.
        assertThat(mvc.perform(post("/api/help").with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(man(mine, "ls", "1")))).andReturn().getResponse().getStatus()).isEqualTo(302);

        // Access removed: refused straight away.
        hosts.revoke(mine.host().id(), mine.userId(), "tester");
        assertThat(ask(mine, man(mine, "ls", "1")).getResponse().getStatus()).isEqualTo(403);
    }

    @Test
    void itWorksWhileACommandIsRunningInTheConversation() throws Exception {
        Fixture f = fixture("uma", "help-host-9");
        ShellSession shell = sessions.forUser("uma", f.conv().id());
        shell.ensureOpen();
        var done = new java.util.concurrent.CountDownLatch(1);
        shell.execute("sleep 4", new ShellSession.Listener() {
            @Override public void output(String t) { }
            @Override public void finished(int exit, String cwd, long ms, String note) { done.countDown(); }
        });
        long t0 = System.nanoTime();
        JsonNode page = ok(f, man(f, "ls", "1"));
        assertThat(page.path("found").asBoolean()).isTrue();
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).as("answered while sleep 4 was still running").isLessThan(Duration.ofSeconds(3));
        assertThat(shell.busy()).isTrue();
        assertThat(done.await(15, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void requestsAreLimitedPerUser() throws Exception {
        Fixture f = fixture("vic", "help-host-10");
        int refused = 0;
        for (int i = 0; i < 35; i++) {
            if (ask(f, man(f, "ls", "1")).getResponse().getStatus() == 429) refused++;
        }
        assertThat(refused).isEqualTo(5);
        // Another user is not affected.
        Fixture other = fixture("wes", "help-host-11");
        assertThat(ask(other, man(other, "ls", "1")).getResponse().getStatus()).isEqualTo(200);
    }
}
