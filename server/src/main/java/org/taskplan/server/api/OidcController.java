package org.taskplan.server.api;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.taskplan.server.TaskplanProperties;

/**
 * {@code GET /api/v1/oidc}: the public OpenID Connect client settings the UI logs in with, before any token exists. It is
 * public (listed with the health endpoints in the security chain) and holds only the issuer and the public client id, which
 * are not secrets. The same settings also appear under {@code oidc} in {@code GET /api/v1/info} for authenticated callers.
 */
@RestController
@RequestMapping("/api/v1")
public class OidcController {

    /**
     * @param issuer issuer URI of the identity provider
     * @param clientId public client id
     */
    public record OidcClient(String issuer, String clientId) {}

    private final TaskplanProperties.Oidc oidc;

    public OidcController(TaskplanProperties properties) {
        this.oidc = properties.oidc();
    }

    /** The client settings, or 404 when no issuer is configured. */
    @GetMapping("/oidc")
    public ResponseEntity<OidcClient> oidc() {
        if (!oidc.enabled()) {
            return ResponseEntity.notFound().build();
        }
        return ResponseEntity.ok(client(oidc));
    }

    /** The client settings of the given OpenID Connect configuration; shared with {@code GET /api/v1/info}. */
    static OidcClient client(TaskplanProperties.Oidc oidc) {
        return new OidcClient(oidc.issuerUri(), oidc.clientId());
    }
}
