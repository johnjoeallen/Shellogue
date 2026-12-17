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

    private final JsonMapper json = JsonMapper.builder().build();
    private final CookieManager cookies = new CookieManager();
    private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).followRedirects(HttpClient.Redirect.NEVER).build();

    private String signIn(String user, String password) throws Exception {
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
        var b = http.newWebSocketBuilder();
        if (cookie != null) b.header("Cookie", cookie);
        if (origin != null) b.header("Origin", origin);
        return b.buildAsync(URI.create("ws://localhost:" + port + "/ws/shell"), new WebSocket.Listener() {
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
}
