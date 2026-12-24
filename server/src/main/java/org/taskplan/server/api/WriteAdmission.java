package org.taskplan.server.api;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import org.taskplan.server.admission.AdmissionChain;
import org.taskplan.server.admission.AdmissionHookDefinition;
import org.taskplan.server.admission.AdmissionHookRegistry;
import org.taskplan.server.admission.AdmissionRequest;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.PayloadTooLargeException;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceNames;
import org.taskplan.server.core.WriteContext;
import tools.jackson.databind.node.ObjectNode;

/** Puts one write through the admission chain and the size limits (PRD.md, Admission hooks and Limits). */
final class WriteAdmission {

    /** An admitted write: the resource to store (null for a delete) and the admission checks to run at its commit. */
    record Admitted(Resource resource, Runnable recheck) {}

    private final AdmissionHookRegistry hooks;

    WriteAdmission(AdmissionHookRegistry hooks) {
        this.hooks = hooks;
    }

    /**
     * Runs the admission chain for one write. {@code current} is the stored resource (null on create), {@code candidate}
     * the resource as the write would store it (null on delete), and {@code schema} checks the object after mutation.
     * Returns the admitted candidate (null on delete) with the checks to repeat in the commit guard. Nothing is stored
     * here.
     */
    Admitted admit(
            AdmissionRequest.Verb verb,
            String type,
            String plan,
            String id,
            Resource current,
            Resource candidate,
            boolean dryRun,
            Consumer<Resource> schema) {
        ObjectNode object = candidate == null ? null : ResourceCodec.toNode(candidate);
        ObjectNode old = current == null ? null : ResourceCodec.toNode(current);
        AdmissionRequest request = new AdmissionRequest(
                requestUid(), verb, type, plan, id, RequestActor.authenticated(), object, old, dryRun);
        // Hooks are never run for writes to admission-hook resources, so a broken hook can always be fixed or removed.
        boolean hookResource = AdmissionHookDefinition.TYPE.equals(type);
        AdmissionChain chain = hookResource ? AdmissionChain.none() : hooks.chainFor(plan);
        Consumer<Resource> checked = hookResource
                ? r -> {
                    schema.accept(r);
                    hooks.validate(r);
                }
                : schema;
        ObjectNode admitted = chain.admit(request, node -> checked.accept(fromNode(node, candidate)));
        Resource result = admitted == null ? null : fromNode(admitted, candidate);
        if (result != null) {
            checkLimits(current, result);
        }
        return new Admitted(result, () -> chain.recheck(request, admitted));
    }

    /**
     * The size limits of a resource, on what a write would store. A resource stored before a limit can still be written as
     * long as the write does not touch what exceeds it.
     */
    private static void checkLimits(Resource current, Resource next) {
        if (current == null || !Objects.equals(next.expireTime(), current.expireTime())) {
            ResourceCodec.checkExpireTime(next.expireTime());
        }
        if (next.labels().size() > ResourceNames.MAX_RESOURCE_LABELS
                && (current == null || !next.labels().equals(current.labels()))) {
            throw new InvalidException(
                    ErrorCode.SCHEMA_VIOLATION,
                    "at most " + ResourceNames.MAX_RESOURCE_LABELS + " labels allowed",
                    List.of());
        }
        if ((current == null || !next.body().equals(current.body()))
                && next.body().toString().getBytes(StandardCharsets.UTF_8).length
                        > ResourceCodec.DEFAULT_MAX_BODY_BYTES) {
            throw new PayloadTooLargeException(
                    "resource body exceeds " + ResourceCodec.DEFAULT_MAX_BODY_BYTES + " bytes");
        }
    }

    /**
     * Turns an admitted wire object back into a resource. Server-owned fields must be as the candidate had them: a hook
     * may change the body, labels and expireTime, never the identity or the system fields.
     */
    private static Resource fromNode(ObjectNode node, Resource candidate) {
        ObjectNode original = ResourceCodec.toNode(candidate);
        for (String field : Resource.SERVER_FIELDS) {
            if (!Objects.equals(node.get(field), original.get(field))) {
                throw new InvalidException("admission cannot change the server-set field '" + field + "'");
            }
        }
        ObjectNode input = node.deepCopy();
        for (String field : Resource.SERVER_FIELDS) {
            input.remove(field);
        }
        ResourceCodec.Input parsed = ResourceCodec.parseInput(input);
        return new Resource(
                candidate.type(),
                candidate.plan(),
                candidate.id(),
                candidate.version(),
                candidate.createdTime(),
                candidate.updatedTime(),
                candidate.createdBy(),
                candidate.updatedBy(),
                labelsOf(parsed),
                parsed.expireTime(),
                parsed.body(),
                orEmpty(parsed.ownerReferences()),
                orEmpty(parsed.finalizers()),
                candidate.deletionTime());
    }

    static Map<String, String> labelsOf(ResourceCodec.Input input) {
        return input.labels() == null ? Map.of() : input.labels();
    }

    static <T> List<T> orEmpty(List<T> values) {
        return values == null ? List.of() : values;
    }

    /** Correlation id of the request in progress, or a fresh one outside a request. */
    private static String requestUid() {
        return WriteContext.CURRENT.isBound()
                ? WriteContext.CURRENT.get().requestId()
                : UUID.randomUUID().toString();
    }
}
