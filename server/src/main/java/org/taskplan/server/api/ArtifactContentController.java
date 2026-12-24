package org.taskplan.server.api;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.taskplan.server.core.BlobStore;
import org.taskplan.server.core.ExpiryReaper;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Verb;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The bytes of artifacts (PRD.md, Built-in type: artifact). Content over the inline cap is uploaded in pieces ({@code POST
 * .../artifact/uploads}, then {@code PUT .../artifact/uploads/{contentRef}?offset=N}) before the artifact naming it is
 * created. {@code GET .../artifact/{id}/content} answers the content of any artifact, inline or not. It is always sent as
 * an opaque attachment: the artifact's {@code contentType} is chosen by its writer and must not be rendered.
 */
@RestController
@RequestMapping("/api/v1/plans/{plan}/artifact")
public class ArtifactContentController {

    private static final String ARTIFACT = "artifact";

    private final BlobStore blobs;
    private final Plans plans;
    private final Authorizer authorizer;
    private final ResourceReadService reads;

    public ArtifactContentController(
            BlobStore blobs, TypeCatalog types, Plans plans, Authorizer authorizer, ExpiryReaper expiryReaper) {
        this.blobs = blobs;
        this.plans = plans;
        this.authorizer = authorizer;
        this.reads = new ResourceReadService(types, plans, authorizer, expiryReaper);
    }

    @PostMapping(value = "/uploads", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<Map<String, Object>> start(
            @PathVariable String plan, @RequestBody(required = false) byte[] body) {
        checkUpload(plan);
        byte[] content = body == null ? new byte[0] : body;
        return ResponseEntity.status(HttpStatus.CREATED).body(upload(blobs.create(plan, content), content.length));
    }

    @PutMapping(value = "/uploads/{ref}", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public Map<String, Object> append(
            @PathVariable String plan,
            @PathVariable String ref,
            @RequestParam("offset") long offset,
            @RequestBody byte[] body) {
        checkUpload(plan);
        return upload(ref, blobs.append(ref, plan, offset, body));
    }

    @GetMapping("/{id}/content")
    public ResponseEntity<Resource> content(@PathVariable String plan, @PathVariable String id) throws IOException {
        JsonNode body = reads.get(plan, ARTIFACT, id, null).resource().body();
        JsonNode ref = body.get("contentRef");
        Resource content;
        long length;
        if (ref != null && ref.isString()) {
            content = new InputStreamResource(blobs.open(ref.stringValue()));
            length = body.path("size").longValue();
        } else {
            String inline = body.path("content").asString("");
            byte[] bytes = "base64".equals(body.path("contentEncoding").asString(""))
                    ? Base64.getDecoder().decode(inline)
                    : inline.getBytes(StandardCharsets.UTF_8);
            content = new ByteArrayResource(bytes);
            length = bytes.length;
        }
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .contentLength(length)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
                .header("X-Content-Type-Options", "nosniff")
                .body(content);
    }

    /** An upload is the first half of an artifact create, and needs the same rights. */
    private void checkUpload(String plan) {
        authorizer.checkWrite(ARTIFACT, Verb.CREATE);
        authorizer.checkResource(
                ARTIFACT, Verb.CREATE, plan, null, JsonMapper.shared().createObjectNode(), false);
        plans.requireExists(plan);
    }

    private static Map<String, Object> upload(String ref, long size) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("contentRef", ref);
        answer.put("size", size);
        return answer;
    }
}
