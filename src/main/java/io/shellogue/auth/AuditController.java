package io.shellogue.auth;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

/** The audit log, read-only, for administrators. */
@Controller
public class AuditController {

    private static final int PAGE = 100;

    private final AuditService audit;

    public AuditController(AuditService audit) { this.audit = audit; }

    @GetMapping("/admin/audit")
    String page(@RequestParam(required = false) Long before, Model m) {
        var events = audit.recent(PAGE, before);
        m.addAttribute("events", events);
        m.addAttribute("verification", audit.verify());
        m.addAttribute("next", events.size() == PAGE ? events.get(events.size() - 1).seq() : null);
        return "audit";
    }
}
