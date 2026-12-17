package io.shellogue.ssh;

import java.security.Principal;
import java.util.UUID;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;

import io.shellogue.auth.AuditService;

/** Administrators can see which programs Shellogue has learned need a terminal on which host, and remove one that was wrong. */
@Controller
class AdminTerminalController {

    private final TerminalPrograms programs;
    private final AuditService audit;

    AdminTerminalController(TerminalPrograms programs, AuditService audit) {
        this.programs = programs;
        this.audit = audit;
    }

    @GetMapping("/admin/terminal-programs")
    String list(Model m) {
        m.addAttribute("entries", programs.all());
        return "terminal-programs";
    }

    @PostMapping("/admin/terminal-programs/{id}/remove")
    String remove(@PathVariable UUID id, Principal p) {
        var entry = programs.all().stream().filter(e -> e.id().equals(id)).findFirst();
        if (entry.isPresent() && programs.remove(id)) {
            audit.record(p.getName(), "terminal.forgot", entry.get().hostName(), entry.get().program());
        }
        return "redirect:/admin/terminal-programs";
    }
}
