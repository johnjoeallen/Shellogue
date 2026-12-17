package io.shellogue.ssh;

import java.security.Principal;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import io.shellogue.auth.AppUserRepository;

/** Administrator view of the sandbox VM connection: the control key to install, and who has a sandbox. */
@Controller
@ConditionalOnProperty(name = "shellogue.demo.enabled", havingValue = "true")
class DemoAdminController {

    private final DemoSandboxService demo;
    private final SshConnector connector;
    private final AppUserRepository users;
    private final String target;

    DemoAdminController(DemoSandboxService demo, SshConnector connector, AppUserRepository users,
                        @org.springframework.beans.factory.annotation.Value("${shellogue.demo.control-user}") String user,
                        @org.springframework.beans.factory.annotation.Value("${shellogue.demo.sandbox-host}") String host,
                        @org.springframework.beans.factory.annotation.Value("${shellogue.demo.control-port}") int port) {
        this.target = user + "@" + host + ":" + port;
        this.demo = demo;
        this.connector = connector;
        this.users = users;
    }

    @GetMapping("/admin/demo")
    String page(Model m) {
        return render(m, null);
    }

    @PostMapping("/admin/demo/destroy")
    String destroy(Model m, Principal p, @RequestParam UUID user, @RequestParam String image) {
        String error = null;
        try {
            demo.destroy(users.findById(user).orElseThrow(), image);
        } catch (RuntimeException e) {
            error = e.getMessage();
        }
        return render(m, error);
    }

    private String render(Model m, String error) {
        m.addAttribute("controlKey", connector.controlPublicKey());
        m.addAttribute("images", demo.images());
        m.addAttribute("sandboxes", demo.overview());
        m.addAttribute("waiting", demo.waiting());
        m.addAttribute("problem", demo.connectionProblem());
        m.addAttribute("target", target);
        m.addAttribute("error", error);
        return "demo";
    }
}
