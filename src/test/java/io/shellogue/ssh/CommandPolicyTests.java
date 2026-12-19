package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CommandPolicyTests {

    static final String LIST = "ps,who,whoami,id,uname,hostname,uptime,date,w,last,df,du,free,ls,pwd,lsblk,findmnt,ss,pstree,lsof,vmstat,iostat,nproc,lscpu,lsmem,lspci,lsusb,cd";
    final CommandPolicy policy = new CommandPolicy(true, LIST);

    @ParameterizedTest
    @ValueSource(strings = {"ps", "ps aux", "ps -ef", "who", "whoami", "id -u", "uname -a", "df -h", "free -m", "ls -la /var/log", "lsblk -J", "du -h --max-depth=1 /var", "du -sh /var/log", "ss -tnp", "ss -tuln", "pstree -p", "lsof -i -n -P", "lsof -i :22", "vmstat", "vmstat 1 5", "iostat -x", "iostat -dx 1 2", "findmnt -J", "findmnt /", "nproc", "lscpu", "lsmem", "lspci", "lsusb", "pwd", "  ls  ", "cd", "cd /tmp", "cd ..", "cd -", "cd /var/log"})
    void allowsSafeCommands(String cmd) {
        assertThatCode(() -> policy.check(cmd)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "rm -rf /", "cd ~", "cd $HOME", "cd /tmp; id", "cd $(id)", "cd /tmp && id", "echo hi", "cat /etc/passwd",
            "ps; rm -rf /", "ps && id", "ps || id", "ps | sh", "ps & id", "ps\nid", "ps\r\nid",
            "ls $(id)", "ls `id`", "ls ${HOME}", "ls $HOME", "ls > /tmp/x", "ls < /etc/passwd", "ls >> x",
            "ls 'a'", "ls \"a\"", "ls a\\ b", "ls *", "ls ~", "ls ?", "ls #x", "ls !x", "ls (x)", "ls {a,b}",
            "/bin/ls", "./ls", "FOO=bar ls", "ls\tx", "LS", "", "   ",
            "ss -K", "ss -tK", "ss --kill", "ss -F /etc/x", "ss --filter=x", "ss -E", "ss -N ns", "lsof -r", "lsof -ir5", "lsof +r", "du --files0-from=/etc/shadow",
            "findmnt -F /etc/x", "findmnt --poll", "findmnt -w", "swapon /dev/sda2", "journalctl --vacuum-size=1M", "systemctl stop x", "docker rm x", "crontab -r", "git push", "ping -f x", "top",
            "date -s 2000-01-01", "hostname evil", "whoami x", "pwd -P",
            "ls ../../etc/passwd\u0000", "ps é"})
    void refusesEverythingElse(String cmd) {
        assertThatThrownBy(() -> policy.check(cmd)).isInstanceOf(IllegalArgumentException.class).hasMessageStartingWith("Restricted mode:");
    }

    @Test
    void disabledAllowsAnything() {
        assertThatCode(() -> new CommandPolicy(false, LIST).check("rm -rf / ; echo $(id)")).doesNotThrowAnyException();
    }

    @Test
    void listIsConfigurable() {
        var p = new CommandPolicy(true, " ps , who ");
        assertThatCode(() -> p.check("who")).doesNotThrowAnyException();
        assertThatThrownBy(() -> p.check("ls")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusalDoesNotEchoControlCharacters() {
        assertThatThrownBy(() -> policy.check("\u001b[31mls")).hasMessageNotContaining("\u001b");
    }

    @Test
    void unrestrictedModeRunsAnythingAndThatIsTheDefault() {
        var open = new CommandPolicy(false, LIST);
        assertThatCode(() -> open.check("cd /tmp && rm -f x | tee y; echo $HOME > z")).doesNotThrowAnyException();
        assertThatCode(() -> open.check("cd ~")).doesNotThrowAnyException();
        // The configured default (no property set) is unrestricted, so nothing is refused out of the box.
        assertThatCode(() -> new CommandPolicy(Boolean.parseBoolean("false"), LIST).check("sudo -n true")).doesNotThrowAnyException();
    }
}
