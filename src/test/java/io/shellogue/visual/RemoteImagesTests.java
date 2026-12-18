package io.shellogue.visual;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.function.Function;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

/**
 * The image fetcher against a real TLS server on this machine. The names images.test, other.test and intranet.test are
 * answered by a test resolver; the address policy is the real one except that loopback (where the test server is) is allowed.
 */
class RemoteImagesTests {

    static HttpsServer server;
    static SSLContext ssl;
    static int port;
    static final byte[] PNG = DataImageTests.image("png", 30, 20);

    static final Map<String, String> DNS = Map.of(
            "images.test", "127.0.0.1", "other.test", "127.0.0.1", "intranet.test", "10.0.0.5",
            "metadata.test", "169.254.169.254", "mapped.test", "::ffff:10.1.2.3", "wrong.test", "127.0.0.1");

    static final RemoteImages.Lookup RESOLVER = host -> {
        String ip = DNS.get(host);
        if (ip == null) throw new java.net.UnknownHostException(host);
        return new InetAddress[] {InetAddress.getByName(ip)};
    };

    /** The real policy, except that this machine's own loopback is where the test server listens. */
    static final Function<InetAddress, String> POLICY = a -> a.isLoopbackAddress() ? null : PublicAddress.refusal(a);

    @BeforeAll
    static void start() throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = RemoteImagesTests.class.getResourceAsStream("/image-host.p12")) { ks.load(in, "changeit".toCharArray()); }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ks);
        ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);

        server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(ssl));
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/ok.png", x -> send(x, 200, "image/png", PNG));
        server.createContext("/lies.png", x -> send(x, 200, "image/svg+xml", PNG)); // the host's content type is not trusted
        server.createContext("/page.html", x -> send(x, 200, "image/png", "<html><script>alert(1)</script></html>".getBytes()));
        server.createContext("/pic.svg", x -> send(x, 200, "image/svg+xml", "<svg xmlns='http://www.w3.org/2000/svg' onload='alert(1)'/>".getBytes()));
        server.createContext("/big.png", x -> send(x, 200, "image/png", new byte[3 * 1024 * 1024]));
        server.createContext("/huge-pixels.png", x -> send(x, 200, "image/png", DataImageTests.image("png", 9000, 10)));
        server.createContext("/missing", x -> send(x, 404, "text/plain", "no".getBytes()));
        server.createContext("/slow.png", x -> { try { Thread.sleep(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } send(x, 200, "image/png", PNG); });
        server.createContext("/redir-ok", x -> redirect(x, "/ok.png"));
        server.createContext("/redir-other", x -> redirect(x, "https://other.test:" + port + "/ok.png"));
        server.createContext("/redir-private", x -> redirect(x, "https://intranet.test:" + port + "/ok.png"));
        server.createContext("/redir-http", x -> redirect(x, "http://images.test/ok.png"));
        server.createContext("/redir-loop", x -> redirect(x, "/redir-loop"));
        server.createContext("/redir-none", x -> send(x, 302, "text/plain", new byte[0]));
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterAll
    static void stop() { server.stop(0); }

    static void send(HttpExchange x, int code, String type, byte[] body) throws IOException {
        x.getResponseHeaders().add("Content-Type", type);
        x.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
        if (body.length > 0) x.getResponseBody().write(body);
        x.close();
    }

    static void redirect(HttpExchange x, String to) throws IOException {
        x.getResponseHeaders().add("Location", to);
        x.sendResponseHeaders(302, -1);
        x.close();
    }

    RemoteImages images() { return new RemoteImages(true, 1024 * 1024, Duration.ofSeconds(2), 4, port, RESOLVER, POLICY, ssl); }

    String url(String host, String path) { return "https://" + host + ":" + port + path; }

    private static RemoteImages.Kind kindOf(Runnable r) {
        try {
            r.run();
        } catch (RemoteImages.Failure f) {
            return f.kind();
        }
        return null;
    }

    @Test
    void anImageIsFetchedAndWhatItReallyIsIsReported() {
        RemoteImages.Image image = images().fetch(url("images.test", "/ok.png"));
        assertThat(image.type()).isEqualTo("png");
        assertThat(image.bytes()).isEqualTo(PNG);
        assertThat(images().fetch(url("images.test", "/lies.png")).type()).as("the content type is ignored").isEqualTo("png");
    }

    @Test
    void whenItIsOffNothingIsFetched() {
        RemoteImages off = new RemoteImages(false, 1024 * 1024, Duration.ofSeconds(2), 4, port, RESOLVER, POLICY, ssl);
        assertThat(kindOf(() -> off.fetch(url("images.test", "/ok.png")))).isEqualTo(RemoteImages.Kind.DISABLED);
    }

    @Test
    void notAnImageIsRefusedWhateverItClaimsToBe() {
        assertThat(kindOf(() -> images().fetch(url("images.test", "/page.html")))).isEqualTo(RemoteImages.Kind.NOT_AN_IMAGE);
        assertThat(kindOf(() -> images().fetch(url("images.test", "/pic.svg")))).isEqualTo(RemoteImages.Kind.NOT_AN_IMAGE);
    }

    @Test
    void tooBigInBytesOrInPixelsIsRefused() {
        assertThat(kindOf(() -> images().fetch(url("images.test", "/big.png")))).isEqualTo(RemoteImages.Kind.TOO_LARGE);
        assertThat(kindOf(() -> images().fetch(url("images.test", "/huge-pixels.png")))).isEqualTo(RemoteImages.Kind.TOO_LARGE);
    }

    @Test
    void aMissingImageASlowHostAndABrokenRedirectAreOrdinaryFailures() {
        assertThat(kindOf(() -> images().fetch(url("images.test", "/missing")))).isEqualTo(RemoteImages.Kind.UNAVAILABLE);
        assertThat(kindOf(() -> images().fetch(url("images.test", "/slow.png")))).isEqualTo(RemoteImages.Kind.UNAVAILABLE);
        assertThat(kindOf(() -> images().fetch(url("images.test", "/redir-none")))).isEqualTo(RemoteImages.Kind.UNAVAILABLE);
        assertThat(kindOf(() -> images().fetch(url("nowhere.test", "/ok.png")))).isEqualTo(RemoteImages.Kind.UNAVAILABLE);
    }

    @Test
    void redirectsAreFollowedAndEachOneIsCheckedLikeTheFirstAddress() {
        assertThat(images().fetch(url("images.test", "/redir-ok")).type()).isEqualTo("png");
        assertThat(images().fetch(url("images.test", "/redir-other")).type()).isEqualTo("png");
        assertThat(kindOf(() -> images().fetch(url("images.test", "/redir-private")))).as("a redirect into a private address").isEqualTo(RemoteImages.Kind.REFUSED);
        assertThat(kindOf(() -> images().fetch(url("images.test", "/redir-http")))).as("a redirect to plain http").isEqualTo(RemoteImages.Kind.BAD_REQUEST);
        assertThat(kindOf(() -> images().fetch(url("images.test", "/redir-loop")))).as("a redirect loop").isEqualTo(RemoteImages.Kind.UNAVAILABLE);
    }

    @Test
    void aNameThatResolvesToAPrivateOrMetadataAddressIsRefusedBeforeAnyConnection() {
        RemoteImages i = images();
        assertThat(kindOf(() -> i.fetch(url("intranet.test", "/ok.png")))).isEqualTo(RemoteImages.Kind.REFUSED);
        assertThatThrownBy(() -> i.fetch(url("intranet.test", "/ok.png"))).hasMessageContaining("private");
        assertThat(kindOf(() -> i.fetch(url("metadata.test", "/ok.png")))).isEqualTo(RemoteImages.Kind.REFUSED);
        assertThat(kindOf(() -> i.fetch(url("mapped.test", "/ok.png")))).as("an IPv4 address inside an IPv6 one").isEqualTo(RemoteImages.Kind.REFUSED);
    }

    @Test
    void theNameIsResolvedOnceAndTheConnectionGoesToTheAddressThatWasChecked() {
        java.util.concurrent.atomic.AtomicInteger lookups = new java.util.concurrent.atomic.AtomicInteger();
        RemoteImages once = new RemoteImages(true, 1024 * 1024, Duration.ofSeconds(2), 4, port, host -> { lookups.incrementAndGet(); return RESOLVER.resolve(host); }, POLICY, ssl);
        assertThat(once.fetch(url("images.test", "/ok.png")).type()).isEqualTo("png");
        assertThat(lookups.get()).as("one lookup for one connection: nothing resolves the name again after the check").isEqualTo(1);
    }

    @Test
    void theRealPolicyRefusesLoopbackToo() {
        RemoteImages strict = new RemoteImages(true, 1024 * 1024, Duration.ofSeconds(2), 4, port, RESOLVER, PublicAddress::refusal, ssl);
        assertThat(kindOf(() -> strict.fetch(url("images.test", "/ok.png")))).isEqualTo(RemoteImages.Kind.REFUSED);
    }

    @Test
    void aCertificateForTheWrongNameIsRefused() {
        assertThat(kindOf(() -> images().fetch(url("wrong.test", "/ok.png")))).isEqualTo(RemoteImages.Kind.UNAVAILABLE);
    }

    @Test
    void addressesThatAreNotPlainHttpsHostNamesNeverReachTheNetwork() {
        RemoteImages i = new RemoteImages(true, 1024 * 1024, Duration.ofSeconds(2), 4, 443, host -> { throw new AssertionError("resolved " + host); }, POLICY, ssl);
        for (String bad : new String[] {
                "http://example.com/a.png", "ftp://example.com/a.png", "file:///etc/passwd", "javascript:alert(1)", "data:image/png;base64,AAAA", "//example.com/a.png",
                "https://127.0.0.1/a.png", "https://[::1]/a.png", "https://10.0.0.1/a.png", "https://2130706433/a.png", "https://0x7f.1/a.png", "https://localhost/a.png",
                "https://intranet/a.png", "https://example.com:8443/a.png", "https://example.com:22/a.png", "https://user:pass@example.com/a.png", "https://user@example.com/a.png",
                "https://example.com/a b.png", "https://example.com\\@evil.com/a.png", "https://exa mple.com/a.png", "", "   ", "https://", "https:///a.png",
                "https://example.com/" + "a".repeat(2100)}) {
            assertThat(kindOf(() -> i.fetch(bad))).as(bad).isEqualTo(RemoteImages.Kind.BAD_REQUEST);
        }
        assertThat(kindOf(() -> i.fetch(null))).isEqualTo(RemoteImages.Kind.BAD_REQUEST);
    }

    @Test
    void theHostIsWhatIsShownAndAudited() {
        assertThat(RemoteImages.hostOf("https://Raw.Example.com/secret/path?token=abc")).isEqualTo("raw.example.com");
        assertThat(RemoteImages.hostOf("not a url")).isEmpty();
    }
}
