package io.shellogue.visual;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.IDN;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.function.Function;
import java.util.regex.Pattern;

import javax.net.ssl.SSLContext;

import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.SSLConnectionSocketFactoryBuilder;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Fetches a remote image for a markdown document, on behalf of a person who asked for it. Off unless an administrator
 * turns it on, because it makes this server contact addresses a file chose. What keeps that safe:
 * <ul>
 *   <li>https only, the standard port, no user name or password in the address, and a real host name (never an IP);</li>
 *   <li>the name is resolved once, every address must be a public one ({@link PublicAddress}), and the connection is made to
 *       the address that was checked, so DNS cannot send it somewhere else between the check and the connection;</li>
 *   <li>redirects are followed by hand (at most three), each one checked like the first address;</li>
 *   <li>no cookies, no credentials, no referrer, a generic User-Agent; a small size cap and a time cap;</li>
 *   <li>what comes back must really be a PNG, JPEG, GIF or WebP ({@link DataImage#sniff}): the host's content type is not
 *       trusted, and SVG, HTML and everything else is refused.</li>
 * </ul>
 */
@Service
public class RemoteImages {

    public enum Kind { DISABLED, BAD_REQUEST, REFUSED, UNAVAILABLE, TOO_LARGE, NOT_AN_IMAGE, BUSY }

    /** A failure with a message fit to show the person who asked. */
    public static class Failure extends RuntimeException {
        private final Kind kind;
        Failure(Kind kind, String message) { super(message); this.kind = kind; }
        public Kind kind() { return kind; }
    }

    public record Image(byte[] bytes, String type) { }

    /** Thrown by the resolver for an address that is not allowed, so it can be told apart from a name that does not exist. */
    private static final class Refused extends UnknownHostException {
        Refused(String message) { super(message); }
    }

    static final int MAX_REDIRECTS = 3;
    static final int MAX_SIDE = 8192;
    static final long MAX_PIXELS = 16_000_000L;
    private static final int MAX_URL = 2000;
    private static final Pattern HOST = Pattern.compile("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$");
    private static final Pattern TLD = Pattern.compile("^[a-z][a-z0-9-]*$");

    private final boolean enabled;
    private final int maxBytes;
    private final Duration timeout;
    private final int httpsPort;
    private final Lookup resolver;
    private final Function<InetAddress, String> refusal;
    private final SSLContext ssl;
    private final Semaphore slots;
    private volatile CloseableHttpClient client;

    @org.springframework.beans.factory.annotation.Autowired
    public RemoteImages(@Value("${shellogue.images.proxy:false}") boolean enabled,
                        @Value("${shellogue.images.max-bytes:2097152}") int maxBytes,
                        @Value("${shellogue.images.timeout:8s}") Duration timeout,
                        @Value("${shellogue.images.concurrency:4}") int concurrency) {
        this(enabled, maxBytes, timeout, concurrency, 443, InetAddress::getAllByName, PublicAddress::refusal, null);
    }

    /** For tests: the resolver, the address policy, the port and the trusted certificates can be replaced. */
    RemoteImages(boolean enabled, int maxBytes, Duration timeout, int concurrency, int httpsPort,
                 Lookup resolver, Function<InetAddress, String> refusal, SSLContext ssl) {
        this.enabled = enabled;
        this.maxBytes = Math.max(1024, maxBytes);
        this.timeout = timeout;
        this.httpsPort = httpsPort;
        this.resolver = resolver;
        this.refusal = refusal;
        this.ssl = ssl;
        this.slots = new Semaphore(Math.max(1, concurrency));
    }

    public boolean enabled() { return enabled; }

    /** Name to addresses; the real one is {@link InetAddress#getAllByName}. */
    @FunctionalInterface
    interface Lookup {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    /** The host an address names, for showing and auditing: never the path or query, which may carry something private. */
    public static String hostOf(String url) {
        try {
            String h = URI.create(url.strip()).getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** The address as it will be requested, or a {@link Failure} saying why it may not be. */
    URI parse(String raw) {
        if (raw == null) throw bad("There is no image address.");
        String u = raw.strip();
        if (u.isEmpty() || u.length() > MAX_URL) throw bad("That image address is not usable.");
        for (int i = 0; i < u.length(); i++) {
            char c = u.charAt(i);
            if (c <= ' ' || c == 0x7f || c == '\\' || c == '<' || c == '>' || c == '"' || c > 0x7e) throw bad("That image address is not usable.");
        }
        URI uri;
        try {
            uri = new URI(u);
        } catch (java.net.URISyntaxException e) {
            throw bad("That image address is not usable.");
        }
        if (uri.getScheme() == null || !uri.getScheme().equalsIgnoreCase("https")) throw bad("Only https images can be loaded.");
        if (uri.getRawUserInfo() != null) throw bad("That image address has a user name in it.");
        String host = uri.getHost();
        if (host == null || host.isEmpty()) throw bad("That image address has no host.");
        host = host.toLowerCase(Locale.ROOT);
        String ascii;
        try {
            ascii = IDN.toASCII(host);
        } catch (IllegalArgumentException e) {
            throw bad("That image address is not usable.");
        }
        String last = ascii.substring(ascii.lastIndexOf('.') + 1);
        if (!HOST.matcher(ascii).matches() || !TLD.matcher(last).matches()) throw bad("Images can only be loaded from a host name, not an address.");
        if (uri.getPort() != -1 && uri.getPort() != httpsPort) throw bad("Only the standard https port is allowed.");
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
        String authority = ascii + (uri.getPort() == -1 || uri.getPort() == 443 ? "" : ":" + uri.getPort());
        return URI.create("https://" + authority + path + query);
    }

    private static Failure bad(String message) { return new Failure(Kind.BAD_REQUEST, message); }

    public Image fetch(String url) {
        if (!enabled) throw new Failure(Kind.DISABLED, "Remote images are turned off on this server.");
        URI current = parse(url);
        if (!slots.tryAcquire()) throw new Failure(Kind.BUSY, "Too many images are being fetched. Try again in a moment.");
        try {
            long deadline = System.nanoTime() + timeout.multipliedBy(2).toNanos();
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                HttpGet get = new HttpGet(current);
                get.setHeader("User-Agent", "Shellogue-image-fetch");
                get.setHeader("Accept", "image/png,image/jpeg,image/gif,image/webp");
                Step step;
                try {
                    step = client().execute(get, response -> {
                        int code = response.getCode();
                        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                            Header location = response.getFirstHeader("Location");
                            EntityUtils.consumeQuietly(response.getEntity());
                            return new Step(null, location == null ? null : location.getValue());
                        }
                        if (code != 200) {
                            EntityUtils.consumeQuietly(response.getEntity());
                            throw new Failure(Kind.UNAVAILABLE, "The image host answered with " + code + ".");
                        }
                        return new Step(read(response.getEntity(), deadline), null);
                    });
                } catch (Failure f) {
                    throw f;
                } catch (IOException e) {
                    throw translate(e);
                }
                if (step.body() != null) return check(step.body());
                if (step.redirect() == null) throw new Failure(Kind.UNAVAILABLE, "The image host redirected without saying where.");
                current = parse(current.resolve(step.redirect()).toString()); // the next address is checked like the first
            }
            throw new Failure(Kind.UNAVAILABLE, "The image address redirects too many times.");
        } finally {
            slots.release();
        }
    }

    private record Step(byte[] body, String redirect) { }

    private byte[] read(HttpEntity entity, long deadline) throws IOException {
        if (entity == null) throw new Failure(Kind.UNAVAILABLE, "The image host sent nothing.");
        if (entity.getContentLength() > maxBytes) throw new Failure(Kind.TOO_LARGE, "That image is larger than " + maxBytes / 1024 + " KiB.");
        try (InputStream in = entity.getContent()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > maxBytes) throw new Failure(Kind.TOO_LARGE, "That image is larger than " + maxBytes / 1024 + " KiB.");
                if (System.nanoTime() > deadline) throw new Failure(Kind.UNAVAILABLE, "The image host was too slow.");
            }
            return out.toByteArray();
        }
    }

    private Image check(byte[] bytes) {
        DataImage.Detected d = DataImage.sniff(bytes);
        if (d == null) throw new Failure(Kind.NOT_AN_IMAGE, "That is not a PNG, JPEG, GIF or WebP image.");
        if (!DataImage.within(d, MAX_SIDE, MAX_PIXELS)) throw new Failure(Kind.TOO_LARGE, "That image has too many pixels.");
        return new Image(bytes, d.type());
    }

    private static Failure translate(IOException e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof Refused r) return new Failure(Kind.REFUSED, "That host is not allowed: " + r.getMessage());
            if (t instanceof UnknownHostException) return new Failure(Kind.UNAVAILABLE, "That host could not be found.");
            if (t instanceof javax.net.ssl.SSLException) return new Failure(Kind.UNAVAILABLE, "The secure connection to that host failed.");
            if (t instanceof java.net.SocketTimeoutException || t instanceof org.apache.hc.core5.util.TimeoutValueException) return new Failure(Kind.UNAVAILABLE, "The image host did not answer in time.");
        }
        return new Failure(Kind.UNAVAILABLE, "The image could not be fetched.");
    }

    private CloseableHttpClient client() {
        CloseableHttpClient c = client;
        if (c == null) {
            synchronized (this) {
                if (client == null) client = build();
                c = client;
            }
        }
        return c;
    }

    private CloseableHttpClient build() {
        DnsResolver dns = new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                InetAddress[] all = resolver.resolve(host);
                for (InetAddress a : all) {
                    String why = refusal.apply(a);
                    if (why != null) throw new Refused(host + " is " + why);
                }
                return all;
            }

            @Override
            public String resolveCanonicalHostname(String host) { return host; }
        };
        PoolingHttpClientConnectionManagerBuilder cm = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(dns)
                .setMaxConnTotal(8)
                .setMaxConnPerRoute(2)
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofSeconds(4))
                        .setSocketTimeout(Timeout.ofMilliseconds(timeout.toMillis()))
                        .setTimeToLive(TimeValue.ofSeconds(30))
                        .build());
        if (ssl != null) cm.setSSLSocketFactory(SSLConnectionSocketFactoryBuilder.create().setSslContext(ssl).build());
        PoolingHttpClientConnectionManager pool = cm.build();
        return HttpClients.custom()
                .setConnectionManager(pool)
                .disableRedirectHandling()
                .disableCookieManagement()
                .disableAuthCaching()
                .disableAutomaticRetries()
                .build();
    }
}
