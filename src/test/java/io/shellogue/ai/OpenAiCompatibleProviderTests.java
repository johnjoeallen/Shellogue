package io.shellogue.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

/** The wire format and the failure messages, against a local stand-in for the provider. */
class OpenAiCompatibleProviderTests {

    private static OpenAiCompatibleProvider provider(FakeProvider f, Duration timeout) {
        return new OpenAiCompatibleProvider(f.baseUrl(), "test-key-123", "deepseek-chat", timeout, 0.2, 256);
    }

    private static final List<AiProvider.Message> HELLO = List.of(new AiProvider.Message("system", "be brief"), new AiProvider.Message("user", "hi"));

    @Test
    void postsChatCompletionsWithTheKeyOnlyInTheAuthorizationHeader() throws Exception {
        try (FakeProvider f = new FakeProvider()) {
            f.answer = "hello there";
            assertThat(provider(f, Duration.ofSeconds(5)).complete(HELLO)).isEqualTo("hello there");
            FakeProvider.Seen s = f.seen.get(0);
            assertThat(s.path()).isEqualTo("/chat/completions");
            assertThat(s.authorization()).isEqualTo("Bearer test-key-123");
            assertThat(s.body()).contains("\"model\":\"deepseek-chat\"", "\"stream\":false", "\"max_tokens\":256", "be brief", "\"role\":\"user\"")
                    .doesNotContain("test-key-123");
        }
    }

    @Test
    void failuresAreFriendlyAndNeverCarryTheKeyOrTheProvidersReply() throws Exception {
        try (FakeProvider f = new FakeProvider()) {
            for (int code : new int[] {401, 402, 429, 500}) {
                f.status.set(code);
                assertThatThrownBy(() -> provider(f, Duration.ofSeconds(5)).complete(HELLO))
                        .isInstanceOf(AiFailure.class)
                        .satisfies(e -> assertThat(e.getMessage()).doesNotContain("test-key-123", "leaky", "sk-").isNotBlank());
            }
            f.status.set(429);
            assertThatThrownBy(() -> provider(f, Duration.ofSeconds(5)).complete(HELLO)).extracting(e -> ((AiFailure) e).kind).isEqualTo(AiFailure.Kind.BUSY);
            f.status.set(401);
            assertThatThrownBy(() -> provider(f, Duration.ofSeconds(5)).complete(HELLO)).hasMessageContaining("refused the server's key");
        }
    }

    @Test
    void aSlowProviderTimesOut() throws Exception {
        try (FakeProvider f = new FakeProvider()) {
            f.delayMillis = 1500;
            assertThatThrownBy(() -> provider(f, Duration.ofMillis(300)).complete(HELLO))
                    .isInstanceOf(AiFailure.class).extracting(e -> ((AiFailure) e).kind).isEqualTo(AiFailure.Kind.TIMEOUT);
        }
    }

    @Test
    void anUnreachableProviderIsReportedWithoutItsAddressDetails() {
        var p = new OpenAiCompatibleProvider("http://127.0.0.1:1", "k", "m", Duration.ofSeconds(2), 0.2, 10);
        assertThatThrownBy(() -> p.complete(HELLO)).isInstanceOf(AiFailure.class).hasMessage("Could not reach the AI provider.");
    }

    @Test
    void theEndpointIsTheHostNameOnly() throws Exception {
        assertThat(new OpenAiCompatibleProvider("https://api.deepseek.com/", "k", "m", Duration.ofSeconds(1), 0.2, 10).endpoint()).isEqualTo("api.deepseek.com");
    }
}
