package io.shellogue.ssh;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

/** Cleaning what a host prints, finding the references in it, and refusing anything that is not a plain name. */
class HelpTextTests {

    private static String slice(String text, HelpText.Link l) { return text.substring(l.start(), l.end()); }

    // ---- what may be asked for ----

    @Test
    void onlyPlainNamesAreAccepted() {
        for (String ok : new String[] { "ls", "sd_bus_error", "g++", "git-commit", "python3.12", "a", "X11" }) assertThat(HelpText.validTopic(ok)).as(ok).isTrue();
        for (String bad : new String[] { "", "-k", "--help", "ls;id", "ls id", "$(id)", "`id`", "../etc/passwd", "/bin/ls", "ls|cat", "a'b", "a\"b", "ls\n", "ls\u0000", "a".repeat(65), ".hidden", null }) {
            assertThat(HelpText.validTopic(bad)).as(String.valueOf(bad)).isFalse();
        }
        for (String ok : new String[] { "1", "5", "8", "3p", "1ssl", "n", "l" }) assertThat(HelpText.validSection(ok)).as(ok).isTrue();
        for (String bad : new String[] { "", "0", "10", "a", "1;id", "-a", "1 2", "all", null }) assertThat(HelpText.validSection(bad)).as(String.valueOf(bad)).isFalse();
    }

    @Test
    void infoNodeNamesCannotCarryShellSyntax() {
        for (String ok : new String[] { "ls invocation", "Top", "Invoking ls", "Foo (bar)", "A, B & C", "‘ls’ invocation" }) assertThat(HelpText.validNode(ok)).as(ok).isTrue();
        for (String bad : new String[] { "", "a'b", "a\"b", "a;b", "a|b", "$(id)", "`id`", "a\\b", "a\nb", "-x", "a!b", "a>b", "a<b", "a*b", "a$b", "x".repeat(101) }) {
            assertThat(HelpText.validNode(bad)).as(bad).isFalse();
        }
    }

    // ---- cleaning ----

    @Test
    void boldAndUnderlineOverstrikesAreRemoved() {
        String raw = "N\bNA\bAM\bME\bE\n       l\bls\bs - li\bis\bst\bt\n       _\bf_\bi_\bl_\be\n";
        assertThat(HelpText.clean(raw)).isEqualTo("NAME\n       ls - list\n       file");
    }

    @Test
    void escapesControlCharactersAndLocaleChatterAreRemoved() {
        String raw = "man: can't set the locale; make sure $LC_* and $LANG are correct\n\u001b[1mLS\u001b[0m(1)\u001b]0;title\u0007\r\n\u0000\u0007text\u000c\n";
        String clean = HelpText.clean(raw);
        assertThat(clean).isEqualTo("LS(1)\ntext");
        assertThat(clean).doesNotContain("\u001b", "\u0007", "\u0000", "\r", "locale");
    }

    @Test
    void longRunsOfBlankLinesAreShortenedAndTrailingSpacesDropped() {
        assertThat(HelpText.clean("a   \n\n\n\n\n\n\nb\t \n")).isEqualTo("a\n\n\nb");
    }

    // ---- man references ----

    @Test
    void manReferencesAndAddressesBecomeLinks() {
        String text = "SEE ALSO\n       chmod(1), chown(1), sd_bus_error(3), ls(1)\n       https://example.org/page.html, and (http://example.org/x(y)).\n       foo(0) bar(10) x() (1)";
        List<HelpText.Link> links = HelpText.manLinks(text);
        assertThat(links).extracting(l -> slice(text, l)).containsExactly("chmod(1)", "chown(1)", "sd_bus_error(3)", "ls(1)",
                "https://example.org/page.html", "http://example.org/x(y)");
        assertThat(links.get(0).to()).isEqualTo(HelpText.To.man("chmod", "1"));
        assertThat(links.get(2).to()).isEqualTo(HelpText.To.man("sd_bus_error", "3"));
        assertThat(links.get(4).to().kind()).isEqualTo("url");
        assertThat(links.get(4).to().url()).isEqualTo("https://example.org/page.html");
    }

    @Test
    void aPointerToAnInfoManualBecomesAnInfoLink() {
        String text = "Full documentation <https://example.org/>\n       or available locally via: info '(coreutils) ls invocation'\n       and info \"(grep) Top\"; not info '(a;b) x' nor info '(x) $(id)'.";
        List<HelpText.Link> links = HelpText.manLinks(text);
        assertThat(links).extracting(l -> l.to()).contains(HelpText.To.info("coreutils", "ls invocation"), HelpText.To.info("grep", "Top"));
        assertThat(links).extracting(l -> l.to().manual()).doesNotContain("a;b", "x");
        assertThat(links.stream().filter(l -> l.to().kind().equals("info")).map(l -> text.substring(l.start(), l.end())).toList())
                .contains("info '(coreutils) ls invocation'");
    }

