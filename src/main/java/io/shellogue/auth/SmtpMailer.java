package io.shellogue.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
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

    public SmtpMailer(@Value("${shellogue.mail.host:}") String host,
                      @Value("${shellogue.mail.port:587}") int port,
                      @Value("${shellogue.mail.username:}") String username,
                      @Value("${shellogue.mail.password:}") String password,
                      @Value("${shellogue.mail.from:}") String from,
                      @Value("${shellogue.mail.starttls:true}") boolean starttls,
                      @Value("${shellogue.mail.log-links:false}") boolean logOnly) {
        this.logOnly = logOnly;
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
        }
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
        sender.send(m);
    }
}
