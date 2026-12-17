package io.shellogue.auth;

/** Sends one plain-text email. Tests replace it with a recorder. */
public interface Mailer {

    /** False when no SMTP server is configured (and the development log fallback is off). */
    boolean enabled();

    void send(String to, String subject, String body);
}
