package io.shellogue.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.shellogue.auth.RateLimiter;

/** The assistant's own rules, without a database: what context is built, and which suggested commands are offered. */
class AiServiceTests {

    private static AiService service(int maxContext) {
        return new AiService(null, null, new AiProvider() {
            public String endpoint() { return "example.test"; }
            public String model() { return "m"; }
            public String stream(List<Message> m, java.util.function.Consumer<String> out) { out.accept("ok"); return "ok"; }
        }, maxContext, 6, 6144, 2000, 50, new RateLimiter(100, Duration.ofHours(1)), 4);
    }

    private static AiService.Turn turn(String cmd, String out) { return new AiService.Turn(cmd, out, 0); }

    @Test
    void contextIsOldestFirstAndNewestIsKeptWhenThereIsNotRoomForAll() {
        AiService s = service(600);
        List<AiService.Turn> turns = new ArrayList<>();
        for (int i = 1; i <= 8; i++) turns.add(turn("cmd" + i, ("line of output " + i + "\n").repeat(12)));
        AiService.Context c = s.context(turns);
        assertThat(c.bytes()).isLessThanOrEqualTo(700);
        assertThat(c.text()).contains("$ cmd8").doesNotContain("$ cmd1\n");
        assertThat(c.text().indexOf("$ cmd7")).isLessThan(c.text().indexOf("$ cmd8"));
    }

    @Test
    void anOutputTooBigForTheBudgetKeepsItsTailAndSaysSo() {
        AiService s = service(1000);
        String big = "first line\n" + "middle\n".repeat(500) + "the last line";
        AiService.Context c = s.context(List.of(turn("journalctl", big)));
        assertThat(c.bytes()).isLessThanOrEqualTo(1000);
        assertThat(c.text()).contains("[earlier output cut]").contains("the last line").doesNotContain("first line");
    }

    @Test
    void secretsAreRedactedInCommandsAndOutputBeforeAnythingIsSent() {
        AiService s = service(4000);
        AiService.Context c = s.context(List.of(
                turn("curl -u admin:pw https://alice:s3cret@host/x", "DB_PASSWORD=hunter2\n-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----")));
        assertThat(c.text()).doesNotContain("s3cret", "hunter2", "abc\n-----END").contains("[redacted]");
    }

    @Test
    void noMoreThanTwelveCommandsAndNoneWhenThereAreNone() {
        AiService s = service(100_000);
        List<AiService.Turn> turns = new ArrayList<>();
        for (int i = 1; i <= 30; i++) turns.add(turn("c" + i, "o"));
        assertThat(s.context(turns).commands()).isEqualTo(AiService.MAX_TURNS);
        assertThat(s.context(List.of()).text()).isEmpty();
        assertThat(s.context(null).commands()).isZero();
    }

    @Test
    void suggestedCommandsComeOnlyFromShortFencedBlocks() {
        String md = "Try this:\n```sh\ndf -h /var\n$ du -xh /var --max-depth=1\n# a comment\n```\nand not this script:\n```bash\nfor f in *; do\n  echo $f\ndone\nls\n```\n";
        assertThat(AiService.commandsIn(md)).containsExactly("df -h /var", "du -xh /var --max-depth=1");
    }

    @Test
    void suggestionsAreCappedDedupedAndRefuseContinuationsAndControlCharacters() {
        String md = "```sh\nls\nls\npwd\n```\n```\nid\nfoo \\\n```\n```sh\nuname -a\n```\n```sh\nwhoami\n```";
        assertThat(AiService.commandsIn(md)).containsExactly("ls", "pwd", "id"); // duplicates dropped, a continuation line refused, at most three
        assertThat(AiService.commandsIn("```sh\n" + "x".repeat(400) + "\n```")).isEmpty();
        assertThat(AiService.commandsIn("no code here")).isEmpty();
    }

