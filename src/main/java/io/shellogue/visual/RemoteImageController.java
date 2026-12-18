package io.shellogue.visual;

import java.security.Principal;
import java.time.Duration;
import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import io.shellogue.auth.AuditService;
import io.shellogue.auth.ClientIp;
import io.shellogue.auth.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;

/**
 * One remote image, fetched by the server when the person asks for it (a click, or /images). A POST with the CSRF token,
 * so another site cannot make a signed-in browser trigger a fetch, and the image comes back as bytes the page draws from a
 * blob address: the page's policy never has to allow remote images. Audited by host only.
 */
@RestController
class RemoteImageController {

    record Request(String url) { }

    private final RemoteImages images;
    private final AuditService audit;
    private final RateLimiter perUser = new RateLimiter(60, Duration.ofMinutes(1));

    RemoteImageController(RemoteImages images, AuditService audit) {
        this.images = images;
        this.audit = audit;
    }

    @PostMapping("/api/image")
    ResponseEntity<?> fetch(Principal p, HttpServletRequest http, @RequestBody Request body) {
        if (!images.enabled()) return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        String host = RemoteImages.hostOf(body.url() == null ? "" : body.url());
        if (!perUser.tryAcquire(p.getName())) {
            return error(HttpStatus.TOO_MANY_REQUESTS, RemoteImages.Kind.BUSY, "You are loading images too quickly. Wait a moment.");
        }
        try {
            RemoteImages.Image image = images.fetch(body.url());
            audit.recordQuietly(p.getName(), "image.fetch", host, image.bytes().length + " bytes", ClientIp.of(http));
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType("image/" + image.type()))
                    .header("X-Content-Type-Options", "nosniff")
                    .cacheControl(CacheControl.noStore().cachePrivate())
                    .body(image.bytes());
        } catch (RemoteImages.Failure f) {
            audit.recordQuietly(p.getName(), "image.fetch.refused", host, f.kind().name().toLowerCase(), ClientIp.of(http));
            return error(status(f.kind()), f.kind(), f.getMessage());
        }
    }

    private static HttpStatus status(RemoteImages.Kind kind) {
        return switch (kind) {
            case DISABLED -> HttpStatus.NOT_FOUND;
            case BAD_REQUEST -> HttpStatus.BAD_REQUEST;
            case REFUSED -> HttpStatus.FORBIDDEN;
            case UNAVAILABLE -> HttpStatus.BAD_GATEWAY;
            case TOO_LARGE -> HttpStatus.CONTENT_TOO_LARGE;
            case NOT_AN_IMAGE -> HttpStatus.UNSUPPORTED_MEDIA_TYPE;
            case BUSY -> HttpStatus.TOO_MANY_REQUESTS;
        };
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, RemoteImages.Kind kind, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(Map.of("kind", kind.name(), "message", message));
    }
}
