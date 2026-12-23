package org.taskplan.server.api;

import java.util.TreeSet;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.taskplan.server.core.ApiExceptions.ForbiddenException;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.PermissionTable.Rule;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code GET /api/v1/whoami}: the principal of the request and the rules in effect for it (PRD.md, Roles and role bindings).
 * The CLI and agents use it to learn what they may do before they try.
 */
@RestController
@RequestMapping("/api/v1/whoami")
public class WhoamiController {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final Authorizer authorizer;

    public WhoamiController(Authorizer authorizer) {
        this.authorizer = authorizer;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> whoami() {
        Principal principal = Principals.current()
                .orElseThrow(() -> new ForbiddenException("no authenticated principal on this request"));
        ObjectNode body = MAPPER.createObjectNode();
        body.put("principal", principal.id());
        body.put("kind", principal.kind().prefix());
        body.put("name", principal.name());
        ArrayNode groups = body.putArray("groups");
        new TreeSet<>(principal.groups()).forEach(groups::add);
        body.put("breakGlass", authorizer.isBreakGlass(principal));
        ArrayNode rules = body.putArray("rules");
        for (Rule rule : authorizer.effectiveRules(principal)) {
            ObjectNode node = rules.addObject();
            ArrayNode types = node.putArray("types");
            new TreeSet<>(rule.types()).forEach(types::add);
            ArrayNode verbs = node.putArray("verbs");
            new TreeSet<>(rule.verbs()).forEach(verbs::add);
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(MAPPER.writeValueAsString(body));
    }
}
