package org.taskplan.server.api;

import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.taskplan.server.TaskplanProperties;
import org.taskplan.server.core.IdGenerator;
import org.taskplan.server.core.ResourceStore;

/**
 * {@code GET /api/v1/info}: server facts clients need before they act. The CLI expands short ids against {@code today}
 * in the server timezone (PRD.md, Id scheme; PRD-technical.md, API versioning).
 */
@RestController
@RequestMapping("/api/v1")
public class InfoController {

    /**
     * @param version server build version, {@code dev} when not packaged
     * @param apiVersions API versions served, e.g. {@code v1}
     * @param timezone IANA timezone of the day boundary
     * @param today the server's current date in that timezone, ISO-8601
     * @param revision the store revision of the last committed write
     * @param oidc the UI's OpenID Connect client (see {@code GET /api/v1/oidc}); null when no issuer is configured
     */
    public record Info(
            String version,
            List<String> apiVersions,
            String timezone,
            String today,
            long revision,
            OidcController.OidcClient oidc) {}

    private final IdGenerator ids;
    private final ResourceStore store;
    private final ObjectProvider<BuildProperties> build;
    private final TaskplanProperties.Oidc oidc;

    public InfoController(
            IdGenerator ids,
            ResourceStore store,
            ObjectProvider<BuildProperties> build,
            TaskplanProperties properties) {
        this.ids = ids;
        this.store = store;
        this.build = build;
        this.oidc = properties.oidc();
    }

    @GetMapping("/info")
    public Info info() {
        BuildProperties properties = build.getIfAvailable();
        String version = properties == null ? "dev" : properties.getVersion();
        OidcController.OidcClient client = oidc.enabled() ? OidcController.client(oidc) : null;
        return new Info(
                version, List.of("v1"), ids.zone().getId(), ids.today().toString(), store.currentRevision(), client);
    }
}
