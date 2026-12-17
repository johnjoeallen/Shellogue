package io.shellogue.visual;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.JsonNode;

/**
 * Turns output the page already has into a dataset, for the simulated demo shell (live shells get their dataset with the
 * end of each command). Signed-in users only, and nothing it is given is stored.
 */
@RestController
class VisualiseController {

    record Request(String command, String output, String as) { }

    private final Visualiser visualiser;

    VisualiseController(Visualiser visualiser) { this.visualiser = visualiser; }

    @PostMapping("/api/visualise")
    ResponseEntity<JsonNode> visualise(@RequestBody Request body) {
        if (body == null || body.command() == null || body.output() == null) return ResponseEntity.badRequest().build();
        if (body.output().length() > Visualiser.MAX_OUTPUT) return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).build();
        boolean forced = body.as() != null && !body.as().isBlank();
        if (forced && !visualiser.knows(body.as())) return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        String clean = OutputSanitizer.clean(body.output());
        JsonNode ds = forced ? visualiser.visualiseAs(body.command(), clean, body.as()) : visualiser.visualise(body.command(), clean);
        return ds == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(ds);
    }
}
