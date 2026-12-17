package io.shellogue.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

class RateLimiterTests {

    static final class Mutable extends Clock {
        Instant now = Instant.parse("2026-12-17T10:00:00Z");
        @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
    }

    @Test
    void aKeyIsBlockedAtTheLimitAndFreedAsTheWindowPasses() {
        var clock = new Mutable();
        var limiter = new RateLimiter(3, Duration.ofMinutes(10), 100, clock);
        for (int i = 0; i < 3; i++) {
            assertThat(limiter.blocked("a")).isFalse();
            limiter.record("a");
            clock.now = clock.now.plusSeconds(60);
        }
        assertThat(limiter.blocked("a")).isTrue();
        assertThat(limiter.blocked("b")).as("keys are independent").isFalse();
        clock.now = clock.now.plus(Duration.ofMinutes(8)); // the first failure is now older than the window
        assertThat(limiter.blocked("a")).isFalse();
    }

    @Test
    void tryAcquireStopsCountingOnceBlockedAndClearStartsAgain() {
        var limiter = new RateLimiter(2, Duration.ofHours(1), 100, new Mutable());
        assertThat(limiter.tryAcquire("k")).isTrue();
        assertThat(limiter.tryAcquire("k")).isTrue();
        assertThat(limiter.tryAcquire("k")).isFalse();
        limiter.clear("k");
        assertThat(limiter.tryAcquire("k")).isTrue();
    }

    @Test
    void theNumberOfKeysIsCappedSoAFloodOfNamesCannotExhaustMemory() {
        var limiter = new RateLimiter(1, Duration.ofHours(1), 10, new Mutable());
        for (int i = 0; i < 1000; i++) limiter.record("name" + i);
        assertThat(limiter.blocked("name999")).isTrue();
        assertThat(limiter.blocked("name0")).as("the oldest were dropped").isFalse();
    }

    @Test
    void theClientAddressComesFromTheForwardedHeaderOnlyWhenItLooksLikeOne() {
        assertThat(ClientIp.pick("203.0.113.9, 10.0.0.1", "10.0.0.1")).isEqualTo("203.0.113.9");
        assertThat(ClientIp.pick("<script>", "10.0.0.1")).isEqualTo("10.0.0.1");
        assertThat(ClientIp.pick(null, "10.0.0.1")).isEqualTo("10.0.0.1");
    }
}
