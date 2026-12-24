package org.taskplan.server.admission.builtin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import org.taskplan.server.admission.AdmissionHook;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.admission.AdmissionResponse;
import org.taskplan.server.core.BlobStore;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Built-in hook {@code artifact-content} (PRD.md, Built-in type: artifact): on create it sets {@code size} and
 * {@code sha256} of the content and refuses (422) inline content over the cap. Larger content is uploaded first and named by
 * {@code contentRef}: the hook seals that blob of the plan and takes size and digest from it. Afterwards those fields and the
 * others of an artifact never change (409). Writes of system fields only, such as the garbage collector's, pass.
 */
public final class ArtifactContentHook implements AdmissionHook {

    /** Name the resource naming this hook uses ({@code builtin: artifact-content}). */
    public static final String NAME = "artifact-content";

    /** Type this hook applies to. */
    static final String ARTIFACT_TYPE = "artifact";

    private static final List<String> FIELDS = List.of(
            "taskrun",
            "task",
            "kind",
            "chunk",
            "contentType",
            "contentEncoding",
            "content",
            "contentRef",
            "size",
            "sha256");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final BlobStore blobs;
    private final long maxInline;

    public ArtifactContentHook(BlobStore blobs, long maxInline) {
        this.blobs = Objects.requireNonNull(blobs, "blobs");
        this.maxInline = maxInline;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Phase phase() {
        return Phase.MUTATING;
    }

    @Override
    public AdmissionResponse review(AdmissionRequest request) {
        if (!ARTIFACT_TYPE.equals(request.type()) || request.object() == null) {
            return AdmissionResponse.allow();
        }
        ObjectNode old = request.oldObject();
        if (old != null) {
            boolean same = FIELDS.stream()
                    .allMatch(field ->
                            Objects.equals(old.get(field), request.object().get(field)));
            return same
                    ? AdmissionResponse.allow()
                    : AdmissionResponse.deny(409, "artifacts are immutable: create a new one");
        }
        JsonNode content = request.object().get("content");
        JsonNode ref = request.object().get("contentRef");
        if (ref != null && ref.isString()) {
            if (content != null || request.object().get("contentEncoding") != null) {
                return AdmissionResponse.deny(422, "contentRef excludes content and contentEncoding");
            }
            return blobs.seal(ref.stringValue(), request.plan())
                    .map(blob -> stamp(blob.size(), blob.sha256()))
                    .orElseGet(() -> AdmissionResponse.deny(
                            422, "contentRef '" + ref.stringValue() + "' names no upload of " + request.plan()));
        }
        if (content == null || !content.isString()) {
            // the schema says what is wrong
            return AdmissionResponse.allow();
        }
        byte[] bytes;
        JsonNode encoding = request.object().get("contentEncoding");
        if (encoding != null && encoding.isString() && "base64".equals(encoding.stringValue())) {
            try {
                bytes = Base64.getDecoder().decode(content.stringValue());
            } catch (IllegalArgumentException e) {
                return AdmissionResponse.deny(422, "content is not base64");
            }
        } else {
            bytes = content.stringValue().getBytes(StandardCharsets.UTF_8);
        }
        if (bytes.length > maxInline) {
            return AdmissionResponse.deny(422, "content of " + bytes.length + " bytes is over " + maxInline);
        }
        return stamp(bytes.length, sha256(bytes));
    }

    private static AdmissionResponse stamp(long size, String sha256) {
        ArrayNode patch = JSON.createArrayNode();
        patch.addObject().put("op", "add").put("path", "/size").put("value", size);
        patch.addObject().put("op", "add").put("path", "/sha256").put("value", sha256);
        return AdmissionResponse.allow(patch);
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
