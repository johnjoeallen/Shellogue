package io.shellogue.ai;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.json.JsonMapper;

/**
 * A local stand-in for an OpenAI-compatible service: records what it is sent and answers as told, streamed in small pieces
 * the way a real one does. Nothing leaves the machine.
 */
final class FakeProvider implements AutoCloseable {

    record Seen(String path, String authorization, String body) { }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    final HttpServer server;
    final List<Seen> seen = new CopyOnWriteArrayList<>();
    final AtomicInteger status = new AtomicInteger(200);
    static final String DEFAULT_ANSWER = "Disk usage is high on /var.\n\n```sh\ndf -h /var\n```\n\nThen:\n\n```sh\ndu -xh /var --max-depth=1\n```";
    volatile String answer = DEFAULT_ANSWER;
    /** Wait this long before answering at all (before the headers). */
    volatile long headerDelayMillis = 0;
    /** Wait this long between pieces. */
    volatile long chunkDelayMillis = 0;
    /** After this many pieces, go quiet for {@link #stallMillis} (-1: never). */
    volatile int stallAfterChunks = -1;
    volatile long stallMillis = 0;
    /** Answer with one plain JSON body instead of a stream. */
    volatile boolean plainJson = false;
    /** Send a stream that ends without saying anything. */
    volatile boolean emptyStream = false;
    /** Send a keep-alive comment line before each piece. */
    volatile boolean keepAlives = false;

    FakeProvider() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.add(new Seen(ex.getRequestURI().getPath(), ex.getRequestHeaders().getFirst("Authorization"), body));
            sleep(headerDelayMillis);
            int code = status.get();
            if (code != 200) {
                byte[] out = "{\"error\":{\"message\":\"the key sk-leaky-secret-value was rejected\"}}".getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(code, out.length);
                ex.getResponseBody().write(out);
                ex.close();
                return;
            }
            if (plainJson) {
                byte[] out = ("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":" + JSON.writeValueAsString(answer) + "}}]}").getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(200, out.length);
                ex.getResponseBody().write(out);
                ex.close();
                return;
            }
            ex.getResponseHeaders().add("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0); // chunked
            try (OutputStream os = ex.getResponseBody()) {
                if (!emptyStream) {
                    int n = 0;
                    for (int i = 0; i < answer.length(); i += 7) {
                        if (n == stallAfterChunks) sleep(stallMillis);
                        if (keepAlives) { os.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8)); os.flush(); }
                        String piece = answer.substring(i, Math.min(answer.length(), i + 7));
                        os.write(("data: {\"choices\":[{\"delta\":{\"content\":" + JSON.writeValueAsString(piece) + "}}]}\n\n").getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        n++;
                        sleep(chunkDelayMillis);
                    }
                }
                os.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // the reader gave up, which is what a test of cutting a stalled answer wants
            }
        });
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool()); // a stalled answer must not hold up the next request
        server.start();
    }

    private static void sleep(long millis) {
        if (millis > 0) try { Thread.sleep(millis); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
    }

    String baseUrl() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    @Override public void close() { server.stop(0); }
}
