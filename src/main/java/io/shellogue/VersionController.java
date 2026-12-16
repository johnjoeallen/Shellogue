package io.shellogue;

import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Which build is running. Open pages poll this to find out they are out of date. Public and carries nothing else. */
@RestController
public class VersionController {
    private final Version version;

    public VersionController(Version version) { this.version = version; }

    @GetMapping("/api/version")
    public ResponseEntity<Map<String, String>> version() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("v", version.value()));
    }
}
