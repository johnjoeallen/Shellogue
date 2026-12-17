package io.shellogue.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;

/**
 * SMTP delivery, configured the way the other Ignition apps are: host, port and STARTTLS in {@code .env}; the
 * username and password as Ignition secrets (SHELLOGUE_SMTP_USERNAME, SHELLOGUE_SMTP_PASSWORD), never in git.
 * With no host set, mail is off. {@code shellogue.mail.log-links=true} (local development only) writes the message,
 * link included, to the log instead.
 */
@Component
public class SmtpMailer implements Mailer {

    private static final Logger log = LoggerFactory.getLogger(SmtpMailer.class);

    private final JavaMailSenderImpl sender;
    private final String from;
    private final boolean logOnly;
    private final String host;
    private final int port;
    private final String username;

    public SmtpMailer(@Value("${shellogue.mail.host:}") String host,
                      @Value("${shellogue.mail.port:587}") int port,
                      @Value("${shellogue.mail.username:}") String username,
                      @Value("${shellogue.mail.password:}") String password,
                      @Value("${shellogue.mail.from:}") String from,
                      @Value("${shellogue.mail.starttls:true}") boolean starttls,
                      @Value("${shellogue.mail.log-links:false}") boolean logOnly) {
        this.logOnly = logOnly;
        this.host = host;
        this.port = port;
        this.username = username;
        this.from = !from.isBlank() ? from : !username.isBlank() ? username : "Shellogue <no-reply@localhost>";
        if (host.isBlank()) {
            sender = null;
            if (logOnly) log.warn("No SMTP host set: emailed links will be LOGGED, not sent (shellogue.mail.log-links). Local development only.");
            else log.info("No SMTP host set (SHELLOGUE_SMTP_HOST): the forgot-password and sign-in link emails are off.");
        } else {
            sender = new JavaMailSenderImpl();
            sender.setHost(host);
            sender.setPort(port);
            if (!username.isBlank()) sender.setUsername(username);
            if (!password.isBlank()) sender.setPassword(password);
            var p = sender.getJavaMailProperties();
            p.put("mail.transport.protocol", "smtp");
            p.put("mail.smtp.auth", Boolean.toString(!username.isBlank()));
            p.put("mail.smtp.starttls.enable", Boolean.toString(starttls));
            p.put("mail.smtp.connectiontimeout", "10000");
            p.put("mail.smtp.timeout", "15000");
            p.put("mail.smtp.writetimeout", "15000");
            log.info("SMTP configured: host={} port={} starttls={} auth={} from=[{}] username=[{}] password: {}",
                    host, port, starttls, !username.isBlank(), this.from, username, describeSecret(password));
            checkLoginInBackground();
        }
    }

    /**
     * What is worth knowing about a secret without ever writing it down: whether it is set, how long it is, and the
     * mistakes that are easy to make when pasting one (surrounding spaces or quotes, a line break, odd characters).
     */
    static String describeSecret(String secret) {
        if (secret == null || secret.isEmpty()) return "NOT SET (blank)";
        StringBuilder s = new StringBuilder("set, ").append(secret.length()).append(" characters");
        if (!secret.equals(secret.strip())) s.append(", HAS LEADING OR TRAILING WHITESPACE");
        if (secret.indexOf('\n') >= 0 || secret.indexOf('\r') >= 0) s.append(", CONTAINS A LINE BREAK");
        long inner = secret.strip().chars().filter(Character::isWhitespace).count();
        if (inner > 0) s.append(", ").append(inner).append(" inner space(s)");
        if (secret.chars().anyMatch(c -> c > 126 || c < 32 && !Character.isWhitespace(c))) s.append(", CONTAINS NON-ASCII OR CONTROL CHARACTERS");
        char first = secret.charAt(0), last = secret.charAt(secret.length() - 1);
        if ((first == '"' || first == '\'') && first == last) s.append(", WRAPPED IN QUOTES");
        return s.toString();
    }

    /** Logs whether the server accepts the login, with its own words if it does not. Does not hold up start-up. */
    private void checkLoginInBackground() {
        if (username.isBlank()) return;
        Thread t = new Thread(() -> {
            try {
                sender.testConnection();
                log.info("SMTP login to {}:{} as [{}] succeeded", host, port, username);
            } catch (Exception e) {
                log.warn("SMTP login to {}:{} as [{}] FAILED: {}", host, port, username, causes(e));
            }
        }, "smtp-check");
        t.setDaemon(true);
        t.start();
    }

    /** The whole chain of causes. The server's reply (for example Google's 535 explanation) is in the innermost ones. */
    static String causes(Throwable e) {
        StringBuilder s = new StringBuilder();
        for (Throwable c = e; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (s.length() > 0) s.append(" <- ");
            s.append(c.getClass().getSimpleName()).append(": ").append(String.valueOf(c.getMessage()).replace('\n', ' ').replace('\r', ' '));
        }
        return s.toString();
    }

    @Override
    public boolean enabled() { return sender != null || logOnly; }

    @Override
    public void send(String to, String subject, String body) {
        if (sender == null) {
            if (logOnly) log.warn("MAIL (not sent) to {}: {}\n{}", to, subject, body);
            return;
        }
        var m = new SimpleMailMessage();
        m.setFrom(from);
        m.setTo(to);
        m.setSubject(subject);
        m.setText(body);
        try {
            sender.send(m);
        } catch (MailException e) {
            log.warn("SMTP send via {}:{} as [{}] failed: {}", host, port, username, causes(e));
            throw e;
        }
    }
}
