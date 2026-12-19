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
        r.add("shellogue.terminals.max-per-host-account", () -> "3"); // small, so the cap tests need few connections
        r.add("shellogue.terminals.max-per-user", () -> "5");
    }

    @LocalServerPort int port;
    @Autowired HostService hosts;
    @Autowired SshConnector connector;
    @Autowired ConversationRepository conversations;
    @Autowired AccountService accounts;
    @Autowired io.shellogue.auth.AuditService audit;
    @Autowired TerminalPrograms terminalPrograms;
    @Autowired ShellSessions sessions;
    @Autowired ShellSocketHandler shellHandler;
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

        // A command a recipe wants wider is run with that width, and the log says so, with the command as it was typed.
        ws.sendText(json.writeValueAsString(java.util.Map.of("t", "run", "conv", conv.id().toString(), "id", "8", "cmd", "top -b -n 1 | head -n 3")), true);
        assertThat(next(in, "end").path("exit").asInt()).isZero();
        assertThat(audit.recent(50, null)).anyMatch(e -> e.actor().equals("carol") && e.action().equals("command.run") && e.detail().equals("top -b -n 1 | head -n 3 (run with COLUMNS=512)"));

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
    @Test
    void aLivePanelRepeatsOnlyACommandThatRanAndIsAuditedOnceAtItsStartAndStop() throws Exception {
        Fixture f = fixture("livia", "live-host");
        BlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
        WebSocket ws = open(f.cookie(), "http://localhost:" + port, in);
        String conv = f.conv().id().toString();
        send(ws, java.util.Map.of("t", "attach", "conv", conv));
        next(in, "attached");

        // Nothing has run under that id, so there is nothing to repeat: a client cannot name a command of its own.
        send(ws, java.util.Map.of("t", "live-start", "conv", conv, "id", "99"));
        assertThat(next(in, "error").path("message").asString()).contains("no longer be made live");

        // The command runs in /tmp; the user then moves elsewhere. The refresh still runs where the command ran.
        send(ws, java.util.Map.of("t", "run", "conv", conv, "id", "1", "cmd", "cd /tmp"));
        next(in, "end");
        send(ws, java.util.Map.of("t", "run", "conv", conv, "id", "2", "cmd", "pwd"));
        assertThat(next(in, "out").path("data").asString()).isEqualTo("/tmp\n");
        next(in, "end");
        send(ws, java.util.Map.of("t", "run", "conv", conv, "id", "3", "cmd", "cd /"));
        next(in, "end");

        send(ws, java.util.Map.of("t", "live-start", "conv", conv, "id", "2"));
        JsonNode started = next(in, "live-started");
        assertThat(started.path("interval").asLong()).isEqualTo(5000);
        send(ws, java.util.Map.of("t", "refresh", "conv", conv, "id", "2"));
        JsonNode first = next(in, "refreshed");
        assertThat(first.path("data").asString()).as("run where it first ran, not where the shell is now").isEqualTo("/tmp\n");
        assertThat(first.path("exit").asInt()).isZero();
        send(ws, java.util.Map.of("t", "run", "conv", conv, "id", "4", "cmd", "pwd"));
        assertThat(next(in, "out").path("data").asString()).as("the refresh did not move the user's shell").isEqualTo("/\n");
        next(in, "end");

        // Held to a minimum gap, whatever the page asks.
        send(ws, java.util.Map.of("t", "refresh", "conv", conv, "id", "2"));
        assertThat(next(in, "refresh-skipped").path("reason").asString()).isEqualTo("too soon");
        Thread.sleep(2200);
        send(ws, java.util.Map.of("t", "refresh", "conv", conv, "id", "2"));
        next(in, "refreshed");

        send(ws, java.util.Map.of("t", "live-stop", "conv", conv, "id", "2"));
        assertThat(next(in, "live-ended").path("count").asInt()).isEqualTo(2);
        send(ws, java.util.Map.of("t", "refresh", "conv", conv, "id", "2"));
        assertThat(next(in, "live-ended").path("reason").asString()).isEqualTo("not live");

        var events = audit.recent(200, null).stream().filter(e -> e.actor().equals("livia")).toList();
        assertThat(events.stream().filter(e -> e.action().equals("command.live.start"))).hasSize(1).allMatch(e -> e.detail().startsWith("pwd (every 5s"));
        assertThat(events.stream().filter(e -> e.action().equals("command.live.stop"))).hasSize(1).allMatch(e -> e.detail().contains("after 2 refreshes"));
        assertThat(events.stream().filter(e -> e.action().equals("command.run") && e.detail().equals("pwd"))).as("the refreshes are not each a command.run").hasSize(2);
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }

    @Test
    void aPinnedLivePanelIsNotStoppedByTheTimeLimitButAnUnpinnedOneIs() throws Exception {
        Fixture f = fixture("pinny", "pin-host");
        BlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
        WebSocket ws = open(f.cookie(), "http://localhost:" + port, in);
        String conv = f.conv().id().toString();
        send(ws, java.util.Map.of("t", "attach", "conv", conv));
        next(in, "attached");
        send(ws, java.util.Map.of("t", "run", "conv", conv, "id", "1", "cmd", "echo tick"));
        next(in, "end");
        shellHandler.liveTtl(1500); // the real limit is ten minutes
        try {
            send(ws, java.util.Map.of("t", "live-start", "conv", conv, "id", "1"));
            next(in, "live-started");
            Thread.sleep(2100);
            // Past the limit, but pinned: it carries on, and the log says it became pinned (once).
            send(ws, java.util.Map.of("t", "refresh", "conv", conv, "id", "1", "pinned", true));
            assertThat(next(in, "refreshed").path("data").asString()).isEqualTo("tick\n");
            Thread.sleep(2100);
            send(ws, java.util.Map.of("t", "refresh", "conv", conv, "id", "1", "pinned", true));
            next(in, "refreshed");
            // Unpinned again, it is past the limit: stopped.
            Thread.sleep(2100);
            send(ws, java.util.Map.of("t", "refresh", "conv", conv, "id", "1"));
            assertThat(next(in, "live-ended").path("reason").asString()).isEqualTo("time limit");
        } finally {
            shellHandler.liveTtl(ShellSocketHandler.LIVE_TTL_MS);
        }
        var events = audit.recent(200, null).stream().filter(e -> e.actor().equals("pinny")).toList();
        assertThat(events.stream().filter(e -> e.action().equals("command.live.pin"))).hasSize(1);
        assertThat(events.stream().filter(e -> e.action().equals("command.live.stop"))).hasSize(1).allMatch(e -> e.detail().contains("time limit after 2 refreshes"));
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

    private record Term(WebSocket ws, BlockingQueue<JsonNode> in, String id, int n, StringBuilder screen) { }

    /** Opens a new terminal on its own socket. */
    private Term openTerm(Fixture f, UUID conv) throws Exception {
        BlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
        WebSocket ws = open("/ws/terminal", f.cookie(), "http://localhost:" + port, in);
        send(ws, java.util.Map.of("t", "open", "conv", conv.toString(), "cols", 80, "rows", 24));
        JsonNode opened = next(in, "opened");
        return new Term(ws, in, opened.path("id").asString(), opened.path("n").asInt(), new StringBuilder());
    }

    /** Shows a terminal that is already running, on a new socket. */
    private Term attachTerm(Fixture f, UUID conv, String id) throws Exception {
        BlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
        WebSocket ws = open("/ws/terminal", f.cookie(), "http://localhost:" + port, in);
        send(ws, java.util.Map.of("t", "attach", "conv", conv.toString(), "id", id, "cols", 80, "rows", 24));
        return new Term(ws, in, id, 0, new StringBuilder());
    }

    private int running(String pattern) throws Exception {
        return Integer.parseInt(target.execInContainer("sh", "-c", "pgrep -f '" + pattern + "' | wc -l").getStdout().trim());
    }

    private void waitUntilRunning(String pattern, int count) throws Exception {
        for (int i = 0; i < 40; i++) {
            if (running(pattern) == count) return;
            Thread.sleep(500);
        }
        throw new AssertionError("expected " + count + " of '" + pattern + "' but " + running(pattern) + " were running");
    }

    /** An API call as the user signed in last, with the CSRF token a page would send. */
    private HttpResponse<String> api(String method, String path) throws Exception {
        JsonNode csrf = json.readTree(http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/me"))
                .header("Accept", "application/json").build(), HttpResponse.BodyHandlers.ofString()).body()).path("csrf");
        var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("Accept", "application/json")
                .header(csrf.path("header").asString(), csrf.path("token").asString());
        if (method.equals("DELETE")) b.DELETE(); else b.GET();
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> apiWithBody(String method, String path, String body) throws Exception {
        JsonNode csrf = json.readTree(http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/me"))
                .header("Accept", "application/json").build(), HttpResponse.BodyHandlers.ofString()).body()).path("csrf");
        var b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).header("Accept", "application/json")
                .header("Content-Type", "application/json").header(csrf.path("header").asString(), csrf.path("token").asString())
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode terminalsListed(UUID conv) throws Exception {
        for (JsonNode c : json.readTree(api("GET", "/api/conversations").body())) {
            if (c.path("id").asString().equals(conv.toString())) return c.path("terminals");
        }
        throw new AssertionError("conversation not listed");
    }

    @Test
    void closingTheBrowserConnectionLeavesTheTerminalRunningAndAnExplicitCloseEndsIt() throws Exception {
        Fixture f = fixture("finn", "term-host-3");
        Term a = openTerm(f, f.conv().id());
        send(a.ws(), java.util.Map.of("t", "in", "data", "exec sleep 4242\n"));
        waitUntilRunning("[s]leep 4242", 1);
        a.ws().sendClose(WebSocket.NORMAL_CLOSURE, "reload"); // a reload: the page goes, the program must not
        Thread.sleep(2500);
        assertThat(running("[s]leep 4242")).as("still running after its page went away").isEqualTo(1);
        assertThat(terminalsListed(f.conv().id())).as("and listed, so a new page can find it").hasSize(1);

        // Closing it on purpose does end the program.
        Term again = attachTerm(f, f.conv().id(), a.id());
        next(again.in(), "opened");
        send(again.ws(), java.util.Map.of("t", "close"));
        assertThat(next(again.in(), "closed").path("reason").asString()).isNotBlank();
        waitUntilRunning("[s]leep 4242", 0);
        assertThat(terminalsListed(f.conv().id())).isEmpty();
        again.ws().sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }

    @Test
    void aConversationCanHaveSeveralTerminalsAndEachClosesOnItsOwn() throws Exception {
        Fixture f = fixture("ivy", "multi-ivy");
        Term one = openTerm(f, f.conv().id());
        Term two = openTerm(f, f.conv().id());
        assertThat(java.util.List.of(one.n(), two.n())).as("numbered in the order opened").containsExactly(1, 2);
        assertThat(one.id()).isNotEqualTo(two.id());
        send(one.ws(), java.util.Map.of("t", "in", "data", "echo first-$((6*7))\n"));
        send(two.ws(), java.util.Map.of("t", "in", "data", "echo second-$((6*7))\n"));
        String s1 = until(one.in(), one.screen(), "first-42");
        String s2 = until(two.in(), two.screen(), "second-42");
        assertThat(s1).as("each shows only its own output").doesNotContain("second-42");
        assertThat(s2).doesNotContain("first-42");
        assertThat(terminalsListed(f.conv().id()).findValuesAsString("id")).containsExactlyInAnyOrder(one.id(), two.id());

        // Closing one over the API (no socket needed) leaves the other working.
        assertThat(api("DELETE", "/api/conversations/" + f.conv().id() + "/terminals/" + one.id()).statusCode()).isEqualTo(204);
        assertThat(next(one.in(), "closed").path("reason").asString()).isNotBlank();
        assertThat(terminalsListed(f.conv().id()).findValuesAsString("id")).containsExactly(two.id());
        send(two.ws(), java.util.Map.of("t", "in", "data", "echo still-$((6*7))\n"));
        until(two.in(), two.screen(), "still-42");
        assertThat(api("DELETE", "/api/conversations/" + f.conv().id() + "/terminals/" + one.id()).statusCode()).as("already gone").isEqualTo(404);
        assertThat(api("DELETE", "/api/conversations/not-a-uuid/terminals/" + two.id()).statusCode()).isEqualTo(404);
        one.ws().sendClose(WebSocket.NORMAL_CLOSURE, "done");
        two.ws().sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }

    @Test
    void aNewPageSeesRecentOutputAgainAndReplacesTheOldPage() throws Exception {
        Fixture f = fixture("june", "multi-june");
        Term first = openTerm(f, f.conv().id());
        send(first.ws(), java.util.Map.of("t", "in", "data", "echo remembered-$((6*7))\n"));
        until(first.in(), first.screen(), "remembered-42");

        Term second = attachTerm(f, f.conv().id(), first.id());
        String replay = until(second.in(), second.screen(), "remembered-42");
        assertThat(replay).as("the recent output comes back").contains("remembered-42");
        assertThat(next(first.in(), "detached").path("reason").asString()).as("the old page is told").contains("another window");

        // Only the new page is connected: input from it works, and the old page gets nothing more.
        send(second.ws(), java.util.Map.of("t", "in", "data", "echo after-$((6*7))\n"));
        until(second.in(), second.screen(), "after-42");
        assertThat(first.in().stream().filter(m -> m.path("t").asString().equals("out")).count()).isZero();
        first.ws().sendClose(WebSocket.NORMAL_CLOSURE, "done");
        second.ws().sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }

    @Test
    void aTerminalCannotBeAttachedByAnotherUserOrAfterItEnded() throws Exception {
        Fixture owner = fixture("kit", "multi-kit");
        Term t = openTerm(owner, owner.conv().id());
        Fixture other = fixture("lou", "multi-lou");

        // Another user, naming the owner's conversation and the real terminal id: refused, and they see nothing of it.
        Term stolen = attachTerm(other, owner.conv().id(), t.id());
        assertThat(next(stolen.in(), "error").path("kind").asString()).isEqualTo("NO_ACCESS");
        // The same terminal id on their own conversation is no terminal at all.
        Term wrongConv = attachTerm(other, other.conv().id(), t.id());
        assertThat(next(wrongConv.in(), "error").path("message").asString()).contains("has ended");
        // Nor can they close it over the API.
        assertThat(api("DELETE", "/api/conversations/" + owner.conv().id() + "/terminals/" + t.id()).statusCode()).isEqualTo(404);
        assertThat(owner.cookie()).isNotBlank();

        Term gone = attachTerm(other, other.conv().id(), UUID.randomUUID().toString());
        assertThat(next(gone.in(), "error").path("message").asString()).contains("has ended");
        for (Term x : java.util.List.of(t, stolen, wrongConv, gone)) x.ws().sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }

    @Test
    void anUnattendedTerminalIsClosedButOneBeingWatchedIsNot() throws Exception {
        Fixture f = fixture("mo", "multi-mo");
        Term watched = openTerm(f, f.conv().id());
        Term abandoned = openTerm(f, f.conv().id());
        send(abandoned.ws(), java.util.Map.of("t", "in", "data", "exec sleep 5151\n"));
        waitUntilRunning("[s]leep 5151", 1);
        abandoned.ws().sendClose(WebSocket.NORMAL_CLOSURE, "tab closed");
        Thread.sleep(1500);

        Workspace workspace = sessions.workspaceOf(f.conv()).orElseThrow();
        assertThat(workspace.closeTerminalsDetachedBefore(java.time.Instant.now().plusSeconds(60))).as("only the unattended one").isEqualTo(1);
        waitUntilRunning("[s]leep 5151", 0);
        assertThat(workspace.terminalInfos()).extracting(Workspace.TerminalInfo::id).containsExactly(watched.id());
        watched.ws().sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }

    @Test
    void revokingAccessEndsEveryTerminalOfTheConversationAtOnce() throws Exception {
        Fixture f = fixture("nia", "multi-nia");
        Term a = openTerm(f, f.conv().id());
        Term b = openTerm(f, f.conv().id());
        send(a.ws(), java.util.Map.of("t", "in", "data", "exec sleep 6161\n"));
        waitUntilRunning("[s]leep 6161", 1);
        hosts.revoke(f.host().id(), f.userId(), "tester");
        assertThat(next(a.in(), "closed").path("reason").asString()).isNotBlank();
        assertThat(next(b.in(), "closed").path("reason").asString()).isNotBlank();
        waitUntilRunning("[s]leep 6161", 0);
        a.ws().sendClose(WebSocket.NORMAL_CLOSURE, "done");
        b.ws().sendClose(WebSocket.NORMAL_CLOSURE, "done");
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

    /** The same user on a second host (the same container, registered under another name), with a chat there. */
    private Conversation secondHost(Fixture f, String hostName) throws Exception {
        var scanned = connector.scan("127.0.0.1", target.getMappedPort(22), "tester");
        Host other = hosts.add(hostName, "127.0.0.1", target.getMappedPort(22), null, scanned.key(), scanned.fingerprint());
        hosts.addAccount(other.id(), "tester");
        hosts.grant(other.id(), f.userId(), "tester");
        String pub = connector.publicKeyFor(other, f.userId());
        target.execInContainer("sh", "-c", "echo '" + pub + "' >> /home/tester/.ssh/authorized_keys");
        return conversations.save(new Conversation(f.userId(), other.id(), "tester", "t"));
    }

    @Test
    void theNumberOfTerminalsIsCappedPerHostAccountAndPerUser() throws Exception {
        // The test settings are 3 per host account and 5 per user (the defaults are 4 and 8).
        Fixture f = fixture("hana", "term-host-5");
        Conversation sameAccount = conversations.save(new Conversation(f.userId(), f.host().id(), "tester", "another chat"));
        Conversation elsewhere = secondHost(f, "term-host-5b");
        var open = new java.util.ArrayList<Term>();
        try {
            for (int i = 0; i < 3; i++) open.add(openTerm(f, f.conv().id()));
            // Another chat on the same host account shares the cap: terminals belong to the account, not the chat.
            for (Conversation c : new Conversation[] {f.conv(), sameAccount}) {
                BlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
                WebSocket w = open("/ws/terminal", f.cookie(), "http://localhost:" + port, in);
                send(w, java.util.Map.of("t", "open", "conv", c.id().toString(), "cols", 80, "rows", 24));
                assertThat(next(in, "error").path("message").asString()).contains("already 3 terminals open");
                w.sendClose(WebSocket.NORMAL_CLOSURE, "done");
            }

            open.add(openTerm(f, elsewhere.id()));
            open.add(openTerm(f, elsewhere.id())); // 5 in all: the user's limit
            BlockingQueue<JsonNode> in2 = new LinkedBlockingQueue<>();
            WebSocket w2 = open("/ws/terminal", f.cookie(), "http://localhost:" + port, in2);
            send(w2, java.util.Map.of("t", "open", "conv", elsewhere.id().toString(), "cols", 80, "rows", 24));
            assertThat(next(in2, "error").path("message").asString()).contains("Too many terminals");
            w2.sendClose(WebSocket.NORMAL_CLOSURE, "done");

            // Closing one makes room again.
            assertThat(api("DELETE", "/api/conversations/" + elsewhere.id() + "/terminals/" + open.get(4).id()).statusCode()).isEqualTo(204);
            open.add(openTerm(f, elsewhere.id()));
        } finally {
            open.forEach(x -> x.ws().sendClose(WebSocket.NORMAL_CLOSURE, "done"));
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

    @Test
    void terminalsBelongToTheHostAccountSoClosingTheChatTheyWereOpenedFromLeavesThemAlone() throws Exception {
        Fixture f = fixture("ivo", "multi-ivo");
        Conversation other = conversations.save(new Conversation(f.userId(), f.host().id(), "tester", "second chat"));
        Term t = openTerm(f, f.conv().id());
        send(t.ws(), java.util.Map.of("t", "in", "data", "exec sleep 6161\n"));
        waitUntilRunning("[s]leep 6161", 1);

        assertThat(terminalsListed(other.id())).as("seen from the other chat on the same host account").hasSize(1);
        assertThat(terminalsListed(f.conv().id())).hasSize(1);

        sessions.closeConversation(f.conv().id()); // what closing the chat does to its shell
        waitUntilRunning("[s]leep 6161", 1);
        assertThat(terminalsListed(other.id())).as("still there after its chat went away").hasSize(1);

        assertThat(api("DELETE", "/api/conversations/" + other.id() + "/terminals/" + t.id()).statusCode())
                .as("and closable through the other chat").isEqualTo(204);
        waitUntilRunning("[s]leep 6161", 0);
        t.ws().sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }

    @Test
    void aTerminalCanBeNamedButOnlyWithOneLineOfPlainText() throws Exception {
        Fixture f = fixture("jem", "multi-jem");
        Term t = openTerm(f, f.conv().id());
        String path = "/api/conversations/" + f.conv().id() + "/terminals/" + t.id();
        assertThat(terminalsListed(f.conv().id()).get(0).path("name").asString()).isEmpty();
        assertThat(apiWithBody("PATCH", path, "{\"name\":\"  build  \"}").statusCode()).isEqualTo(204);
        assertThat(terminalsListed(f.conv().id()).get(0).path("name").asString()).isEqualTo("build");
        for (String bad : new String[] {"x".repeat(41), "two\\nlines", "bell\\u0007"}) {
            assertThat(apiWithBody("PATCH", path, "{\"name\":\"" + bad + "\"}").statusCode()).as(bad).isEqualTo(400);
        }
        assertThat(terminalsListed(f.conv().id()).get(0).path("name").asString()).as("a refused name changes nothing").isEqualTo("build");
        assertThat(apiWithBody("PATCH", path, "{\"name\":\"\"}").statusCode()).as("blank clears it").isEqualTo(204);
        assertThat(terminalsListed(f.conv().id()).get(0).path("name").asString()).isEmpty();
        assertThat(apiWithBody("PATCH", "/api/conversations/" + f.conv().id() + "/terminals/nope", "{\"name\":\"x\"}").statusCode()).isEqualTo(404);
        t.ws().sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }

    @Test
    void aTerminalOpenedForOneProgramClosesItselfWhenTheProgramEndsWellButStaysWhenItFails() throws Exception {
        Fixture f = fixture("kai", "multi-kai");

        BlockingQueue<JsonNode> in = new LinkedBlockingQueue<>();
        WebSocket ws = open("/ws/terminal", f.cookie(), "http://localhost:" + port, in);
        send(ws, java.util.Map.of("t", "open", "conv", f.conv().id().toString(), "cols", 80, "rows", 24, "command", "echo auto-ok", "autoExit", true));
        JsonNode closed = next(in, "closed");
        assertThat(closed.path("exited").asBoolean()).as("it ended because its shell exited").isTrue();
        assertThat(terminalsListed(f.conv().id())).as("and it is gone from the list").isEmpty();
        ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");

        BlockingQueue<JsonNode> in2 = new LinkedBlockingQueue<>();
        WebSocket ws2 = open("/ws/terminal", f.cookie(), "http://localhost:" + port, in2);
        send(ws2, java.util.Map.of("t", "open", "conv", f.conv().id().toString(), "cols", 80, "rows", 24, "command", "false", "autoExit", true));
        String id = next(in2, "opened").path("id").asString();
        Thread.sleep(2500);
        assertThat(terminalsListed(f.conv().id())).as("a failed program leaves the terminal for the error to be read").extracting(n -> n.path("id").asString()).containsExactly(id);
        assertThat(api("DELETE", "/api/conversations/" + f.conv().id() + "/terminals/" + id).statusCode()).isEqualTo(204);
        ws2.sendClose(WebSocket.NORMAL_CLOSURE, "done");

        BlockingQueue<JsonNode> in3 = new LinkedBlockingQueue<>();
        WebSocket ws3 = open("/ws/terminal", f.cookie(), "http://localhost:" + port, in3);
        send(ws3, java.util.Map.of("t", "open", "conv", f.conv().id().toString(), "cols", 80, "rows", 24, "command", "echo kept"));
        String kept = next(in3, "opened").path("id").asString();
        Thread.sleep(1500);
        assertThat(terminalsListed(f.conv().id())).as("without autoExit it is left open").extracting(n -> n.path("id").asString()).containsExactly(kept);
        assertThat(api("DELETE", "/api/conversations/" + f.conv().id() + "/terminals/" + kept).statusCode()).isEqualTo(204);
        ws3.sendClose(WebSocket.NORMAL_CLOSURE, "done");
    }
}
