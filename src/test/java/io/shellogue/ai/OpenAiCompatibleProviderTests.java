package io.shellogue.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/** The wire format, the streaming and the failure messages, against a local stand-in for the service. */
class OpenAiCompatibleProviderTests {

    private static OpenAiCompatibleProvider provider(FakeProvider f, Duration idle) {
        return new OpenAiCompatibleProvider(f.baseUrl(), "test-key-123", "test-model", idle, Duration.ofSeconds(30), 0.2, 256);
    }

    private static final List<AiProvider.Message> HELLO = List.of(new AiProvider.Message("system", "be brief"), new AiProvider.Message("user", "hi"));

    @Test
    void postsAStreamingChatCompletionWithTheKeyOnlyInTheAuthorizationHeader() throws Exception {
        try (FakeProvider f = new FakeProvider()) {
            f.answer = "hello there";
            assertThat(provider(f, Duration.ofSeconds(5)).complete(HELLO)).isEqualTo("hello there");
            FakeProvider.Seen s = f.seen.get(0);
            assertThat(s.path()).isEqualTo("/chat/completions");
            assertThat(s.authorization()).isEqualTo("Bearer test-key-123");
            assertThat(s.body()).contains("\"model\":\"test-model\"", "\"stream\":true", "\"max_tokens\":256", "be brief", "\"role\":\"user\"")
                    .doesNotContain("test-key-123");
        }
    }

    @Test
    void theAnswerArrivesInPiecesInOrderAndTheWholeIsReturned() throws Exception {
        try (FakeProvider f = new FakeProvider()) {
            f.answer = "The quick brown fox jumps over the lazy dog, twice.";
            List<String> pieces = new ArrayList<>();
            String whole = provider(f, Duration.ofSeconds(5)).stream(HELLO, pieces::add);
            assertThat(pieces.size()).as("more than one piece").isGreaterThan(3);
            assertThat(String.join("", pieces)).isEqualTo(f.answer).isEqualTo(whole);
        }
    }

    @Test
    void multiByteTextSurvivesBeingSplitIntoPieces() throws Exception {
        try (FakeProvider f = new FakeProvider()) {
            f.answer = "Größe: 5 GB — ünïcode ✓ 漢字 done";
            assertThat(provider(f, Duration.ofSeconds(5)).complete(HELLO)).isEqualTo(f.answer);
        }
    }

    @Test
    void keepAliveLinesAreIgnored() throws Exception {
        try (FakeProvider f = new FakeProvider()) {
            f.keepAlives = true;
            f.answer = "still fine";
            assertThat(provider(f, Duration.ofSeconds(5)).complete(HELLO)).isEqualTo("still fine");
        }
    }

    @Test
    void aServiceThatIgnoresStreamingAndSendsOneJsonAnswerStillWorks() throws Exception {
        try (FakeProvider f = new FakeProvider()) {
            f.plainJson = true;
            f.answer = "all at once";
            List<String> pieces = new ArrayList<>();
            assertThat(provider(f, Duration.ofSeconds(5)).stream(HELLO, pieces::add)).isEqualTo("all at once");
            assertThat(pieces).containsExactly("all at once");
        }
    }

    @Test
    void failuresAreFriendlyAndNeverCarryTheKeyOrTheServicesReply() throws Exception {
        try (FakeProvider f = new FakeProvider()) {
            for (int code : new int[] {401, 402, 429, 500}) {
                f.status.set(code);
                assertThatThrownBy(() -> provider(f, Duration.ofSeconds(5)).complete(HELLO))
                        .isInstanceOf(AiFailure.class)
                        .satisfies(e -> assertThat(e.getMessage()).doesNotContain("test-key-123", "leaky", "sk-").contains("AI service"));
            }
            f.status.set(429);
            assertThatThrownBy(() -> provider(f, Duration.ofSeconds(5)).complete(HELLO)).extracting(e -> ((AiFailure) e).kind).isEqualTo(AiFailure.Kind.BUSY);
            f.status.set(401);
            assertThatThrownBy(() -> provider(f, Duration.ofSeconds(5)).complete(HELLO)).hasMessageContaining("refused the server's key");
        }
    }

    @Test
    void aServiceThatNeverStartsAnsweringTimesOut() throws Exception {
        try (FakeProvider f = new FakeProvider()) {
            f.headerDelayMillis = 2000;
            assertThatThrownBy(() -> provider(f, Duration.ofMillis(300)).complete(HELLO))
                    .isInstanceOf(AiFailure.class).extracting(e -> ((AiFailure) e).kind).isEqualTo(AiFailure.Kind.TIMEOUT);
        }
    }

    @Test
    void anAnswerThatStallsHalfWayIsCutOffAfterTheIdleTimeAndKeepsWhatArrived() throws Exception {
        try (FakeProvider f = new FakeProvider()) {
            f.answer = "x".repeat(70);
            f.stallAfterChunks = 3;
            f.stallMillis = 6000;
            List<String> pieces = new ArrayList<>();
            long started = System.nanoTime();
            assertThatThrownBy(() -> provider(f, Duration.ofSeconds(1)).stream(HELLO, pieces::add))
                    .isInstanceOf(AiFailure.class).extracting(e -> ((AiFailure) e).kind).isEqualTo(AiFailure.Kind.TIMEOUT);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).as("cut off by the idle time, not left to finish").isLessThan(Duration.ofSeconds(5));
            assertThat(pieces).hasSize(3);
        }
    }

    @Test
    void aSlowButSteadyAnswerIsNotCutOffBecauseEachPieceResetsTheIdleTime() throws Exception {
        try (FakeProvider f = new FakeProvider()) {
            f.answer = "y".repeat(70); // ten pieces, 300 ms apart: about 3 s in all, against a 1 s idle time
            f.chunkDelayMillis = 300;
            assertThat(provider(f, Duration.ofSeconds(1)).complete(HELLO)).isEqualTo(f.answer);
        }
    }

    @Test
    void nothingRunsLongerThanTheMaximumEvenIfPiecesKeepComing() throws Exception {
        try (FakeProvider f = new FakeProvider()) {
            f.answer = "z".repeat(700);
            f.chunkDelayMillis = 100;
            var p = new OpenAiCompatibleProvider(f.baseUrl(), "k", "m", Duration.ofSeconds(5), Duration.ofSeconds(1), 0.2, 10);
            assertThatThrownBy(() -> p.complete(HELLO)).isInstanceOf(AiFailure.class).extracting(e -> ((AiFailure) e).kind).isEqualTo(AiFailure.Kind.TIMEOUT);
        }
    }

    @Test
    void anEmptyAnswerIsReportedAsSuch() throws Exception {
        try (FakeProvider f = new FakeProvider()) {
            f.emptyStream = true;
            assertThatThrownBy(() -> provider(f, Duration.ofSeconds(5)).complete(HELLO)).hasMessage("The AI service sent an empty answer.");
        }
    }

    @Test
    void anUnreachableServiceIsReportedWithoutItsAddressDetails() {
        var p = new OpenAiCompatibleProvider("http://127.0.0.1:1", "k", "m", Duration.ofSeconds(2), Duration.ofSeconds(5), 0.2, 10);
        assertThatThrownBy(() -> p.complete(HELLO)).isInstanceOf(AiFailure.class).hasMessage("Could not reach the AI service.");
    }

    @Test
    void theEndpointIsTheHostNameOnly() {
        assertThat(new OpenAiCompatibleProvider("https://ai.example.com/v1/", "k", "m", Duration.ofSeconds(1), Duration.ofSeconds(1), 0.2, 10).endpoint()).isEqualTo("ai.example.com");
    }
}
