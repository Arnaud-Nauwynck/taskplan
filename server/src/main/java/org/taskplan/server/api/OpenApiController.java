package org.taskplan.server.api;

import java.nio.charset.StandardCharsets;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.DigestUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.taskplan.server.openapi.OpenApiDocuments;

/**
 * {@code GET /api/v1/openapi.json}: the OpenAPI document for the types registered now. Its {@code ETag} changes only
 * with the document, so a client can poll it with {@code If-None-Match}.
 */
@RestController
public class OpenApiController {

    private final OpenApiDocuments documents;

    public OpenApiController(OpenApiDocuments documents) {
        this.documents = documents;
    }

    @GetMapping("/api/v1/openapi.json")
    public ResponseEntity<byte[]> document() {
        byte[] json = documents.json().getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noCache())
                .eTag("\"" + DigestUtils.md5DigestAsHex(json) + "\"")
                .body(json);
    }
}
