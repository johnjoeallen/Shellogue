package io.shellogue.ssh;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import io.shellogue.auth.AppUser;
import io.shellogue.auth.AppUserRepository;

/** What the browser needs to list its hosts and conversations. A user only ever sees hosts they were granted. */
@RestController
public class ShellApiController {

    private final HostService hosts;
    private final ConversationRepository conversations;
    private final AppUserRepository users;
    private final ShellSessions sessions;

    ShellApiController(HostService hosts, ConversationRepository conversations, AppUserRepository users, ShellSessions sessions) {
        this.hosts = hosts;
        this.conversations = conversations;
        this.users = users;
        this.sessions = sessions;
    }

    private AppUser user(Principal p) {
        return users.findByUsernameIgnoreCase(p.getName()).filter(AppUser::enabled)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    @GetMapping("/api/hosts")
    List<Map<String, Object>> hosts(Principal p) {
        return hosts.accessibleTo(user(p).id()).stream()
                .map(h -> Map.<String, Object>of("id", h.id().toString(), "name", h.name(), "hostname", h.hostname(), "account", h.account(), "fingerprint", h.hostKeyFingerprint()))
                .toList();
    }

    @GetMapping("/api/conversations")
    List<Map<String, Object>> list(Principal p) {
        AppUser u = user(p);
        var allowed = hosts.accessibleTo(u.id()).stream().map(Host::id).toList();
        return conversations.findAllByUserIdOrderByCreatedAtAsc(u.id()).stream()
                .filter(c -> allowed.contains(c.hostId()))
                .map(c -> Map.<String, Object>of("id", c.id().toString(), "title", c.title(),
                        "host", hosts.find(c.hostId()).map(Host::name).orElse(""), "attached", sessions.exists(c.id())))
                .toList();
    }

    public record NewConversation(String host, String title) { }

    @PostMapping("/api/conversations")
    Map<String, Object> create(Principal p, @RequestBody NewConversation req) {
        AppUser u = user(p);
        Host h = hosts.findByName(req.host() == null ? "" : req.host())
                .filter(x -> hosts.canUse(u.id(), x.id()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "no access to that host"));
        String title = req.title() == null || req.title().isBlank() ? "New conversation on " + h.name() : req.title().strip();
        if (title.length() > 80) title = title.substring(0, 80);
        Conversation c = conversations.save(new Conversation(u.id(), h.id(), title));
        return Map.of("id", c.id().toString(), "title", c.title(), "host", h.name());
    }
}