    @Test
    void anAddressIsNotAlsoAManReference() {
        String text = "see http://example.org/foo(1) for more";
        List<HelpText.Link> links = HelpText.manLinks(text);
        assertThat(links).hasSize(1);
        assertThat(links.get(0).to().kind()).isEqualTo("url");
    }

    @Test
    void onlyHttpAndHttpsAddressesAreEverLinked() {
        String text = "javascript:alert(1) file:///etc/passwd ftp://x data:text/html,<b> http://ok.example/ HTTPS://UPPER";
        // (alert(1) looks like a manual reference, which is harmless: it is only ever a request for that manual page.)
        assertThat(HelpText.manLinks(text).stream().filter(l -> l.to().kind().equals("url")).map(l -> l.to().url())).containsExactly("http://ok.example/");
    }

    @Test
    void referencesThatCouldNotBeRealNamesAreNotLinked() {
        // A link target is a plain word; anything else is just text.
        String text = "a;b(1) $(id)(1) -k(1) ../x(1) `x`(1) 'q'(1)";
        assertThat(HelpText.manLinks(text)).extracting(l -> l.to().topic()).doesNotContain("a;b", "$(id)", "-k", "../x");
        for (HelpText.Link l : HelpText.manLinks(text)) assertThat(HelpText.validTopic(l.to().topic())).isTrue();
    }

    @Test
    void thereIsALimitOnHowManyLinksAPageCanHave() {
        String text = "ls(1) ".repeat(20_000);
        assertThat(HelpText.manLinks(text)).hasSize(HelpText.MAX_LINKS);
    }

    // ---- info ----

    private static final String NODE = """
            File: coreutils.info,  Node: ls invocation,  Next: dir invocation,  Prev: Operating on characters,  Up: Directory listing

            10.1 'ls': List directory contents
            ==================================

            * Menu:

            * General output formatting::
            * What information is listed: Which files are listed.
            * Name with (other)Node: (grep)Invoking grep.

            See *Note Sorting the output::, and *Note the sort command: sort invocation.  Also
            *note Formatting the file names: Formatting file names.  Elsewhere *Note (sed)Top::.
            See https://www.gnu.org/software/coreutils/ for more.
            """;

    @Test
    void infoHeaderGivesTheNodeAndWhereToGoNext() {
        var h = HelpText.infoHeader(NODE).orElseThrow();
        assertThat(h.file()).isEqualTo("coreutils.info");
        assertThat(h.node()).isEqualTo("ls invocation");
        assertThat(h.next()).isEqualTo("dir invocation");
        assertThat(h.prev()).isEqualTo("Operating on characters");
        assertThat(h.up()).isEqualTo("Directory listing");
        assertThat(HelpText.manualOf(h.file())).isEqualTo("coreutils");
        assertThat(HelpText.manualOf("grep.info.gz")).isEqualTo("grep");
        assertThat(HelpText.manualOf("emacs.info-3")).isEqualTo("emacs");
        assertThat(HelpText.infoHeader("just some text\nFile: x")).isEmpty();
        assertThat(HelpText.infoHeader("File: only.info")).as("no node, no header").isEmpty();
    }

    @Test
    void infoMenusAndNotesBecomeLinks() {
        List<HelpText.Link> links = HelpText.infoLinks(NODE, "coreutils");
        assertThat(links).extracting(l -> slice(NODE, l)).containsExactly(
                "General output formatting", "What information is listed", "Name with (other)Node",
                "*Note Sorting the output::", "*Note the sort command", "*note Formatting the file names",
                "*Note (sed)Top::", "https://www.gnu.org/software/coreutils/");
        assertThat(links.get(0).to()).isEqualTo(HelpText.To.info("coreutils", "General output formatting"));
        assertThat(links.get(1).to()).isEqualTo(HelpText.To.info("coreutils", "Which files are listed"));
        assertThat(links.get(2).to()).as("another manual").isEqualTo(HelpText.To.info("grep", "Invoking grep"));
        assertThat(links.get(4).to()).isEqualTo(HelpText.To.info("coreutils", "sort invocation"));
        assertThat(links.get(5).to()).isEqualTo(HelpText.To.info("coreutils", "Formatting file names"));
        assertThat(links.get(6).to()).as("a manual with no node means its top").isEqualTo(HelpText.To.info("sed", "Top"));
    }

    @Test
    void infoTargetsThatAreNotPlainNamesAreDropped() {
        String text = "* Menu:\n\n* evil::\n* $(id): `id`.\n* ok: Fine node.\n*Note x'y::\n*Note (a;b)Top::\n";
        assertThat(HelpText.infoLinks(text, "m")).extracting(l -> l.to().node()).containsExactly("evil", "Fine node");
        assertThat(HelpText.infoTarget("(m)a;b", "m")).isEmpty();
        assertThat(HelpText.infoTarget("Top", null)).as("no manual to look in").isEmpty();
    }
}
