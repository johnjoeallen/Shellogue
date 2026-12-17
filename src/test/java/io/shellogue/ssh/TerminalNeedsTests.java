package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;

import org.junit.jupiter.api.Test;

/** Which commands are recognised as needing a terminal, and, as important, which are left alone. */
class TerminalNeedsTests {

    private static boolean needs(String cmd) {
        return TerminalNeeds.parse(cmd).map(TerminalNeeds::needsTerminal).orElse(false);
    }

    @Test
    void fullScreenProgramsAreRecognised() {
        for (String c : new String[] { "vim", "vim /etc/hosts", "vi x", "nano file.txt", "emacs -nw x", "htop", "top", "btop", "mc",
                "watch df -h", "tmux", "tmux new -s work", "tmux attach", "screen", "screen -r", "python3", "node", "irb", "psql", "bash", "passwd",
                "su", "su - bob", "crontab -e", "docker exec -it web sh", "kubectl exec -ti pod -- sh", "visudo" }) {
            assertThat(needs(c)).as(c).isTrue();
        }
    }

    @Test
    void theSameProgramsInANonInteractiveFormAreLeftToRun() {
        for (String c : new String[] { "top -b -n 1", "top -bn1", "vim --version", "vim -es -c q file", "emacs --batch -f x", "tmux ls", "tmux list-sessions",
                "screen -ls", "screen -dmS job sleep 5", "python3 script.py", "python3 -c 'print(1)'", "node app.js", "bash -c 'echo hi'", "sh script.sh",
                "psql -c 'select 1'", "htop --version", "iotop -b -n1", "crontab -l", "docker ps", "docker exec web ls", "kubectl get pods", "lynx -dump http://x" }) {
            assertThat(needs(c)).as(c).isFalse();
        }
    }

    @Test
    void ordinaryCommandsAreNotTouched() {
        for (String c : new String[] { "ls -la", "df -h", "cat /etc/passwd", "less /var/log/syslog", "man ls", "tail -f /var/log/syslog", "echo vim", "grep vim file", "uptime" }) {
            assertThat(needs(c)).as(c).isFalse();
        }
    }

    @Test
    void onlyOneSimpleCommandIsLookedAt() {
        // A pipeline, list, redirect or substitution: not analysed, so nothing is claimed about it.
        for (String c : new String[] { "vim x | cat", "cd /tmp; vim x", "vim x && echo done", "vim x > out", "echo $(vim x)", "vim x &", "ls\nvim x", "", "   " }) {
            assertThat(TerminalNeeds.parse(c)).as(c).isEmpty();
        }
    }

    @Test
    void wrappersAreSeenThrough() {
        assertThat(TerminalNeeds.parse("sudo vim /etc/hosts")).contains(new TerminalNeeds.Call("vim", java.util.List.of("/etc/hosts")));
        assertThat(TerminalNeeds.parse("sudo -u bob -H vim x").map(TerminalNeeds.Call::program)).contains("vim");
        assertThat(TerminalNeeds.parse("FOO=1 BAR=2 nano x").map(TerminalNeeds.Call::program)).contains("nano");
        assertThat(TerminalNeeds.parse("env LANG=C top").map(TerminalNeeds.Call::program)).contains("top");
        assertThat(TerminalNeeds.parse("nohup /usr/bin/htop").map(TerminalNeeds.Call::program)).as("path reduced to the name").contains("htop");
        assertThat(TerminalNeeds.parse("timeout 5 vim x").map(TerminalNeeds.Call::program)).contains("vim");
        assertThat(TerminalNeeds.parse("nice -n 10 htop").map(TerminalNeeds.Call::program)).contains("htop");
        assertThat(needs("sudo -S top -b -n 1")).isFalse();
        assertThat(needs("sudo vim x")).isTrue();
    }

    @Test
    void thePathCannotSmuggleAnythingIntoAProgramName() {
        assertThat(TerminalNeeds.parse("./weird$name x")).isEmpty();
        assertThat(TerminalNeeds.parse("a".repeat(70))).as("too long to be a program").isEmpty();
        assertThat(TerminalNeeds.parse("vim\u0000x")).isEmpty();
    }

    @Test
    void failureMessagesThatMeanNoTerminalAreFound() {
        String[] messages = { "the input device is not a TTY", "TERM environment variable not set.", "Error opening terminal: unknown.",
                "top: failed tty get", "sudo: a terminal is required to read the password; either use the -S option or configure an askpass helper",
                "stty: standard input: Inappropriate ioctl for device", "Vim: Warning: Output is not to a terminal", "this program must be run from a terminal",
                "Raw mode is not supported on the current process.stdin", "stdin is not a tty", "WARNING: Unknown terminal type" };
        for (String m : messages) {
            assertThat(TerminalNeeds.evidence(1, "some output\n" + m + "\n")).as(m).isPresent();
        }
    }

    @Test
    void aSuccessfulRunOrAnUnrelatedFailureIsNotEvidence() {
        assertThat(TerminalNeeds.evidence(0, "not a tty")).as("it succeeded").isEmpty();
        assertThat(TerminalNeeds.evidence(1, "cat: x: No such file or directory")).isEmpty();
        assertThat(TerminalNeeds.evidence(2, "")).isEmpty();
        assertThat(TerminalNeeds.evidence(1, null)).isEmpty();
        // Only the end of long output is read, so an old line in a huge log is not taken for a fresh failure.
        assertThat(TerminalNeeds.evidence(1, "not a tty\n" + "x\n".repeat(5000))).isEmpty();
    }

    @Test
    void evidenceIsASingleCleanedLine() {
        Optional<String> e = TerminalNeeds.evidence(1, "ok\n\u001b[31mnot a tty\u0007" + "!".repeat(500) + "\nmore");
        assertThat(e).isPresent();
        assertThat(e.get()).doesNotContain("\u001b", "\u0007", "\n").hasSizeLessThanOrEqualTo(200);
    }

    @Test
    void shellsInterpretersAndWrappersAreNeverLearned() {
        for (String p : new String[] { "sh", "bash", "python3", "node", "sudo", "ssh", "git", "docker", "env", "SUDO", "make" }) {
            assertThat(TerminalNeeds.learnable(p)).as(p).isFalse();
        }
        for (String p : new String[] { "vim", "htop", "mytool", "ncdu" }) assertThat(TerminalNeeds.learnable(p)).as(p).isTrue();
    }
}
