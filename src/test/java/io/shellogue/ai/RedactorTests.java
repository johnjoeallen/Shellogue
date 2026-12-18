package io.shellogue.ai;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RedactorTests {

    private static String clean(String s) { return Redactor.clean(s); }

    @Test
    void aPrivateKeyBlockGoesEntirely() {
        String pem = "before\n-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXktdjEAAAAABG5vbmU\nAAAAB3NzaC1lZDI1NTE5\n-----END OPENSSH PRIVATE KEY-----\nafter";
        assertThat(clean(pem)).isEqualTo("before\n[redacted]\nafter");
    }

    @Test
    void aKeyThatWasCutOffGoesToo() {
        assertThat(clean("x\n-----BEGIN RSA PRIVATE KEY-----\nMIIEowIBAAKCAQEA\nmore")).isEqualTo("x\n[redacted]");
    }

    @Test
    void namedSecretsLoseTheirValue() {
        assertThat(clean("DB_PASSWORD=hunter2")).isEqualTo("DB_PASSWORD=[redacted]");
        assertThat(clean("api_key: \"abc123def456\"")).isEqualTo("api_key: [redacted]");
        assertThat(clean("export AWS_SECRET_ACCESS_KEY='wJalrXUtnFEMI/K7MDENG'")).isEqualTo("export AWS_SECRET_ACCESS_KEY=[redacted]");
        assertThat(clean("passwd=abc token = zzz")).isEqualTo("passwd=[redacted] token = [redacted]");
    }

    @Test
    void wellKnownKeyFormatsGo() {
        assertThat(clean("AKIA" + "IOSFODNN7" + "EXAMPLE")).isEqualTo("[redacted]");
        assertThat(clean("ghp_" + "a".repeat(36))).isEqualTo("[redacted]");
        assertThat(clean("sk-" + "b".repeat(32))).isEqualTo("[redacted]");
        assertThat(clean("glpat-" + "c".repeat(20))).isEqualTo("[redacted]");
        assertThat(clean("eyJ" + "hbGciOiJIUzI1NiJ9" + "." + "eyJzdWIiOiIxMjM0NTY3ODkwIn0" + "." + "dBjftJeZ4CVPmB92K27uhbUJU1p1r")).isEqualTo("[redacted]");
    }

    @Test
    void credentialsInAUrlAndInHeadersGo() {
        assertThat(clean("git clone https://alice:s3cret@example.com/repo.git")).isEqualTo("git clone https://alice:[redacted]@example.com/repo.git");
        assertThat(clean("Authorization: Bearer abcdef0123456789xyz")).doesNotContain("abcdef0123456789xyz");
        assertThat(clean("curl -H 'authorization: Basic dXNlcjpwYXNz'")).doesNotContain("dXNlcjpwYXNz");
    }

    @Test
    void aShadowHashGoes() {
        assertThat(clean("root:$6$salt$abcdefghijklmnop:19000:0:99999:7:::")).startsWith("root:[redacted]:19000");
    }

    @Test
    void ordinaryOutputIsLeftAlone() {
        String df = "Filesystem      Size  Used Avail Use% Mounted on\n/dev/sda1        50G   40G   10G  80% /\ntmpfs           795M  100K  795M   1% /run\n";
        assertThat(clean(df)).isEqualTo(df);
        assertThat(clean("passwords are hashed with yescrypt")).isEqualTo("passwords are hashed with yescrypt");
        assertThat(clean("")).isEmpty();
        assertThat(clean(null)).isEmpty();
    }
}
