package org.taskplan.server.api;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.AuditPage;
import org.taskplan.server.core.AuditQuery;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Verb;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The activity history: the immutable audit log of writes (PRD-technical.md, Audit log). {@code GET /api/v1/audit} filters
 * by {@code type}, {@code plan} (exact), {@code id}, {@code actor} and {@code since} (an ISO-8601 instant; records at or
 * after it). Records come oldest first; {@code limit} is 1 to 500 (default 100) and {@code continue} resumes after the
 * last record of the previous page. Response: {@code {"items":[...],"continue":"..." | null}}.
 */
@RestController
@RequestMapping("/api/v1/audit")
public class AuditController {

    /** Largest page the audit endpoint returns. */
    static final int MAX_PAGE_SIZE = 500;

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final ResourceStore store;

    private final Authorizer authorizer;

    public AuditController(ResourceStore store, Authorizer authorizer) {
        this.store = store;
        this.authorizer = authorizer;
    }

    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> query(
            @RequestParam(name = "type", required = false) String type,
            @RequestParam(name = "plan", required = false) String plan,
            @RequestParam(name = "id", required = false) String id,
            @RequestParam(name = "actor", required = false) String actor,
            @RequestParam(name = "since", required = false) String since,
            @RequestParam(name = "limit", defaultValue = "100") int limit,
            @RequestParam(name = "continue", required = false) String continueToken) {
        if (limit < 1 || limit > MAX_PAGE_SIZE) {
            throw new InvalidException("limit must be between 1 and " + MAX_PAGE_SIZE + ", got " + limit);
        }
        // Audit records carry the bodies of the resources they record, so they need the list verb on those types: on
        // the
        // queried type, or on every type when the query names none.
        if (blankToNull(type) == null) {
            authorizer.checkAllTypes(Verb.LIST);
        } else {
            authorizer.check(type, Verb.LIST);
        }
        // A token pinned to a plan, task or pool may not read the audit across them (its constraints cannot filter it).
        authorizer.checkUnconstrained();
        AuditPage page = store.audit(new AuditQuery(
                blankToNull(type),
                blankToNull(plan),
                blankToNull(id),
                blankToNull(actor),
                parseSince(since),
                limit,
                continueToken));
        ObjectNode body = MAPPER.createObjectNode();
        ArrayNode items = body.putArray("items");
        page.items().forEach(record -> items.add(record.toJsonNode()));
        if (page.continueToken() == null) {
            body.putNull("continue");
        } else {
            body.put("continue", page.continueToken());
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(MAPPER.writeValueAsString(body));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static Instant parseSince(String since) {
        if (since == null || since.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(since);
        } catch (DateTimeParseException e) {
            throw new InvalidException("since must be an ISO-8601 instant, got " + since);
        }
    }
}
