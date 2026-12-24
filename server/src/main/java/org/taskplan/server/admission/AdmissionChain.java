package org.taskplan.server.admission;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.taskplan.server.admission.AdmissionHook.Phase;
import org.taskplan.server.core.ApiExceptions.AdmissionDeniedException;
import org.taskplan.server.core.ErrorCode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The admission pipeline of the write path (PRD.md, Admission hooks; PRD-technical.md, Admission chain implementation).
 * For every create, replace, patch and delete the caller runs, in this order:
 *
 * <ol>
 *   <li>mutating hooks, sorted by {@link AdmissionHook#order()} then name; each sees the object as the previous one left it
 *       and may apply a JSON Patch to it;
 *   <li>the schema check of the object (supplied by the caller, run after all mutation);
 *   <li>every validating hook; all run, and the first rejection fails the write.
 * </ol>
 *
 * <p>Authentication and authorization come before this pipeline (taskplan-dxp). The chain persists nothing: a dry run
 * uses the same code path and the caller simply does not store the result.
 *
 * <p>A rejection is an {@link AdmissionDeniedException} whose status is the hook's code and whose {@code hook} member
 * names the hook.
 */
public final class AdmissionChain {

    /** Runs the remote validating hooks; virtual threads, since each one mostly waits on the network. */
    private static final ExecutorService REMOTE_CALLS = Executors.newVirtualThreadPerTaskExecutor();

    private final List<AdmissionHook> mutating;
    private final List<AdmissionHook> validating;

    /**
     * @throws IllegalArgumentException when two hooks share a name
     */
    public AdmissionChain(Collection<? extends AdmissionHook> registered) {
        List<AdmissionHook> hooks = List.copyOf(registered);
        Set<String> names = new HashSet<>();
        for (AdmissionHook hook : hooks) {
            if (!names.add(hook.name())) {
                throw new IllegalArgumentException("duplicate admission hook '" + hook.name() + "'");
            }
        }
        Comparator<AdmissionHook> byOrder =
                Comparator.comparingInt(AdmissionHook::order).thenComparing(AdmissionHook::name);
        this.mutating = hooks.stream()
                .filter(h -> h.phase() == Phase.MUTATING)
                .sorted(byOrder)
                .toList();
        this.validating = hooks.stream()
                .filter(h -> h.phase() == Phase.VALIDATING)
                .sorted(byOrder)
                .toList();
    }

    /** A chain with no hooks: only the schema check runs. */
    public static AdmissionChain none() {
        return new AdmissionChain(List.of());
    }

    /**
     * Runs the chain for one write.
     *
     * @param request the write; its object is the candidate (null for a delete)
     * @param schema checks the object after mutation; throws to reject it
     * @return the object to persist after mutation, or null for a delete
     * @throws AdmissionDeniedException when a hook rejects the write, carrying the hook's name and code
     */
    public ObjectNode admit(AdmissionRequest request, Consumer<ObjectNode> schema) {
        Objects.requireNonNull(schema, "schema");
        ObjectNode object = request.object() == null ? null : request.object().deepCopy();
        for (AdmissionHook hook : mutating) {
            AdmissionResponse response = review(hook, request, object);
            if (!response.allowed()) {
                throw denied(hook, response);
            }
            if (object != null && response.patch() != null) {
                object = JsonPatch.apply(object, response.patch(), hook.name());
            }
        }
        if (object != null) {
            schema.accept(object);
        }
        // remote (webhook) hooks start first, in parallel; in-process hooks run here while they wait
        ObjectNode validated = object;
        List<CompletableFuture<AdmissionResponse>> decisions = new ArrayList<>(validating.size());
        for (AdmissionHook hook : validating) {
            if (hook.remote()) {
                decisions.add(CompletableFuture.supplyAsync(() -> review(hook, request, validated), REMOTE_CALLS));
            } else {
                decisions.add(CompletableFuture.completedFuture(review(hook, request, validated)));
            }
        }
        AdmissionDeniedException firstDenial = null;
        for (int i = 0; i < validating.size(); i++) {
            AdmissionHook hook = validating.get(i);
            AdmissionResponse response = await(decisions.get(i));
            if (!response.allowed() && firstDenial == null) {
                firstDenial = denied(hook, response);
            }
        }
        if (firstDenial != null) {
            throw firstDenial;
        }
        return object;
    }

    /**
     * Runs again the validating hooks that must hold at the time of the commit ({@link AdmissionHook#atCommit()}). Call it
     * from the store's commit guard with the object {@link #admit} returned.
     *
     * @throws AdmissionDeniedException when a hook rejects the write
     */
    public void recheck(AdmissionRequest request, ObjectNode admitted) {
        for (AdmissionHook hook : validating) {
            if (hook.atCommit()) {
                AdmissionResponse response = review(hook, request, admitted);
                if (!response.allowed()) {
                    throw denied(hook, response);
                }
            }
        }
    }

    /** Waits for one decision and rethrows what the hook threw, so the caller sees the same exception as a sequential run. */
    private static AdmissionResponse await(CompletableFuture<AdmissionResponse> decision) {
        try {
            return decision.join();
        } catch (CompletionException failed) {
            if (failed.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw failed;
        }
    }

    private static AdmissionResponse review(AdmissionHook hook, AdmissionRequest request, ObjectNode object) {
        AdmissionRequest copy = new AdmissionRequest(
                request.uid(),
                request.verb(),
                request.type(),
                request.plan(),
                request.id(),
                request.user(),
                object == null ? null : object.deepCopy(),
                request.oldObject() == null ? null : request.oldObject().deepCopy(),
                request.dryRun());
        AdmissionResponse response = hook.review(copy);
        if (response == null) {
            throw new IllegalStateException("admission hook '" + hook.name() + "' returned no decision");
        }
        return response;
    }

    private static AdmissionDeniedException denied(AdmissionHook hook, AdmissionResponse response) {
        ErrorCode error = response.error() == null ? ErrorCode.ADMISSION_DENIED : response.error();
        return new AdmissionDeniedException(
                error, response.code(), hook.name(), response.message(), response.owningPlan());
    }
}
