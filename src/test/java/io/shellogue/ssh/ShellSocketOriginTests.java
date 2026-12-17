package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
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
import org.testcontainers.postgresql.PostgreSQLContainer;

import io.shellogue.auth.AccountService;

/** The configured origin allow-list: listed origins may open the shell socket, every other site is still refused. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ShellSocketOriginTests {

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

    @AfterAll
    static void stop() { POSTGRES.stop(); }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        r.add("spring.datasource.username", POSTGRES::getUsername);
        r.add("spring.datasource.password", POSTGRES::getPassword);
        r.add("shellogue.bootstrap.default-admin", () -> "false");
        r.add("server.servlet.session.cookie.secure", () -> "false");
        r.add("shellogue.allowed-origins", () -> "https://*.apps.zone.test, https://*.dev.zone.test");
    }

    @LocalServerPort int port;
    @Autowired AccountService accounts;

    private final CookieManager cookies = new CookieManager();
    private final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).followRedirects(HttpClient.Redirect.NEVER).build();

    private String signIn(String user, String password) throws Exception {
        String page = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/login")).build(), HttpResponse.BodyHandlers.ofString()).body();
        Matcher m = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(page);
        assertThat(m.find()).isTrue();
        http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("username=" + user + "&password=" + password + "&_csrf=" + m.group(1))).build(), HttpResponse.BodyHandlers.ofString());
        return cookies.getCookieStore().getCookies().stream().map(c -> c.getName() + "=" + c.getValue()).reduce((a, b) -> a + "; " + b).orElseThrow();
    }

    private WebSocket open(String cookie, String origin) throws Exception {
        return http.newWebSocketBuilder().header("Cookie", cookie).header("Origin", origin)
                .buildAsync(URI.create("ws://localhost:" + port + "/ws/shell"), new WebSocket.Listener() { }).get(10, TimeUnit.SECONDS);
    }

    @Test
    void listedOriginsConnectAndOtherSitesStillDoNot() throws Exception {
        var created = accounts.createUser("dave", "dave@example.com", false);
        assertThat(accounts.changeCredentials("dave", created.temporaryPassword(), "", "a long dave passphrase", "a long dave passphrase")).isNull();
        String cookie = signIn("dave", "a long dave passphrase");

        // The proxy's public host differs from the host the app sees; the listed zone origins are accepted.
        open(cookie, "https://shellogue-pr-2.apps.zone.test").sendClose(WebSocket.NORMAL_CLOSURE, "ok");
        open(cookie, "https://shellogue.dev.zone.test").sendClose(WebSocket.NORMAL_CLOSURE, "ok");

        assertThatThrownBy(() -> open(cookie, "https://evil.example")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> open(cookie, "https://apps.zone.test.evil.example")).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> open(cookie, "http://shellogue-pr-2.apps.zone.test")).as("wrong scheme").isInstanceOf(Exception.class);
    }
}
