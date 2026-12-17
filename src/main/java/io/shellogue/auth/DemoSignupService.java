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
 *   <li>An address with a live demo gets a sign-in link for it instead of a second account.</li>
 *   <li>Requests are limited per address, per email address, per day overall, and by how many demo accounts exist.</li>
 *   <li>Opening a link only checks it; a button press uses it up, so mail scanners that fetch links do not burn it.</li>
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
            if (u.demo() && u.enabled()) {
                // They already have a live demo: send them back into it rather than making a second one.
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
        jdbc.update("insert into demo_request (id, email, token_hash, expires_at) values (?,?,?, now() + (? * interval '1 minute'))",
                UUID.randomUUID(), mail, hash(token), linkMinutes);
        audit.recordQuietly(who, "demo.request.sent", "", "valid " + linkMinutes + " minutes", ip);

        String link = baseUrl + "/demo/activate?token=" + token;
        String body = "Someone asked for a Shellogue demo with this email address. Open the link to start it:\n\n" + link + "\n\n"
                + "This is a demo of Shellogue, not a hosting service. The link works once and expires in " + linkMinutes
                + " minutes. Your demo then lasts " + accountLife.toHours()
                + " hours, after which the machine and everything on it is deleted. "
                + "If this wasn't you, ignore this email: nothing is created unless the link is used.\n";
        mailQueue.submit(() -> {
            try {
                mailer.send(mail, "Your Shellogue demo", body);
            } catch (RuntimeException e) {
                log.warn("could not send the demo email: {}", e.toString());
            }
        });
    }

    /** The address a valid, unused, unexpired link was sent to. Does not use the link up. */
    public Optional<String> peek(String token) {
        if (token == null || token.isBlank()) return Optional.empty();
        List<String> found = jdbc.queryForList("select email from demo_request where token_hash = ? and used_at is null and expires_at > now()",
                String.class, hash(token));
        return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
    }

    /** Uses the link up and creates the account. Exactly one caller can succeed for a given link. */
    public Optional<AppUser> activate(String token, String ip) {
        if (token == null || token.isBlank()) return Optional.empty();
        List<String> found = jdbc.queryForList("update demo_request set used_at = now() where token_hash = ? and used_at is null and expires_at > now() returning email",
                String.class, hash(token));
        if (found.isEmpty()) return Optional.empty();
        if (full()) { audit.recordQuietly(found.get(0), "demo.activate.refused", "", "demo accounts are at capacity", ip); return Optional.empty(); }
        try {
            AppUser u = accounts.createSelfServiceDemo(found.get(0), Instant.now().plus(accountLife));
            audit.recordQuietly(u.username(), "demo.activate", "", "expires " + u.expiresAt(), ip);
            return Optional.of(u);
        } catch (IllegalArgumentException e) {
            audit.recordQuietly(found.get(0), "demo.activate.refused", "", e.getMessage(), ip);
            return Optional.empty();
        }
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
