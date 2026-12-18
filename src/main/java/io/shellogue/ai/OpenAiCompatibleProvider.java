package io.shellogue.ai;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Any provider that speaks the OpenAI chat-completions format, which includes DeepSeek. The address is fixed by whoever
 * runs the server, nothing in a request can change it, and the key is only ever put in the Authorization header: it is
 * never logged, never part of an error, and never sent anywhere else.
 */
final class OpenAiCompatibleProvider implements AiProvider {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleProvider.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final RestClient client;
    private final String endpoint;
    private final String model;
    private final double temperature;
    private final int maxTokens;
    private final String key;

    OpenAiCompatibleProvider(String baseUrl, String key, String model, Duration timeout, double temperature, int maxTokens) {
        URI base = URI.create(baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl);
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
        factory.setReadTimeout(timeout);
        this.client = RestClient.builder().baseUrl(base.toString()).requestFactory(factory).build();
        this.endpoint = base.getHost() + (base.getPort() > 0 ? ":" + base.getPort() : "");
        this.model = model;
        this.temperature = temperature;
        this.maxTokens = maxTokens;
        this.key = key;
    }

    @Override public String endpoint() { return endpoint; }

    @Override public String model() { return model; }

    @Override
    public String complete(List<Message> messages) throws AiFailure {
        List<Map<String, String>> wire = new ArrayList<>();
        for (Message m : messages) wire.add(Map.of("role", m.role(), "content", m.content()));
        Map<String, Object> body = Map.of("model", model, "messages", wire, "temperature", temperature, "max_tokens", maxTokens, "stream", false);
        String reply;
        try {
            reply = client.post().uri("/chat/completions").contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                    .headers(h -> h.setBearerAuth(key)).body(JSON.writeValueAsString(body)).retrieve().body(String.class);
        } catch (RestClientResponseException e) {
            int status = e.getStatusCode().value(); // the body is not logged: it can echo the request
            log.warn("AI provider {} answered {}", endpoint, status);
            if (status == 401 || status == 403) throw new AiFailure(AiFailure.Kind.PROVIDER, "The AI provider refused the server's key. An administrator needs to check it.");
            if (status == 402) throw new AiFailure(AiFailure.Kind.PROVIDER, "The AI provider says the account is out of credit.");
            if (status == 429) throw new AiFailure(AiFailure.Kind.BUSY, "The AI provider is busy. Try again in a moment.");
            throw new AiFailure(AiFailure.Kind.PROVIDER, "The AI provider could not answer (" + status + ").");
        } catch (ResourceAccessException e) {
            log.warn("AI provider {} unreachable: {}", endpoint, e.getClass().getSimpleName());
            boolean slow = e.getCause() instanceof java.net.http.HttpTimeoutException || e.getCause() instanceof java.net.SocketTimeoutException;
            throw new AiFailure(slow ? AiFailure.Kind.TIMEOUT : AiFailure.Kind.PROVIDER,
                    slow ? "The AI provider took too long to answer." : "Could not reach the AI provider.");
        } catch (RuntimeException e) {
            log.warn("AI provider {} failed: {}", endpoint, e.getClass().getSimpleName());
            throw new AiFailure(AiFailure.Kind.PROVIDER, "The AI provider could not answer.");
        }
        try {
            JsonNode text = JSON.readTree(reply).path("choices").path(0).path("message").path("content");
            if (!text.isString() || text.asString().isBlank()) throw new AiFailure(AiFailure.Kind.PROVIDER, "The AI provider sent an empty answer.");
            return text.asString();
        } catch (AiFailure e) {
            throw e;
        } catch (RuntimeException e) {
            throw new AiFailure(AiFailure.Kind.PROVIDER, "The AI provider sent an answer that could not be read.");
        }
    }
}
