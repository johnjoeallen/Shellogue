package io.shellogue.ssh;

import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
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

    WebSocketConfig(ShellSocketHandler handler) { this.handler = handler; }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        // No setAllowedOrigins: the default is same-origin only, which is what we want.
        registry.addHandler(handler, "/ws/shell");
    }

    /** Tomcat's default text message limit is 8 KiB; commands may be up to 64 KiB. */
    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> webSocketLimits() {
        return factory -> factory.addContextCustomizers(ctx -> ctx.addParameter("org.apache.tomcat.websocket.textBufferSize", String.valueOf(128 * 1024)));
    }
}
