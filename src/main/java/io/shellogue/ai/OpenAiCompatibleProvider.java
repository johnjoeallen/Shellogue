package io.shellogue.ai;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Any service that speaks the OpenAI chat-completions format, streamed. The address is fixed by whoever runs the server,
 * nothing in a request can change it, and the key is only ever put in the Authorization header: it is never logged, never
 * part of an error, and never sent anywhere else.
 *
 * <p>The answer is read as it is written. A service that is slow to start, or that stalls half way, is cut off after the
 * idle time with nothing received, and nothing runs longer than the maximum time.
 */
final class OpenAiCompatibleProvider implements AiProvider {

    private static final Logger log = LoggerFactory.getLogger(OpenAiCompatibleProvider.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_PLAIN_BODY = 1024 * 1024;

    /** One thread that checks, once a second, whether any answer being read has stalled or run too long. */
    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "ai-watchdog");
        t.setDaemon(true);
        return t;
    });

    private final HttpClient client;
    private final URI url;
    private final String endpoint;
    private final String model;
    private final double temperature;
    private final int maxTokens;
    private final String key;
    private final Duration idle;
    private final Duration maxDuration;

    OpenAiCompatibleProvider(String baseUrl, String key, String model, Duration idle, Duration maxDuration, double temperature, int maxTokens) {
        URI base = URI.create(baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl);
        this.client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.url = URI.create(base + "/chat/completions");
        this.endpoint = base.getHost() + (base.getPort() > 0 ? ":" + base.getPort() : "");
        this.model = model;
        this.temperature = temperature;
        this.maxTokens = maxTokens;
        this.key = key;
        this.idle = idle;
        this.maxDuration = maxDuration;
    }

    @Override public String endpoint() { return endpoint; }

    @Override public String model() { return model; }

    @Override
    public String stream(List<Message> messages, Consumer<String> onText) throws AiFailure {
        List<Map<String, String>> wire = new ArrayList<>();
        for (Message m : messages) wire.add(Map.of("role", m.role(), "content", m.content()));
        String body = JSON.writeValueAsString(Map.of("model", model, "messages", wire, "temperature", temperature, "max_tokens", maxTokens, "stream", true));
        HttpRequest request = HttpRequest.newBuilder(url).timeout(idle)
                .header("Authorization", "Bearer " + key).header("Content-Type", "application/json").header("Accept", "text/event-stream, application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<InputStream> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (HttpTimeoutException e) {
            log.warn("AI service {} did not start answering in time", endpoint);
            throw new AiFailure(AiFailure.Kind.TIMEOUT, "The AI service took too long to start answering.");
        } catch (IOException e) {
            log.warn("AI service {} unreachable: {}", endpoint, e.getClass().getSimpleName());
            throw new AiFailure(AiFailure.Kind.PROVIDER, "Could not reach the AI service.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AiFailure(AiFailure.Kind.PROVIDER, "The question was cancelled.");
        } catch (RuntimeException e) { // a malformed address or the like: the settings are wrong, not the question
            log.warn("AI service {} request could not be made: {}", endpoint, e.getClass().getSimpleName());
            throw new AiFailure(AiFailure.Kind.PROVIDER, "The AI service could not be called. An administrator needs to check its settings.");
        }
        int status = response.statusCode();
        if (status != 200) {
            closeQuietly(response.body()); // the body is not read or logged: it can echo the request
            log.warn("AI service {} answered {}", endpoint, status);
            if (status == 401 || status == 403) throw new AiFailure(AiFailure.Kind.PROVIDER, "The AI service refused the server's key. An administrator needs to check it.");
            if (status == 402) throw new AiFailure(AiFailure.Kind.PROVIDER, "The AI service says the account is out of credit.");
            if (status == 429) throw new AiFailure(AiFailure.Kind.BUSY, "The AI service is busy. Try again in a moment.");
            throw new AiFailure(AiFailure.Kind.PROVIDER, "The AI service could not answer (" + status + ").");
        }
        return read(response, onText);
    }

    private String read(HttpResponse<InputStream> response, Consumer<String> onText) throws AiFailure {
        InputStream in = response.body();
        long started = System.nanoTime();
        AtomicLong lastActivity = new AtomicLong(started);
        AtomicBoolean timedOut = new AtomicBoolean();
        ScheduledFuture<?> dog = WATCHDOG.scheduleAtFixedRate(() -> {
            long now = System.nanoTime();
            if (now - lastActivity.get() > idle.toNanos() || now - started > maxDuration.toNanos()) {
                timedOut.set(true);
                closeQuietly(in); // unblocks the read below
            }
        }, 500, 500, TimeUnit.MILLISECONDS);
        StringBuilder all = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String type = response.headers().firstValue("content-type").orElse("").toLowerCase();
            if (type.contains("json") && !type.contains("event-stream")) { // a service that ignored "stream": one answer, all at once
                String whole = readAtMost(reader);
                String text = textOf(whole, "message");
                if (text != null && !text.isEmpty()) { all.append(text); onText.accept(text); }
            } else {
                String line;
                while ((line = reader.readLine()) != null) {
                    lastActivity.set(System.nanoTime()); // comment lines used as keep-alives count too
                    if (!line.startsWith("data:")) continue;
                    String data = line.substring(5).strip();
                    if (data.isEmpty()) continue;
                    if (data.equals("[DONE]")) break;
                    String piece = textOf(data, "delta");
                    if (piece != null && !piece.isEmpty()) { all.append(piece); onText.accept(piece); }
                }
            }
        } catch (IOException e) {
            if (timedOut.get()) throw timeout();
            log.warn("AI service {} connection interrupted: {}", endpoint, e.getClass().getSimpleName());
            throw new AiFailure(AiFailure.Kind.PROVIDER, "The connection to the AI service was interrupted.");
        } finally {
            dog.cancel(false);
        }
        if (timedOut.get()) throw timeout();
        if (all.toString().isBlank()) throw new AiFailure(AiFailure.Kind.PROVIDER, "The AI service sent an empty answer.");
        return all.toString();
    }

    private AiFailure timeout() {
        log.warn("AI service {} stopped answering or ran too long", endpoint);
        return new AiFailure(AiFailure.Kind.TIMEOUT, "The AI service stopped answering.");
    }

    /** The text in one chunk ({@code delta}) or one whole answer ({@code message}); an error object from the service is a failure. */
    private static String textOf(String json, String field) throws AiFailure {
        try {
            JsonNode node = JSON.readTree(json);
            if (node.has("error")) throw new AiFailure(AiFailure.Kind.PROVIDER, "The AI service reported an error.");
            JsonNode text = node.path("choices").path(0).path(field).path("content");
            return text.isString() ? text.asString() : null;
        } catch (AiFailure e) {
            throw e;
        } catch (RuntimeException e) {
            throw new AiFailure(AiFailure.Kind.PROVIDER, "The AI service sent an answer that could not be read.");
        }
    }

    private static String readAtMost(BufferedReader reader) throws IOException {
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[8192];
        int n;
        while ((n = reader.read(buf)) > 0 && sb.length() < MAX_PLAIN_BODY) sb.append(buf, 0, n);
        return sb.toString();
    }

    private static void closeQuietly(InputStream in) {
        try { in.close(); } catch (IOException | RuntimeException ignored) { /* already closed */ }
    }
}