    @Test
    void withoutAKeyThereIsNoAssistantAndAskingSaysSo() {
        AiService off = new AiService(null, null, "", "https://ai.example.com/v1", "test-model", Duration.ofSeconds(5), Duration.ofSeconds(30), 0.2, 100, 8192, 6, 6144, 2000, 50, 30, 4);
        assertThat(off.enabled()).isFalse();
        assertThat(off.endpoint()).isNull();
        assertThatThrownBy(() -> off.ask("someone", true, "h", "why?", List.of(), List.of()))
                .isInstanceOf(AiFailure.class).extracting(e -> ((AiFailure) e).kind).isEqualTo(AiFailure.Kind.NOT_CONFIGURED);
    }

    private static List<AiService.Exchange> chat(int n) {
        List<AiService.Exchange> l = new ArrayList<>();
        for (int i = 1; i <= n; i++) l.add(new AiService.Exchange("question " + i, "answer " + i));
        return l;
    }

    @Test
    void earlierExchangesAreCappedKeepTheNewestAndStayInOrder() {
        AiService s = service(8192);
        List<AiService.Exchange> kept = s.earlierExchanges(chat(10));
        assertThat(kept).hasSize(6);
        assertThat(kept.get(0).question()).isEqualTo("question 5");
        assertThat(kept.get(5).question()).isEqualTo("question 10");
        assertThat(s.earlierExchanges(null)).isEmpty();
        assertThat(s.earlierExchanges(List.of())).isEmpty();
    }

    @Test
    void earlierExchangesAreRedactedCutToSizeAndFitTheByteBudget() {
        AiService s = service(8192);
        var secret = new AiService.Exchange("my DB_PASSWORD=hunter2 is wrong", "use the token ghp_" + "a".repeat(36) + " instead");
        var big = new AiService.Exchange("q", "x".repeat(10_000));
        List<AiService.Exchange> kept = s.earlierExchanges(List.of(secret, big));
        assertThat(kept).hasSize(2);
        assertThat(kept.get(0).question()).doesNotContain("hunter2").contains("[redacted]");
        assertThat(kept.get(0).answer()).doesNotContain("ghp_");
        assertThat(kept.get(1).answer().length()).isLessThan(4100);
        // a budget too small for the newest exchange keeps none of the older ones either: they would no longer follow on
        List<AiService.Exchange> lots = new ArrayList<>();
        for (int i = 0; i < 6; i++) lots.add(new AiService.Exchange("q" + i, "y".repeat(3500)));
        assertThat(s.earlierExchanges(lots).stream().mapToInt(e -> e.question().length() + e.answer().length()).sum()).isLessThanOrEqualTo(6144);
    }

    @Test
    void emptyQuestionsOrAnswersAreSkipped() {
        AiService s = service(8192);
        assertThat(s.earlierExchanges(List.of(new AiService.Exchange("", "a"), new AiService.Exchange("q", " "), new AiService.Exchange("q", "a")))).hasSize(1);
    }

    @Test
    void aKeyAloneIsNotEnoughTheServicesAddressAndModelAreNeededToo() {
        for (String[] set : new String[][] {{"k", "", "m"}, {"k", "https://ai.example.com/v1", ""}, {"k", "  ", "  "}, {"", "https://ai.example.com/v1", "m"}}) {
            AiService s = new AiService(null, null, set[0], set[1], set[2], Duration.ofSeconds(5), Duration.ofSeconds(30), 0.2, 100, 8192, 6, 6144, 2000, 50, 30, 4);
            assertThat(s.enabled()).as(String.join("|", set)).isFalse();
        }
        AiService noAddress = new AiService(null, null, "k", "", "", Duration.ofSeconds(5), Duration.ofSeconds(30), 0.2, 100, 8192, 6, 6144, 2000, 50, 30, 4);
        assertThat(noAddress.setupProblem()).contains("The key is set", "SHELLOGUE_AI_BASE_URL and SHELLOGUE_AI_MODEL are not").doesNotContain("k\"");
        assertThat(new AiService(null, null, "", "x", "y", Duration.ofSeconds(5), Duration.ofSeconds(30), 0.2, 100, 8192, 6, 6144, 2000, 50, 30, 4).setupProblem()).contains("No key");
        assertThat(new AiService(null, null, "k", "https://ai.example.com/v1", "m", Duration.ofSeconds(5), Duration.ofSeconds(30), 0.2, 100, 8192, 6, 6144, 2000, 50, 30, 4).enabled()).isTrue();
    }
}
