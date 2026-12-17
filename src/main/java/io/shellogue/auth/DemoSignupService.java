package io.shellogue.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Anyone can ask for a demo with just an email address. The account does not exist until the emailed link is used,
 * and then it lives for a fixed time. Built to be abused safely:
 * <ul>
 *   <li>The answer to a request is always the same, so the form cannot be used to find out who has an account.</li>
 *   <li>An address that belongs to a real account is never touched, and gets no mail.</li>
 *   <li>An address with a live demo gets a fresh link back into it (good until the demo ends) instead of a second account.</li>
 *   <li>Requests are limited per address, per email address, per day overall, and by how many demo accounts exist.</li>
 *   <li>Opening a link only checks it; a button press uses it, so mail scanners that fetch links do not start a demo.</li>
 *   <li>The link lasts as long as the demo: the first press creates the account, later presses sign in to that same
 *       account (without extending it), and the link stops working when the account ends.</li>
 * </ul>
 */
@Service
@ConditionalOnProperty(name = {"shellogue.demo.enabled", "shellogue.demo.signup"}, havingValue = "true")
public class DemoSignupService {

    private static final Logger log = LoggerFactory.getLogger(DemoSignupService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final AppUserRepository users;
    private final AccountService accounts;
    private final LoginLinkService links;
    private final Mailer mailer;
    private final AuditService audit;
    private final int linkMinutes;
    private final Duration accountLife;
    private final int maxAccounts;
    private final RateLimiter perAddress;
    private final RateLimiter perEmail = new RateLimiter(3, Duration.ofHours(1));
    private final RateLimiter perDay;
    private final ExecutorService mailQueue = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "demo-mail");
        t.setDaemon(true);
        return t;
    });

    DemoSignupService(JdbcTemplate jdbc, AppUserRepository users, AccountService accounts, LoginLinkService links, Mailer mailer,
                      AuditService audit,
                      @Value("${shellogue.mail.link-minutes:15}") int linkMinutes,
                      @Value("${shellogue.demo.account-hours:24}") int accountHours,
                      @Value("${shellogue.demo.max-accounts:0}") int maxAccounts,
                      @Value("${shellogue.demo.max-requests-per-ip:5}") int maxPerAddress,
                      @Value("${shellogue.demo.max-mails-per-day:200}") int maxMailsPerDay) {
        this.jdbc = jdbc;
        this.users = users;
        this.accounts = accounts;
        this.links = links;
        this.mailer = mailer;
        this.audit = audit;
        this.linkMinutes = linkMinutes;
        this.accountLife = Duration.ofHours(accountHours);
        this.maxAccounts = maxAccounts;
        this.perAddress = new RateLimiter(maxPerAddress, Duration.ofHours(1));
        this.perDay = new RateLimiter(maxMailsPerDay, Duration.ofDays(1));
    }

    public int linkMinutes() { return linkMinutes; }
    public long accountHours() { return accountLife.toHours(); }
    public boolean mailEnabled() { return mailer.enabled(); }

    /**
     * True when a configured cap on live demo accounts has been reached. By default there is no cap: accounts are cheap,
     * and the real limit is the number of machines (people wait for one). Safe to show: it says nothing about any person.
     */
    public boolean full() { return maxAccounts > 0 && users.countByDemoTrueAndExpiresAtAfter(Instant.now()) >= maxAccounts; }

    /** Handles a request. Never reveals anything about the address. */
    public void request(String email, String baseUrl, String ip) {
        String mail = AccountService.normaliseEmail(email);
        String who = mail.isEmpty() ? "anonymous" : mail.length() > 100 ? mail.substring(0, 100) : mail;
        if (!mailer.enabled()) { audit.recordQuietly(who, "demo.request.refused", "", "email is not configured", ip); return; }
        if (!AccountService.validEmail(mail)) { audit.recordQuietly(who, "demo.request.refused", "", "not an email address", ip); return; }
        if (!perAddress.tryAcquire("ip:" + ip)) { audit.recordQuietly(who, "demo.request.refused", "", "too many requests from this address", ip); return; }
        if (!perEmail.tryAcquire("e:" + mail.toLowerCase())) { audit.recordQuietly(who, "demo.request.refused", "", "too many requests for this email address", ip); return; }

        Optional<AppUser> existing = users.findByEmailIgnoreCase(mail);
        if (existing.isPresent()) {
            AppUser u = existing.get();
            if (u.demo() && u.enabled() && u.expiresAt() != null) {
                // They already have a live demo: send a fresh link back into it rather than making a second one.
                if (!perDay.tryAcquire("all")) { audit.recordQuietly(who, "demo.request.refused", "", "daily email limit reached", ip); return; }
                sendLinkBackInto(u, mail, baseUrl);
                audit.recordQuietly(u.username(), "demo.request.existing", "", "sent a new link into the running demo", ip);
            } else if (u.demo() && u.enabled()) {
                // A demo account an administrator made (no end date, has a password): the ordinary sign-in link.
                links.request(mail, LoginLinkService.Purpose.LOGIN, baseUrl, ip);
                audit.recordQuietly(u.username(), "demo.request.existing", "", "sent a sign-in link", ip);
            } else {
                audit.recordQuietly(who, "demo.request.refused", "", u.demo() ? "an earlier demo for this address is still being removed" : "address belongs to an account", ip);
            }
            return;
        }
        if (full()) { audit.recordQuietly(who, "demo.request.refused", "", "demo accounts are at capacity", ip); return; }
        if (!perDay.tryAcquire("all")) { audit.recordQuietly(who, "demo.request.refused", "", "daily email limit reached", ip); return; }

        String token = newToken();
        jdbc.update("delete from demo_request where lower(email) = lower(?) and used_at is null", mail);
        jdbc.update("insert into demo_request (id, email, token_hash, expires_at) values (?,?,?, now() + (? * interval '1 second'))",
                UUID.randomUUID(), mail, hash(token), accountLife.toSeconds());
        audit.recordQuietly(who, "demo.request.sent", "", "valid " + accountLife.toHours() + " hours", ip);

        String link = baseUrl + "/demo/activate?token=" + token;
        String body = "Someone asked for a Shellogue demo with this email address. Open the link to start it:\n\n" + link + "\n\n"
                + "This is a demo of Shellogue, not a hosting service. Your demo lasts " + accountLife.toHours()
                + " hours from when you first open it, after which the machine and everything on it is deleted. "
                + "The link keeps working until then, so you can use it again to get back to your demo. "
                + "If this wasn't you, ignore this email: nothing is created unless the link is used.\n";
        mailQueue.submit(() -> {
            try {
                mailer.send(mail, "Your Shellogue demo", body);
            } catch (RuntimeException e) {
                log.warn("could not send the demo email: {}", e.toString());
            }
        });
    }

    /** A new link into a demo that is already running. It works until that demo ends, like the first one. */
    private void sendLinkBackInto(AppUser demo, String mail, String baseUrl) {
        String token = newToken();
        jdbc.update("insert into demo_request (id, email, token_hash, expires_at, used_at, user_id) values (?,?,?,?, now(), ?)",
                UUID.randomUUID(), mail, hash(token), java.sql.Timestamp.from(demo.expiresAt()), demo.id());
        String body = "Someone asked for a link back into the Shellogue demo started with this email address. Open it to go back:\n\n"
                + baseUrl + "/demo/activate?token=" + token + "\n\n"
                + "It keeps working until your demo ends (" + demo.expiresAt() + "), after which the machine and everything on it is deleted. "
                + "If this wasn't you, ignore this email.\n";
        mailQueue.submit(() -> {
            try {
                mailer.send(mail, "Back to your Shellogue demo", body);
            } catch (RuntimeException e) {
                log.warn("could not send the demo email: {}", e.toString());
            }
        });
    }

    /** What a link is: one that starts a demo, one that goes back to a running demo, one that has run out, or one we do not know. */
    public enum State { NEW, RETURNING, EXPIRED, UNKNOWN }

    /** {@code email} is where an expired link was sent (so it can be sent again); empty for the other states. */
    public record Lookup(State state, String email) {
        public boolean valid() { return state == State.NEW || state == State.RETURNING; }
        /** For showing: j***@example.com. */
        public String maskedEmail() { return mask(email); }
    }

    /** Whether the link is good, and for what. Changes nothing. */
    public Lookup lookup(String token) {
        if (token == null || token.isBlank()) return new Lookup(State.UNKNOWN, "");
        record Row(String email, UUID user, boolean live) { }
        List<Row> found = jdbc.query("select email, user_id, expires_at > now() from demo_request where token_hash = ?",
                (rs, i) -> new Row(rs.getString(1), (UUID) rs.getObject(2), rs.getBoolean(3)), hash(token));
        if (found.isEmpty()) return new Lookup(State.UNKNOWN, ""); // never existed, or long since deleted
        Row r = found.get(0);
        if (!r.live()) return new Lookup(State.EXPIRED, r.email());
        if (r.user() == null) return new Lookup(State.NEW, "");
        return liveDemo(r.user()).isPresent() ? new Lookup(State.RETURNING, "") : new Lookup(State.EXPIRED, r.email());
    }

    /** Sends another link to the address an expired link went to. Same limits as asking from scratch; nothing is revealed. */
    public void resend(String token, String baseUrl, String ip) {
        Lookup l = lookup(token);
        if (l.state() != State.EXPIRED) return;
        request(l.email(), baseUrl, ip);
    }

    static String mask(String email) {
        if (email == null) return "";
        int at = email.indexOf('@');
        if (at < 1) return "";
        return email.charAt(0) + "***" + email.substring(at);
    }

    private Optional<AppUser> liveDemo(UUID id) {
        return users.findById(id).filter(u -> u.demo() && u.enabled());
    }

    /**
     * Uses the link. The first press creates the account (exactly one caller can); later presses sign in to that same
     * account for as long as it lives, without extending it.
     */
    public Optional<AppUser> activate(String token, String ip) {
        if (token == null || token.isBlank()) return Optional.empty();
        String hash = hash(token);
        List<String> first = jdbc.queryForList("update demo_request set used_at = now() where token_hash = ? and used_at is null and expires_at > now() returning email",
                String.class, hash);
        if (first.isEmpty()) return again(hash, ip);
        String email = first.get(0);
        if (full()) {
            jdbc.update("update demo_request set used_at = null where token_hash = ?", hash); // not their fault: the link stays good
            audit.recordQuietly(email, "demo.activate.refused", "", "demo accounts are at capacity", ip);
            return Optional.empty();
        }
        try {
            AppUser u = accounts.createSelfServiceDemo(email, Instant.now().plus(accountLife));
            // From now on the link belongs to this account and ends with it.
            jdbc.update("update demo_request set user_id = ?, expires_at = ? where token_hash = ?", u.id(), java.sql.Timestamp.from(u.expiresAt()), hash);
            audit.recordQuietly(u.username(), "demo.activate", "", "expires " + u.expiresAt(), ip);
            return Optional.of(u);
        } catch (IllegalArgumentException e) {
            audit.recordQuietly(email, "demo.activate.refused", "", e.getMessage(), ip);
            return Optional.empty();
        }
    }

    /** A link that has started a demo that is still running. */
    private Optional<AppUser> again(String hash, String ip) {
        List<UUID> owner = jdbc.query("select user_id from demo_request where token_hash = ? and user_id is not null and expires_at > now()",
                (rs, i) -> (UUID) rs.getObject(1), hash);
        if (owner.isEmpty()) return Optional.empty();
        Optional<AppUser> u = liveDemo(owner.get(0));
        u.ifPresent(x -> audit.recordQuietly(x.username(), "demo.link.reused", "", "signed in again with the demo link", ip));
        return u;
    }

    @Scheduled(fixedDelayString = "PT1H")
    void purgeOldRequests() {
        jdbc.update("delete from demo_request where expires_at < now() - interval '1 day'");
    }

    private static String newToken() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
