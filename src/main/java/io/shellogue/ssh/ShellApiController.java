package io.shellogue.ssh;

import java.security.Principal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;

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
        UUID me = user(p).id();
        return hosts.accessibleTo(me).stream()
                .map(h -> Map.<String, Object>of("id", h.id().toString(), "name", h.name(), "hostname", h.hostname(),
                        "accounts", hosts.accountsFor(me, h.id()), "fingerprint", h.hostKeyFingerprint()))
                .toList();
    }

    @GetMapping("/api/conversations")
    List<Map<String, Object>> list(Principal p) {
        AppUser u = user(p);
        return conversations.findAllByUserIdOrderByCreatedAtAsc(u.id()).stream()
                .filter(c -> hosts.canUse(u.id(), c.hostId(), c.account()))
                .map(c -> Map.<String, Object>of("id", c.id().toString(), "title", c.title(), "account", c.account(),
                        "host", hosts.find(c.hostId()).map(Host::name).orElse(""), "attached", sessions.exists(c.id()),
                        // Terminals still running for this conversation, so a reloaded page can attach to them again.
                        "terminals", sessions.existing(c.id()).map(ShellSession::terminalInfos).orElse(List.of()).stream()
                                .map(x -> Map.<String, Object>of("id", x.id(), "n", x.number())).toList()))
                .toList();
    }

    /** Ends one terminal, and what runs in it. Needs no socket and no connection to the host. */
    @org.springframework.web.bind.annotation.DeleteMapping("/api/conversations/{conversation}/terminals/{terminal}")
    ResponseEntity<Void> closeTerminal(Principal p, @org.springframework.web.bind.annotation.PathVariable String conversation,
                                       @org.springframework.web.bind.annotation.PathVariable String terminal) {
        UUID conv;
        try {
            conv = UUID.fromString(conversation);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.notFound().build();
        }
        return sessions.closeTerminal(p.getName(), conv, terminal) ? ResponseEntity.noContent().build() : ResponseEntity.notFound().build();
    }

    public record NewConversation(String host, String account, String title) { }

    @PostMapping("/api/conversations")
    Map<String, Object> create(Principal p, @RequestBody NewConversation req) {
        AppUser u = user(p);
        Host h = hosts.findByName(req.host() == null ? "" : req.host())
                .filter(x -> hosts.canUse(u.id(), x.id()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN, "no access to that host"));
        List<String> mine = hosts.accountsFor(u.id(), h.id());
        String account = req.account() == null || req.account().isBlank() ? (mine.size() == 1 ? mine.get(0) : "") : req.account();
        if (!mine.contains(account)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "no access to that account");
        String title = req.title() == null || req.title().isBlank() ? "New conversation on " + h.name() : req.title().strip();
        if (title.length() > 80) title = title.substring(0, 80);
        Conversation c = conversations.save(new Conversation(u.id(), h.id(), account, title));
        return Map.of("id", c.id().toString(), "title", c.title(), "host", h.name(), "account", account);
    }
}
