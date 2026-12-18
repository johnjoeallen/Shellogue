package io.shellogue.ai;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;

/** A local stand-in for an OpenAI-compatible provider: records what it is sent and answers as told. Nothing leaves the machine. */
final class FakeProvider implements AutoCloseable {

    record Seen(String path, String authorization, String body) { }

    final HttpServer server;
    final List<Seen> seen = new CopyOnWriteArrayList<>();
    final AtomicInteger status = new AtomicInteger(200);
    volatile String answer = "Disk usage is high on /var.\n\n```sh\ndf -h /var\ndu -xh /var --max-depth=1\n```";
    volatile long delayMillis = 0;

    FakeProvider() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            seen.add(new Seen(ex.getRequestURI().getPath(), ex.getRequestHeaders().getFirst("Authorization"), body));
            if (delayMillis > 0) try { Thread.sleep(delayMillis); } catch (InterruptedException ignored) { }
            int code = status.get();
            byte[] out = (code == 200
                    ? "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":" + new tools.jackson.databind.json.JsonMapper().writeValueAsString(answer) + "}}]}"
                    : "{\"error\":{\"message\":\"the key sk-leaky-secret-value was rejected\"}}").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(code, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
    }

    String baseUrl() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    @Override public void close() { server.stop(0); }
}
