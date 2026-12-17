package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TerminalAutoExitTests {

    private static final String S = TerminalAutoExit.SUFFIX;

    @Test
    void anOrdinaryCommandGetsTheSuffix() {
        assertThat(TerminalAutoExit.wrap("vim notes.txt")).isEqualTo("vim notes.txt" + S);
        assertThat(TerminalAutoExit.wrap("  htop  ")).isEqualTo("htop" + S);
        assertThat(TerminalAutoExit.wrap("cd /tmp && vim a b")).isEqualTo("cd /tmp && vim a b" + S);
        assertThat(TerminalAutoExit.wrap("cat a | less")).isEqualTo("cat a | less" + S);
        assertThat(TerminalAutoExit.wrap("python3 -c 'print(1)'")).isEqualTo("python3 -c 'print(1)'" + S);
        assertThat(TerminalAutoExit.wrap("echo \"a b\"")).isEqualTo("echo \"a b\"" + S);
        assertThat(TerminalAutoExit.wrap("make && make install")).isEqualTo("make && make install" + S);
    }

    @Test
    void trailingSemicolonsAreDroppedSoTheLineStaysValid() {
        assertThat(TerminalAutoExit.wrap("vim a;")).isEqualTo("vim a" + S);
        assertThat(TerminalAutoExit.wrap("vim a ; ;")).isEqualTo("vim a" + S);
    }

    @Test
    void whereAppendingCouldChangeTheMeaningTheCommandIsLeftAlone() {
        for (String c : new String[] {
                "sleep 100 &",              // background: "& ; x" is a syntax error
                "vim a # edit",             // the suffix would be swallowed by the comment
                "echo a\necho b",           // a line break
                "echo a \\",                // a continued line
                "cat a |",                  // an unfinished pipe
                "cat <<EOF",                // a here-document
                "echo 'unclosed",           // an open quote
                "echo \"unclosed",
                "echo `unclosed",
                "(subshell",
                "echo $(date",              // an open command substitution
                "echo ${HOME",
                "{ group"}) {
            assertThat(TerminalAutoExit.wrap(c)).as(c).isEqualTo(c.strip());
        }
    }

    @Test
    void quotesAndEscapesAreCountedProperly() {
        assertThat(TerminalAutoExit.wrap("echo it\\'s")).as("an escaped quote is not a quote").isEqualTo("echo it\\'s" + S);
        assertThat(TerminalAutoExit.wrap("echo \"it's\"")).as("a quote inside the other kind").isEqualTo("echo \"it's\"" + S);
        assertThat(TerminalAutoExit.wrap("echo 'say \"hi'")).as("and the other way round").isEqualTo("echo 'say \"hi'" + S);
        assertThat(TerminalAutoExit.wrap("echo $(date) ${HOME}")).as("balanced brackets and braces").isEqualTo("echo $(date) ${HOME}" + S);
        assertThat(TerminalAutoExit.wrap("echo \"$(date +%F)\"")).isEqualTo("echo \"$(date +%F)\"" + S);
    }

    @Test
    void anAndListIsNotMistakenForABackgroundJob() {
        assertThat(TerminalAutoExit.wrap("make &&")).as("unfinished, so not touched").isEqualTo("make &&".strip());
    }

    @Test
    void emptyOrMissingCommandsStayEmpty() {
        assertThat(TerminalAutoExit.wrap("")).isEmpty();
        assertThat(TerminalAutoExit.wrap("   ")).isEmpty();
        assertThat(TerminalAutoExit.wrap(null)).isEmpty();
        assertThat(TerminalAutoExit.wrap(";")).as("nothing to run: typed as it is").isEqualTo(";");
    }
}
