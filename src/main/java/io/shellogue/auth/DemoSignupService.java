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
@ConditionalOnProperty(name = "shellogue.demo.enabled", havingValue = "true")
public class DemoSignupService {

    private static final Logger log = LoggerFactory.getLogger(DemoSignupService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final AppUserRepository users;
    private final AccountService accounts;
    private final LoginLinkService links;
    private final Mailer mailer;
    private final AuditService audit;
    private final boolean signup;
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
                      @Value("${shellogue.demo.max-mails-per-day:200}") int maxMailsPerDay,
                      @Value("${shellogue.demo.signup:false}") boolean signup) {
        this.signup = signup;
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

    /** Whether anyone may ask for a demo by email. Links an administrator makes work either way. */
    public boolean signupEnabled() { return signup; }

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
    public record Lookup(State state, String email, Instant linkEnds) {
        public Lookup(State state, String email) { this(state, email, null); }
        public boolean valid() { return state == State.NEW || state == State.RETURNING; }
        /** For showing: j***@example.com. */
        public String maskedEmail() { return mask(email); }
    }

    /** Whether the link is good, and for what. Changes nothing. */
    public Lookup lookup(String token) {
        if (token == null || token.isBlank()) return new Lookup(State.UNKNOWN, "");
        record Row(String email, UUID user, boolean live, boolean invite, Instant ends) { }
        List<Row> found = jdbc.query("select email, user_id, expires_at > now(), invite, expires_at from demo_request where token_hash = ?",
                (rs, i) -> new Row(rs.getString(1), (UUID) rs.getObject(2), rs.getBoolean(3), rs.getBoolean(4), rs.getTimestamp(5).toInstant()), hash(token));
        if (found.isEmpty()) return new Lookup(State.UNKNOWN, ""); // never existed, or long since deleted
        Row r = found.get(0);
        if (!r.live()) return new Lookup(State.EXPIRED, r.email());
        Instant linkEnds = r.invite() ? r.ends() : null; // an emailed link ends with its demo; only an administrator's link has its own end date
        if (r.user() == null) return new Lookup(State.NEW, "", linkEnds);
        // A link an administrator made counts a demo as running only until it ends, even if it has not been swept away yet.
        boolean running = r.invite() ? liveDemo(r.user()).filter(u -> u.expiresAt() == null || u.expiresAt().isAfter(Instant.now())).isPresent() : liveDemo(r.user()).isPresent();
        if (running) return new Lookup(State.RETURNING, "", linkEnds);
        // The demo is gone. An emailed link goes with it, but a link an administrator made lasts as long as it was made for: it starts a new demo.
        return r.invite() ? new Lookup(State.NEW, "", linkEnds) : new Lookup(State.EXPIRED, r.email());
    }

    /** Sends another link to the address an expired link went to. Same limits as asking from scratch; nothing is revealed. */
    public void resend(String token, String baseUrl, String ip) {
        Lookup l = lookup(token);
        if (l.state() != State.EXPIRED || l.email().isBlank()) return; // a link an administrator made has no address to send to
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
        recycleIfDemoEnded(hash);
        List<String> first = jdbc.queryForList("update demo_request set used_at = now() where token_hash = ? and used_at is null and expires_at > now() returning email",
                String.class, hash);
        if (first.isEmpty()) return again(hash, ip);
        String email = first.get(0);
        boolean invite = email.isBlank(); // made by an administrator: there is no address
        if (full()) {
            jdbc.update("update demo_request set used_at = null where token_hash = ?", hash); // not their fault: the link stays good
            audit.recordQuietly(email, "demo.activate.refused", "", "demo accounts are at capacity", ip);
            return Optional.empty();
        }
        try {
            AppUser u = invite ? accounts.createInviteDemo(Instant.now().plus(accountLife)) : accounts.createSelfServiceDemo(email, Instant.now().plus(accountLife));
            // From now on the link belongs to this account. An emailed link ends with it; one an administrator made keeps its own end date.
            if (invite) jdbc.update("update demo_request set user_id = ? where token_hash = ?", u.id(), hash);
            else jdbc.update("update demo_request set user_id = ?, expires_at = ? where token_hash = ?", u.id(), java.sql.Timestamp.from(u.expiresAt()), hash);
            audit.recordQuietly(u.username(), "demo.activate", "", "expires " + u.expiresAt(), ip);
            return Optional.of(u);
        } catch (IllegalArgumentException e) {
            audit.recordQuietly(email, "demo.activate.refused", "", e.getMessage(), ip);
            return Optional.empty();
        }
    }

    /**
     * A link an administrator made whose demo has ended but which is still good becomes unused again, so the next press starts a
     * new demo. One statement, so two presses at once cannot both do it.
     */
    private void recycleIfDemoEnded(String hash) {
        jdbc.update("""
                update demo_request r set used_at = null, user_id = null
                where r.token_hash = ? and r.invite and r.revoked_at is null and r.expires_at > now() and r.user_id is not null
                  and not exists (select 1 from app_user u where u.id = r.user_id and u.enabled and u.expires_at > now())""", hash);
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

    /** One link an administrator made, as the administrator sees it. {@code token} is there only while the link works, so it can be copied again. */
    public record Invite(UUID id, String note, String createdBy, Instant createdAt, String status, Instant until, String demoUser, boolean active, String token) { }

    /**
     * Makes a link to send to anyone, good for {@code days}. The first press starts a demo; later presses sign in to that same demo
     * while it runs, so whoever has the link can go back to it, and start a new one if it has ended. The token is kept (it is
     * what the Users page copies) until the link is revoked or runs out; the emailed links never keep it.
     */
    public String createInvite(String admin, String note, int days, String baseUrl, String ip) {
        int valid = Math.min(Math.max(days, 1), 30);
        String clean = note == null ? "" : note.strip().replaceAll("\\s+", " ");
        if (clean.length() > 80) clean = clean.substring(0, 80);
        String token = newToken();
        UUID id = UUID.randomUUID();
        jdbc.update("insert into demo_request (id, email, token_hash, expires_at, invite, note, created_by, link_token) values (?, '', ?, now() + (? * interval '1 day'), true, ?, ?, ?)",
                id, hash(token), valid, clean, admin, token);
        audit.recordQuietly(admin, "demo.invite.create", id.toString(), "good for " + valid + " days", ip);
        return baseUrl + "/demo/activate?token=" + token;
    }

    /** The links administrators made, newest first. */
    public List<Invite> invites() {
        return jdbc.query("""
                select r.id, r.note, r.created_by, r.created_at, r.expires_at, r.revoked_at, r.user_id,
                       u.username, u.expires_at, u.enabled, r.expires_at > now(), r.link_token
                from demo_request r left join app_user u on u.id = r.user_id
                where r.invite order by r.created_at desc limit 100""", (rs, i) -> {
            Instant ends = rs.getTimestamp(9) == null ? null : rs.getTimestamp(9).toInstant();
            boolean demoLive = rs.getObject(7) != null && rs.getBoolean(10) && ends != null && ends.isAfter(Instant.now());
            boolean linkLive = rs.getBoolean(11);
            String status;
            boolean active = false;
            if (rs.getTimestamp(6) != null) status = "Revoked";
            else if (!linkLive) status = rs.getObject(7) == null ? "Expired unused" : "Link expired";
            else if (rs.getObject(7) == null) { status = "Waiting to be used"; active = true; }
            else if (demoLive) { status = "Demo running"; active = true; }
            else { status = "Demo ended; the link starts a new one"; active = true; }
            Instant until = rs.getTimestamp(6) != null ? null : rs.getTimestamp(5).toInstant(); // the link's own end date
            return new Invite((UUID) rs.getObject(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant(), status, until, rs.getString(8), active, active ? rs.getString(12) : null);
        });
    }

    /** Stops the link working. A demo it already started runs to its end, but the link cannot start another. */
    public boolean revokeInvite(UUID id, String admin, String ip) {
        int n = jdbc.update("update demo_request set expires_at = now(), revoked_at = now(), link_token = null where id = ? and invite and revoked_at is null", id);
        if (n > 0) audit.recordQuietly(admin, "demo.invite.revoke", id.toString(), "", ip);
        return n > 0;
    }

    @Scheduled(fixedDelayString = "PT1H")
    void purgeOldRequests() {
        jdbc.update("delete from demo_request where expires_at < now() - interval '1 day'");
        jdbc.update("update demo_request set link_token = null where link_token is not null and expires_at < now()"); // a link that has run out is no longer kept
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
