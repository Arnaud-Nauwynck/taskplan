package org.taskplan.server.api;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Verb;

/**
 * Operator endpoints (PRD-technical.md, Backup and restore). {@code POST /api/v1/admin/snapshot} forces a snapshot of the
 * store and answers {@code {"revision": N}}: a copy of the data directory taken after the response restores at least
 * revision N. Requires the security verb on every type, which only the admin role holds.
 */
@RestController
@RequestMapping("/api/v1/admin")
public class AdminController {

    private final ResourceStore store;
    private final Authorizer authorizer;

    public AdminController(ResourceStore store, Authorizer authorizer) {
        this.store = store;
        this.authorizer = authorizer;
    }

    @PostMapping("/snapshot")
    public Map<String, Long> snapshot() {
        authorizer.checkAllTypes(Verb.MANAGE_SECURITY);
        Map<String, Long> body = new LinkedHashMap<>();
        body.put("revision", store.snapshot());
        return body;
    }
}
