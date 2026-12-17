package io.shellogue.ssh;

import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
class WebSocketConfig implements WebSocketConfigurer {

    private final ShellSocketHandler handler;
    private final TerminalSocketHandler terminalHandler;

    private final String[] allowedOrigins;

    WebSocketConfig(ShellSocketHandler handler, TerminalSocketHandler terminalHandler,
                    @Value("${shellogue.allowed-origins:}") String[] allowedOrigins) {
        this.handler = handler;
        this.terminalHandler = terminalHandler;
        this.allowedOrigins = allowedOrigins;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        var reg = registry.addHandler(handler, "/ws/shell");
        var terminalReg = registry.addHandler(terminalHandler, "/ws/terminal");
        // Empty: same-origin only, which blocks cross-site WebSocket hijacking. Behind the Ignition proxy the public
        // host is not forwarded, so the same-origin check rejects every browser handshake unless the origins are
        // listed (the fix fibelisk and tetrolisk use). Only list origins you control.
        String[] patterns = java.util.Arrays.stream(allowedOrigins == null ? new String[0] : allowedOrigins)
                .map(String::strip).filter(s -> !s.isEmpty()).toArray(String[]::new);
        if (patterns.length > 0) {
            reg.setAllowedOriginPatterns(patterns);
            terminalReg.setAllowedOriginPatterns(patterns);
        }
    }

    /** Tomcat's default text message limit is 8 KiB; commands may be up to 64 KiB. */
    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> webSocketLimits() {
        return factory -> factory.addContextCustomizers(ctx -> ctx.addParameter("org.apache.tomcat.websocket.textBufferSize", String.valueOf(128 * 1024)));
    }
}
