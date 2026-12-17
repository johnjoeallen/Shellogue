package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TerminalLimitsAndRetryTests {

    @Test
    void demoAccountsGetFewerTerminalsAndNothingBelowOne() {
        TerminalLimits l = new TerminalLimits(4, 8, 2, 15);
        assertThat(l.perConversation()).isEqualTo(4);
        assertThat(l.perUser(false)).isEqualTo(8);
        assertThat(l.perUser(true)).isEqualTo(2);
        assertThat(l.detachedFor()).isEqualTo(Duration.ofMinutes(15));
        TerminalLimits silly = new TerminalLimits(0, -3, 0, 0);
        assertThat(silly.perConversation()).isEqualTo(1);
        assertThat(silly.perUser(false)).isEqualTo(1);
        assertThat(silly.perUser(true)).isEqualTo(1);
        assertThat(silly.detachedFor()).isEqualTo(Duration.ofMinutes(1));
        assertThat(new TerminalLimits(4, 1, 5, 15).perUser(true)).as("a demo limit above the user limit is held to it").isEqualTo(1);
    }

    private static ShellSession sessionWith(SshConnector connector) {
        return new ShellSession(mock(Host.class), "tester", UUID.randomUUID(), connector);
    }

    @Test
    void aRefusedOrUnansweredConnectionIsTriedAgainAFewTimesThenReported() {
        for (SshFailure.Kind kind : new SshFailure.Kind[] {SshFailure.Kind.REFUSED, SshFailure.Kind.UNREACHABLE}) {
            SshConnector connector = mock(SshConnector.class);
            when(connector.connect(any(), any(), any())).thenThrow(new SshFailure(kind, "busy"));
            assertThatThrownBy(() -> sessionWith(connector).openTerminal(80, 24, reason -> { }))
                    .isInstanceOfSatisfying(SshFailure.class, e -> assertThat(e.kind()).isEqualTo(kind));
            verify(connector, times(1 + ShellSession.TERMINAL_CONNECT_RETRIES)).connect(any(), any(), any());
        }
    }

    @Test
    void aFailureThatWillNotGoAwayIsNotRetried() {
        for (SshFailure.Kind kind : new SshFailure.Kind[] {SshFailure.Kind.AUTH_FAILED, SshFailure.Kind.HOST_KEY_CHANGED, SshFailure.Kind.NO_ACCESS}) {
            SshConnector connector = mock(SshConnector.class);
            when(connector.connect(any(), any(), any())).thenThrow(new SshFailure(kind, "no"));
            assertThatThrownBy(() -> sessionWith(connector).openTerminal(80, 24, reason -> { })).isInstanceOf(SshFailure.class);
            verify(connector, times(1)).connect(any(), any(), any());
        }
    }
}
