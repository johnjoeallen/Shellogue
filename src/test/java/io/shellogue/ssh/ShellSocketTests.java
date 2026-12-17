package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.shellogue.auth.AccountService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The WebSocket path end to end: sign in, attach, run commands, lose access. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ShellSocketTests {

    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
    static GenericContainer<?> target;

    @BeforeAll
    static void start() {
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
        r.add("shellogue.commands.restrict", () -> "false");
        r.add("shellogue.bootstrap.default-admin", () -> "false");
        r.add("server.servlet.session.cookie.secure", () -> "false");
    }

    @LocalServerPort int port;
    @Autowired HostService hosts;
    @Autowired SshConnector connector;
    @Autowired ConversationRepository conversations;
    @Autowired AccountService accounts;
    @Autowired io.shellogue.auth.AuditService audit;
    @Autowired TerminalPrograms terminalPrograms;
    // Off by default (a mock answers false); one test switches restricted mode on.
    @MockitoBean CommandPolicy policy;

    private final JsonMapper json = JsonMapper.builder().build();
    private final CookieManager cookies = new CookieManager();
    private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).followRedirects(HttpClient.Redirect.NEVER).build();

    private String signIn(String user, String password) throws Exception {
        cookies.getCookieStore().removeAll();
        String page = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/login")).build(), HttpResponse.BodyHandlers.ofString()).body();
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(page);
        assertThat(m.find()).isTrue();
        var resp = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("username=" + user + "&password=" + password + "&_csrf=" + m.group(1))).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(resp.headers().firstValue("Location").orElse("")).doesNotContain("error");
        return cookies.getCookieStore().getCookies().stream().map(c -> c.getName() + "=" + c.getValue()).reduce((a, b) -> a + "; " + b).orElseThrow();
    }

    private WebSocket open(String cookie, String origin, BlockingQueue<JsonNode> inbox) throws Exception {
        return open("/ws/shell", cookie, origin, inbox);
    }

    private WebSocket open(String path, String cookie, String origin, BlockingQueue<JsonNode> inbox) throws Exception {
        var b = http.newWebSocketBuilder();
        if (cookie != null) b.header("Cookie", cookie);
        if (origin != null) b.header("Origin", origin);
        return b.buildAsync(URI.create("ws://localhost:" + port + path), new WebSocket.Listener() {
            final StringBuilder buf = new StringBuilder();
            @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                buf.append(data);
                if (last) { inbox.add(json.readTree(buf.toString())); buf.setLength(0); }
                ws.request(1);
                return null;
            }
            @Override public void onOpen(WebSocket ws) { ws.request(1); }
        }).get(10, TimeUnit.SECONDS);
    }

    private JsonNode next(BlockingQueue<JsonNode> q, String type) throws Exception {
        for (int i = 0; i < 200000; i++) {
            JsonNode m = q.poll(30, TimeUnit.SECONDS);
            assertThat(m).as("waiting for " + type).isNotNull();
            if (type.equals(m.path("t").asString())) return m;
        }
        throw new AssertionError("no " + type);
    }

    @Test
    void theBrowserCanAttachRunAndIsCutOffWhenAccessIsRemoved() throws Exception {
        var scanned = connector.scan("127.0.0.1", target.getMappedPort(22), "tester");
        Host host = hosts.add("harness", "127.0.0.1", target.getMappedPort(22), null, scanned.key(), scanned.fingerprint());
        hosts.addAccount(host.id(), "tester");
        var created = accounts.createUser("carol", "carol@example.com", false);
        assertThat(accounts.changeCredentials("carol", created.temporaryPassword(), "", "a long carol passphrase", "a long carol passphrase")).isNull();
        hosts.grant(host.id(), created.user().id(), "tester");
        String pub = connector.publicKeyFor(host, created.user().id());
        target.execInContainer("sh", "-c", "mkdir -p /home/tester/.ssh && echo '" + pub + "' > /home/tester/.ssh/authorized_keys && chown -R tester /home/tester/.ssh && chmod 700 /home/tester/.ssh && chmod 600 /home/tester/.ssh/authorized_keys");
        Conversation conv = conversations.save(new Conversation(created.user().id(), host.id(), "tester", "t"));

        // Not signed in, or from another site: the handshake is refused.
        assertThatThrownBy(() -> open(null, null, new LinkedBlockingQueue<>())).isInstanceOf(Exception.class);
        String cookie = signIn("carol", "a long carol passphrase");
        assertThatThrownBy(() -> open(cookie, "http://evil.example", new LinkedBlockingQueue<>())).isInstanceOf(Exception.class);

        BlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
        WebSocket ws = open(cookie, "http://localhost:" + port, in);
        ws.sendText(json.writeValueAsString(java.util.Map.of("t", "attach", "conv", conv.id().toString())), true);
        assertThat(next(in, "attached").path("fresh").asBoolean()).isTrue();

        ws.sendText(json.writeValueAsString(java.util.Map.of("t", "run", "conv", conv.id().toString(), "id", "1", "cmd", "cd /tmp && echo hi")), true);
        assertThat(next(in, "out").path("data").asString()).isEqualTo("hi\n");
        JsonNode end = next(in, "end");
        assertThat(end.path("exit").asInt()).isZero();
        assertThat(end.path("cwd").asString()).isEqualTo("/tmp");
        assertThat(end.has("dataset")).as("plain output has no recipe, so no dataset").isFalse();

        // A command with a recipe arrives with its dataset, made on the server from the real output.
        ws.sendText(json.writeValueAsString(java.util.Map.of("t", "run", "conv", conv.id().toString(), "id", "2", "cmd", "df -h")), true);
        JsonNode dfEnd = next(in, "end");
        assertThat(dfEnd.path("exit").asInt()).isZero();
        assertThat(dfEnd.path("dataset").path("adapter").asString()).isEqualTo("df");
        assertThat(dfEnd.path("dataset").path("view").path("type").asString()).isEqualTo("bars");
        assertThat(dfEnd.path("dataset").path("rows").size()).isGreaterThan(0);
        assertThat(dfEnd.path("dataset").path("rows").get(0).path("Use%").isNumber()).isTrue();
        ws.sendText(json.writeValueAsString(java.util.Map.of("t", "run", "conv", conv.id().toString(), "id", "3", "cmd", "ps -eo pid,user,rss,comm")), true);
        JsonNode psEnd = next(in, "end");
        assertThat(psEnd.path("dataset").path("adapter").asString()).isEqualTo("ps");
        assertThat(psEnd.path("dataset").path("rows").size()).isGreaterThan(0);

        // A file read with cat or head is recognised by its extension and arrives as a document; a pipe, or a file the
        // command does not name, does not. The same output is also what /render would be given.
        target.execInContainer("sh", "-c", "printf '# Notes\\n\\nSome *text* and a [link](https://example.org/).\\n\\n- one\\n- two\\n' > /tmp/notes.md && printf 'a,b\\n1,2\\n' > /tmp/t.csv");
        ws.sendText(json.writeValueAsString(java.util.Map.of("t", "run", "conv", conv.id().toString(), "id", "4", "cmd", "cat /tmp/notes.md")), true);
        JsonNode mdEnd = next(in, "end");
        assertThat(mdEnd.path("dataset").path("kind").asString()).isEqualTo("document");
        assertThat(mdEnd.path("dataset").path("view").path("type").asString()).isEqualTo("document");
        assertThat(mdEnd.path("dataset").path("blocks").get(0).path("t").asString()).isEqualTo("h");
        assertThat(mdEnd.path("dataset").path("blocks").size()).isEqualTo(3);
        ws.sendText(json.writeValueAsString(java.util.Map.of("t", "run", "conv", conv.id().toString(), "id", "5", "cmd", "head -n 1 /tmp/notes.md")), true);
        assertThat(next(in, "end").path("dataset").path("blocks").get(0).path("t").asString()).isEqualTo("h");
        ws.sendText(json.writeValueAsString(java.util.Map.of("t", "run", "conv", conv.id().toString(), "id", "6", "cmd", "cat /tmp/t.csv")), true);
        assertThat(next(in, "end").path("dataset").path("kind").asString()).isEqualTo("table");
        ws.sendText(json.writeValueAsString(java.util.Map.of("t", "run", "conv", conv.id().toString(), "id", "7", "cmd", "cat /tmp/notes.md | cat")), true);
        assertThat(next(in, "end").has("dataset")).as("a pipe is not the file").isFalse();
        // The shell opening and the command, with its exact text, are in the audit log.
        var events = audit.recent(50, null);
        assertThat(events).anyMatch(e -> e.actor().equals("carol") && e.action().equals("shell.open") && e.target().equals("tester@harness"));
        assertThat(events).anyMatch(e -> e.actor().equals("carol") && e.action().equals("command.run") && e.detail().equals("cd /tmp && echo hi") && e.target().equals("tester@harness"));

        // Someone else's conversation id is refused on every message, not just at connect time.
        ws.sendText(json.writeValueAsString(java.util.Map.of("t", "run", "conv", UUID.randomUUID().toString(), "id", "2", "cmd", "echo no")), true);
        assertThat(next(in, "error").path("kind").asString()).isEqualTo("NO_ACCESS");

        // Revoking access ends a command that is running right now.
        ws.sendText(json.writeValueAsString(java.util.Map.of("t", "run", "conv", conv.id().toString(), "id", "3", "cmd", "sleep 300")), true);
        Thread.sleep(500);
        hosts.revoke(host.id(), created.user().id(), "tester");
        assertThat(next(in, "end").path("exit").asInt()).isEqualTo(-1);
        ws.sendText(json.writeValueAsString(java.util.Map.of("t", "run", "conv", conv.id().toString(), "id", "4", "cmd", "echo again")), true);
        assertThat(next(in, "error").path("kind").asString()).isEqualTo("NO_ACCESS");
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }
    // ------------------------------------------------------------------ terminal

    private record Fixture(Host host, UUID userId, Conversation conv, String cookie) { }

    /** A user with access to tester@(a new host) on the harness, a conversation, and a signed-in cookie. */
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
        return new Fixture(host, created.user().id(), conv, signIn(user, password));
    }

    private void send(WebSocket ws, java.util.Map<String, ?> msg) throws Exception {
        ws.sendText(json.writeValueAsString(msg), true).get(10, TimeUnit.SECONDS);
    }

    /** Reads terminal output until it contains the text, failing on an error or the terminal closing first. */
    private String until(BlockingQueue<JsonNode> q, StringBuilder screen, String text) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!screen.toString().contains(text)) {
            JsonNode m = q.poll(Math.max(1, TimeUnit.NANOSECONDS.toSeconds(end - System.nanoTime())), TimeUnit.SECONDS);
            assertThat(m).as("waiting for '" + text + "' in: " + screen).isNotNull();
            switch (m.path("t").asString()) {
                case "out" -> screen.append(new String(java.util.Base64.getDecoder().decode(m.path("data").asString()), java.nio.charset.StandardCharsets.UTF_8));
                case "error", "closed" -> throw new AssertionError("unexpected " + m + " while waiting for '" + text + "' in: " + screen);
                default -> { }
            }
        }
        return screen.toString();
    }

    @Test
    void theTerminalIsARealPtyThatResizesStartsWhereTheConversationIsAndRecordsNoKeystrokes() throws Exception {
        Fixture f = fixture("dave", "term-host");
        BlockingQueue<JsonNode> shellIn = new LinkedBlockingQueue<>();
        WebSocket shell = open(f.cookie(), "http://localhost:" + port, shellIn);
        send(shell, java.util.Map.of("t", "attach", "conv", f.conv().id().toString()));
        next(shellIn, "attached");
        send(shell, java.util.Map.of("t", "run", "conv", f.conv().id().toString(), "id", "1", "cmd", "cd /tmp"));
        assertThat(next(shellIn, "end").path("cwd").asString()).isEqualTo("/tmp");

        // Not signed in, or from another site: refused at the handshake, like the shell socket. (The client's cookie jar
        // holds this user's session, so empty it for the anonymous attempt.)
        cookies.getCookieStore().removeAll();
        assertThatThrownBy(() -> open("/ws/terminal", null, null, new LinkedBlockingQueue<>())).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> open("/ws/terminal", f.cookie(), "http://evil.example", new LinkedBlockingQueue<>())).isInstanceOf(Exception.class);

        BlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
        WebSocket term = open("/ws/terminal", f.cookie(), "http://localhost:" + port, in);
        // Keys before a terminal is open go nowhere.
        send(term, java.util.Map.of("t", "in", "data", "x"));
        assertThat(next(in, "error").path("message").asString()).contains("No terminal is open");

        send(term, java.util.Map.of("t", "open", "conv", f.conv().id().toString(), "cols", 100, "rows", 30));
        next(in, "opened");
        StringBuilder screen = new StringBuilder();
        send(term, java.util.Map.of("t", "in", "data", "tty; pwd; stty size\n"));
        String s = until(in, screen, "30 100");
        assertThat(s).as("a pseudo-terminal, started in the conversation's directory").contains("/dev/pts/").contains("\r\n/tmp\r\n");

        send(term, java.util.Map.of("t", "resize", "cols", 120, "rows", 40));
        Thread.sleep(300);
        send(term, java.util.Map.of("t", "in", "data", "stty size\n"));
        until(in, screen, "40 120");

        // Opening and closing are audited; what was typed and shown is not.
        var events = audit.recent(200, null);
        assertThat(events).anyMatch(e -> e.actor().equals("dave") && e.action().equals("terminal.open") && e.target().equals("tester@term-host"));
        assertThat(events).noneMatch(e -> e.actor().equals("dave") && e.detail() != null && (e.detail().contains("stty size") || e.detail().contains("pwd")));

        send(term, java.util.Map.of("t", "close"));
        assertThat(next(in, "closed").path("reason").asString()).isNotBlank();
        assertThat(audit.recent(200, null)).anyMatch(e -> e.actor().equals("dave") && e.action().equals("terminal.close"));
        send(term, java.util.Map.of("t", "in", "data", "x"));
        assertThat(next(in, "error").path("message").asString()).contains("No terminal");
        shell.sendClose(WebSocket.NORMAL_CLOSURE, "done");
        term.sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }

    @Test
    void aTerminalCannotBeOpenedOnSomeoneElsesConversationAndDiesWithTheUsersAccess() throws Exception {
        Fixture f = fixture("erin", "term-host-2");
        BlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
        WebSocket term = open("/ws/terminal", f.cookie(), "http://localhost:" + port, in);

        send(term, java.util.Map.of("t", "open", "conv", UUID.randomUUID().toString(), "cols", 80, "rows", 24));
        assertThat(next(in, "error").path("kind").asString()).isEqualTo("NO_ACCESS");
        send(term, java.util.Map.of("t", "open", "conv", "not-a-uuid", "cols", 80, "rows", 24));
        assertThat(next(in, "error").path("message").asString()).contains("No such conversation");

        send(term, java.util.Map.of("t", "open", "conv", f.conv().id().toString(), "cols", 80, "rows", 24));
        next(in, "opened");
        StringBuilder screen = new StringBuilder();
        send(term, java.util.Map.of("t", "in", "data", "echo up-$((6*7))\n"));
        until(in, screen, "up-42");

        // Revoking access ends the terminal at once, not at some later check.
        hosts.revoke(f.host().id(), f.userId(), "tester");
        assertThat(next(in, "closed").path("reason").asString()).isNotBlank();
        term.sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }

    @Test
    void closingTheBrowserConnectionEndsTheTerminalAndTheProgramInIt() throws Exception {
        Fixture f = fixture("finn", "term-host-3");
        BlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
        WebSocket term = open("/ws/terminal", f.cookie(), "http://localhost:" + port, in);
        send(term, java.util.Map.of("t", "open", "conv", f.conv().id().toString(), "cols", 80, "rows", 24));
        next(in, "opened");
        send(term, java.util.Map.of("t", "in", "data", "exec sleep 4242\n"));
        Thread.sleep(1500);
        assertThat(target.execInContainer("sh", "-c", "pgrep -f '[s]leep 4242' | wc -l").getStdout().trim()).isEqualTo("1");
        term.sendClose(WebSocket.NORMAL_CLOSURE, "reload");
        for (int i = 0; i < 40; i++) {
            if (target.execInContainer("sh", "-c", "pgrep -f '[s]leep 4242' | wc -l").getStdout().trim().equals("0")) return;
            Thread.sleep(500);
        }
        throw new AssertionError("the program was still running after the terminal's connection closed");
    }

    @Test
    void restrictedModeHasNoTerminal() throws Exception {
        Fixture f = fixture("gwen", "term-host-4");
        org.mockito.Mockito.when(policy.enabled()).thenReturn(true);
        try {
            BlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
            WebSocket term = open("/ws/terminal", f.cookie(), "http://localhost:" + port, in);
            send(term, java.util.Map.of("t", "open", "conv", f.conv().id().toString(), "cols", 80, "rows", 24));
            assertThat(next(in, "error").path("message").asString()).contains("Restricted mode");
            assertThat(audit.recent(100, null)).anyMatch(e -> e.actor().equals("gwen") && e.action().equals("terminal.refused"));
            term.sendClose(WebSocket.NORMAL_CLOSURE, "done");
        } finally {
            org.mockito.Mockito.reset(policy);
        }
    }

    @Test
    void aUserCannotHoldMoreThanAFewTerminals() throws Exception {
        Fixture f = fixture("hana", "term-host-5");
        var extra = new java.util.ArrayList<WebSocket>();
        try {
            for (int i = 0; i < TerminalSocketHandler.MAX_TERMINALS_PER_USER; i++) {
                Conversation c = i == 0 ? f.conv() : conversations.save(new Conversation(f.userId(), f.host().id(), "tester", "t" + i));
                BlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
                WebSocket w = open("/ws/terminal", f.cookie(), "http://localhost:" + port, in);
                extra.add(w);
                send(w, java.util.Map.of("t", "open", "conv", c.id().toString(), "cols", 80, "rows", 24));
                next(in, "opened");
            }
            Conversation one = conversations.save(new Conversation(f.userId(), f.host().id(), "tester", "one too many"));
            BlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
            WebSocket w = open("/ws/terminal", f.cookie(), "http://localhost:" + port, in);
            extra.add(w);
            send(w, java.util.Map.of("t", "open", "conv", one.id().toString(), "cols", 80, "rows", 24));
            assertThat(next(in, "error").path("message").asString()).contains("Too many terminals");
        } finally {
            extra.forEach(w -> w.sendClose(WebSocket.NORMAL_CLOSURE, "done"));
        }
    }

    // ------------------------------------------------------------------ noticing that a command needs a terminal

    @Test
    void fullScreenProgramsAreOfferedTheTerminalInsteadOfBeingRunAndFailuresAreLearnedFrom() throws Exception {
        Fixture f = fixture("ivan", "term-host-6");
        // A program that fails the way a real one does without a terminal, and one that fails the same way but is ambiguous.
        target.execInContainer("sh", "-c", "printf '#!/bin/sh\\necho \"error: stdin is not a tty\" >&2\\nexit 1\\n' > /usr/local/bin/needstty && chmod 755 /usr/local/bin/needstty");
        BlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
        WebSocket ws = open(f.cookie(), "http://localhost:" + port, in);
        String conv = f.conv().id().toString();
        send(ws, java.util.Map.of("t", "attach", "conv", conv));
        next(in, "attached");

        // Before running: a known full-screen program is not run at all.
        send(ws, java.util.Map.of("t", "run", "conv", conv, "id", "1", "cmd", "sudo vim /tmp/x"));
        JsonNode offer = next(in, "needs-terminal");
        assertThat(offer.path("program").asString()).isEqualTo("vim");
        assertThat(offer.path("learned").asBoolean()).isFalse();
        assertThat(audit.recent(200, null)).noneMatch(e -> e.actor().equals("ivan") && e.action().equals("command.run") && e.detail().contains("vim"));

        // The same program in a form that does not need a terminal is run normally, and so is a plain command.
        send(ws, java.util.Map.of("t", "run", "conv", conv, "id", "2", "cmd", "echo vim"));
        assertThat(next(in, "end").path("exit").asInt()).isZero();

        // "Run here anyway" runs it (here it is not installed, so it fails with an ordinary error: no hint).
        send(ws, java.util.Map.of("t", "run", "conv", conv, "id", "3", "cmd", "nano /tmp/x", "force", true));
        JsonNode forced = next(in, "end");
        assertThat(forced.path("exit").asInt()).isEqualTo(127);
        assertThat(forced.has("needsTerminal")).isFalse();

        // After a failure that says it needed a terminal: told, and remembered for this host.
        assertThat(terminalPrograms.known(f.host().id(), "needstty")).isFalse();
        send(ws, java.util.Map.of("t", "run", "conv", conv, "id", "4", "cmd", "needstty --flag secret-argument"));
        JsonNode failed = next(in, "end");
        assertThat(failed.path("exit").asInt()).isEqualTo(1);
        assertThat(failed.path("needsTerminal").path("program").asString()).isEqualTo("needstty");
        assertThat(failed.path("needsTerminal").path("learned").asBoolean()).isTrue();
        assertThat(failed.path("needsTerminal").path("evidence").asString()).contains("stdin is not a tty");
        assertThat(terminalPrograms.known(f.host().id(), "needstty")).isTrue();
        assertThat(audit.recent(200, null)).anyMatch(e -> e.action().equals("terminal.learned") && e.detail().startsWith("needstty:"));
        assertThat(terminalPrograms.all()).as("the program's name is kept, never its arguments")
                .noneMatch(e -> e.evidence().contains("secret-argument") || e.program().contains("secret"));

        // Next time it is offered before running, as learned.
        send(ws, java.util.Map.of("t", "run", "conv", conv, "id", "5", "cmd", "needstty"));
        JsonNode again = next(in, "needs-terminal");
        assertThat(again.path("program").asString()).isEqualTo("needstty");
        assertThat(again.path("learned").asBoolean()).isTrue();

        // A shell or interpreter failing the same way says little about the program: told, but not learned, and not offered next time.
        send(ws, java.util.Map.of("t", "run", "conv", conv, "id", "6", "cmd", "sh /usr/local/bin/needstty"));
        JsonNode amb = next(in, "end");
        assertThat(amb.path("needsTerminal").path("program").asString()).isEqualTo("sh");
        assertThat(amb.path("needsTerminal").path("learned").asBoolean()).isFalse();
        assertThat(terminalPrograms.known(f.host().id(), "sh")).isFalse();
        send(ws, java.util.Map.of("t", "run", "conv", conv, "id", "7", "cmd", "sh /dev/null"));
        assertThat(next(in, "end").path("exit").asInt()).isZero();

        // A pipeline is not analysed: no claim is made about it, either way.
        send(ws, java.util.Map.of("t", "run", "conv", conv, "id", "8", "cmd", "needstty | cat"));
        assertThat(next(in, "end").has("needsTerminal")).isFalse();
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }

    @Test
    void onlyAdministratorsSeeOrRemoveLearnedProgramsAndRemovalIsAudited() throws Exception {
        Fixture f = fixture("jules", "term-host-7");
        terminalPrograms.learn(f.host().id(), "mytool", "error: not a terminal");
        var admin = accounts.createUser("boss", "boss@example.com", true);
        assertThat(accounts.changeCredentials("boss", admin.temporaryPassword(), "", "a long boss passphrase", "a long boss passphrase")).isNull();

        signIn("jules", "a long jules passphrase");
        assertThat(http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/admin/terminal-programs")).build(), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);

        signIn("boss", "a long boss passphrase");
        String page = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/admin/terminal-programs")).build(), HttpResponse.BodyHandlers.ofString()).body();
        assertThat(page).contains("mytool").contains("term-host-7").contains("not a terminal");
        // The Remove button on the row for this program (other tests have learned others, on other hosts).
        Matcher id = Pattern.compile("mytool.*?/admin/terminal-programs/([0-9a-f-]{36})/remove", Pattern.DOTALL).matcher(page);
        assertThat(id.find()).isTrue();
        Matcher csrf = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(page);
        assertThat(csrf.find()).isTrue();
        var removed = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/admin/terminal-programs/" + id.group(1) + "/remove"))
                .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString("_csrf=" + csrf.group(1))).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(removed.statusCode()).isEqualTo(302);
        assertThat(terminalPrograms.known(f.host().id(), "mytool")).isFalse();
        assertThat(audit.recent(100, null)).anyMatch(e -> e.actor().equals("boss") && e.action().equals("terminal.forgot") && e.detail().equals("mytool"));
    }

    @Test
    void theTerminalPageHasItsOwnPolicyAndEveryOtherPageKeepsTheStrictOne() throws Exception {
        fixture("kira", "term-host-8");
        var terminal = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/terminal.html")).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(terminal.statusCode()).isEqualTo(200);
        assertThat(terminal.headers().allValues("Content-Security-Policy")).as("one policy, not two").hasSize(1);
        String relaxed = terminal.headers().firstValue("Content-Security-Policy").orElseThrow();
        assertThat(relaxed).contains("script-src 'self'").contains("style-src 'self' 'unsafe-inline'").contains("form-action 'none'").contains("frame-ancestors 'self'");
        assertThat(relaxed).as("scripts are never loosened").doesNotContain("script-src 'self' 'unsafe");

        for (String path : new String[] { "/", "/js/app.js", "/account" }) {
            var page = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(), HttpResponse.BodyHandlers.ofString());
            assertThat(page.headers().allValues("Content-Security-Policy")).as(path).hasSize(1);
            assertThat(page.headers().firstValue("Content-Security-Policy").orElseThrow()).as(path).contains("style-src 'self';").doesNotContain("unsafe-inline").contains("frame-ancestors 'none'");
        }
        assertThat(terminal.headers().firstValue("X-Frame-Options")).contains("SAMEORIGIN");
    }
}
