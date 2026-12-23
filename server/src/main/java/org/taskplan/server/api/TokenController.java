package org.taskplan.server.api;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.taskplan.server.core.ApiExceptions.ForbiddenException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import org.taskplan.server.security.ScopedTokens;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code POST /api/v1/tokens}: the authenticated principal asks for a scoped token (PRD-technical.md, Security). The token
 * carries at most the rules of the caller, the constraints of the caller plus the ones asked for, and an expiry no later than
 * the caller's own. {@code GET /api/v1/jwks.json}: the public keys the tokens are signed with, public so verifiers can fetch
 * them without a token.
 */
@RestController
public class TokenController {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final ScopedTokens tokens;

    public TokenController(ScopedTokens tokens) {
        this.tokens = tokens;
    }

    @PostMapping(value = "/api/v1/tokens", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> issue(@RequestBody(required = false) byte[] body, HttpServletRequest request) {
        Principal caller = Principals.current()
                .orElseThrow(() -> new ForbiddenException("no authenticated principal on this request"));
        Instant callerExpires =
                request.getAttribute(ScopedTokens.CALLER_EXPIRES_ATTRIBUTE) instanceof Instant expires ? expires : null;
        ScopedTokens.Issued issued = tokens.issue(caller, callerExpires, ScopedTokens.parseRequest(parse(body)));
        ObjectNode response = MAPPER.createObjectNode();
        response.put("token", issued.token());
        response.put("tokenType", "Bearer");
        response.put("tokenId", issued.tokenId());
        response.put("expireTime", issued.expires().toString());
        return ResponseEntity.status(HttpStatus.CREATED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(MAPPER.writeValueAsString(response));
    }

    @GetMapping(value = "/api/v1/jwks.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> jwks() {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(tokens.publicJwks());
    }

    /** The body as JSON; an empty body is an empty request. */
    private static JsonNode parse(byte[] body) {
        if (body == null || body.length == 0) {
            return MAPPER.createObjectNode();
        }
        try {
            return MAPPER.readTree(body);
        } catch (JacksonException e) {
            throw new InvalidException("the token request is not valid JSON");
        }
    }
}
