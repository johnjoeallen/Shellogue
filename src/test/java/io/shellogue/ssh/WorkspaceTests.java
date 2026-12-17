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

class WorkspaceTests {

    @Test
    void demoAccountsGetFewerChatsAndTerminalsAndNothingBelowOne() {
        WorkspaceLimits l = new WorkspaceLimits(4, 8, 2, 15, 6, 2);
        assertThat(l.terminalsPerHostAccount(false)).isEqualTo(4);
        assertThat(l.terminalsPerUser(false)).isEqualTo(8);
        assertThat(l.terminalsPerHostAccount(true)).isEqualTo(2);
        assertThat(l.terminalsPerUser(true)).isEqualTo(2);
        assertThat(l.chatsPerHostAccount(false)).isEqualTo(6);
        assertThat(l.chatsPerHostAccount(true)).isEqualTo(2);
        assertThat(l.detachedFor()).isEqualTo(Duration.ofMinutes(15));
        WorkspaceLimits silly = new WorkspaceLimits(0, -3, 0, 0, 0, -1);
        assertThat(silly.terminalsPerHostAccount(false)).isEqualTo(1);
        assertThat(silly.terminalsPerUser(true)).isEqualTo(1);
        assertThat(silly.chatsPerHostAccount(true)).isEqualTo(1);
        assertThat(silly.detachedFor()).isEqualTo(Duration.ofMinutes(1));
        WorkspaceLimits odd = new WorkspaceLimits(4, 1, 5, 15, 2, 9);
        assertThat(odd.terminalsPerUser(true)).as("a demo allowance above the user limit is held to it").isEqualTo(1);
        assertThat(odd.chatsPerHostAccount(true)).isEqualTo(2);
    }

    private static Workspace workspaceWith(SshConnector connector) {
        return new Workspace(mock(Host.class), "tester", UUID.randomUUID(), connector);
    }

    @Test
    void aRefusedOrUnansweredConnectionIsTriedAgainAFewTimesThenReported() {
        for (SshFailure.Kind kind : new SshFailure.Kind[] {SshFailure.Kind.REFUSED, SshFailure.Kind.UNREACHABLE}) {
            SshConnector connector = mock(SshConnector.class);
            when(connector.connect(any(), any(), any())).thenThrow(new SshFailure(kind, "busy"));
            assertThatThrownBy(() -> workspaceWith(connector).openTerminal(80, 24, "/", reason -> { }))
                    .isInstanceOfSatisfying(SshFailure.class, e -> assertThat(e.kind()).isEqualTo(kind));
            verify(connector, times(1 + Workspace.TERMINAL_CONNECT_RETRIES)).connect(any(), any(), any());
        }
    }

    @Test
    void aFailureThatWillNotGoAwayIsNotRetried() {
        for (SshFailure.Kind kind : new SshFailure.Kind[] {SshFailure.Kind.AUTH_FAILED, SshFailure.Kind.HOST_KEY_CHANGED, SshFailure.Kind.NO_ACCESS}) {
            SshConnector connector = mock(SshConnector.class);
            when(connector.connect(any(), any(), any())).thenThrow(new SshFailure(kind, "no"));
            assertThatThrownBy(() -> workspaceWith(connector).openTerminal(80, 24, "/", reason -> { })).isInstanceOf(SshFailure.class);
            verify(connector, times(1)).connect(any(), any(), any());
        }
    }

    @Test
    void aNewWorkspaceHasNoTerminalsAndNothingToClose() {
        Workspace w = workspaceWith(mock(SshConnector.class));
        assertThat(w.terminalCount()).isZero();
        assertThat(w.terminalInfos()).isEmpty();
        assertThat(w.terminal("nope")).isNull();
        assertThat(w.terminal(null)).isNull();
        assertThat(w.closeTerminal("nope")).isFalse();
        assertThat(w.renameTerminal("nope", "x")).isFalse();
        assertThat(w.closeTerminalsDetachedBefore(java.time.Instant.now().plusSeconds(60))).isZero();
        w.closeTerminals(); // nothing to do, and no error
    }
}
