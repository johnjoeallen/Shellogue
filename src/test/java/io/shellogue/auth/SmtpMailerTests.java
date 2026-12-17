package io.shellogue.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SmtpMailerTests {

    @Test
    void aSecretIsDescribedAndNeverRevealed() {
        String secret = "abcd efgh ijkl mnop";
        String d = SmtpMailer.describeSecret(secret);
        assertThat(d).contains("set, 19 characters", "3 inner space(s)");
        assertThat(d).doesNotContain("abcd").doesNotContain("mnop").doesNotContain(secret);
    }

    @Test
    void theUsualPastingMistakesAreCalledOut() {
        assertThat(SmtpMailer.describeSecret("")).contains("NOT SET");
        assertThat(SmtpMailer.describeSecret(null)).contains("NOT SET");
        assertThat(SmtpMailer.describeSecret("secretsecretsecr\n")).contains("TRAILING WHITESPACE").contains("LINE BREAK");
        assertThat(SmtpMailer.describeSecret(" secretsecretsecr")).contains("LEADING OR TRAILING WHITESPACE");
        assertThat(SmtpMailer.describeSecret("\"secretsecretsecr\"")).contains("WRAPPED IN QUOTES");
        assertThat(SmtpMailer.describeSecret("sécret")).contains("NON-ASCII");
        assertThat(SmtpMailer.describeSecret("plainsecret1234")).isEqualTo("set, 15 characters");
    }

    @Test
    void theWholeCauseChainIsShownSoTheServersReplyIsNotLost() {
        var e = new RuntimeException("Authentication failed", new IllegalStateException("535-5.7.8 Username and Password not accepted"));
        assertThat(SmtpMailer.causes(e)).isEqualTo("RuntimeException: Authentication failed <- IllegalStateException: 535-5.7.8 Username and Password not accepted");
    }
}
