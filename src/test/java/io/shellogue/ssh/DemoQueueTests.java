package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class DemoQueueTests {

    final Instant t0 = Instant.parse("2026-12-17T12:00:00Z");
    final UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();

    @Test
    void firstComeFirstServedAndAskingAgainKeepsYourPlace() {
        var q = new DemoQueue();
        assertThat(q.touch(a, t0)).isEqualTo(1);
        assertThat(q.touch(b, t0.plusSeconds(1))).isEqualTo(2);
        assertThat(q.touch(c, t0.plusSeconds(2))).isEqualTo(3);
        assertThat(q.touch(a, t0.plusSeconds(4))).as("a asks again").isEqualTo(1);
        assertThat(q.touch(b, t0.plusSeconds(5))).isEqualTo(2);
        assertThat(q.position(c, t0.plusSeconds(5))).isEqualTo(3);
    }

    @Test
    void leavingMovesEveryoneBehindUp() {
        var q = new DemoQueue();
        q.touch(a, t0); q.touch(b, t0); q.touch(c, t0);
        q.leave(a);
        assertThat(q.position(b, t0)).isEqualTo(1);
        assertThat(q.position(c, t0)).isEqualTo(2);
        assertThat(q.position(a, t0)).isZero();
    }

    @Test
    void somebodyWhoStopsAskingDropsOutSoTheyNeverHoldUpTheRest() {
        var q = new DemoQueue();
        q.touch(a, t0);
        q.touch(b, t0.plusSeconds(1));
        // b keeps asking, a closed the tab
        Instant later = t0.plus(DemoQueue.STALE).plusSeconds(5);
        assertThat(q.touch(b, later)).isEqualTo(1);
        assertThat(q.contains(a, later)).isFalse();
        assertThat(q.size(later)).isEqualTo(1);
        assertThat(q.isEmpty(later.plus(Duration.ofMinutes(5)))).isTrue();
    }
}
