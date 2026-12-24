package org.taskplan.server.admission;

import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.admission.AdmissionHook.Phase;
import org.taskplan.server.admission.AdmissionHookDefinition.FailurePolicy;
import org.taskplan.server.admission.AdmissionHookDefinition.Kind;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.PlanPath;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceStore;

/**
 * Builds the admission chain of a write from the {@code admission-hook} resources in scope (PRD.md, Admission hooks).
 *
 * <p>A hook guards the writes of its own plan and of that plan's sub-plans: a hook in {@code a} guards {@code a.b.c}, a
 * hook in {@code a.b} never applies to {@code a}. Hooks in the root plan are server-wide. Built-in hooks are in-process
 * {@link AdmissionHook} beans, referenced by name from a resource with {@code builtin}; the resource decides the phase,
 * order, matches and failure policy, the bean only decides.
 *
 * <p>The registry reads the hook resources from the store on every write, so a hook written before a write always
 * applies to it. Writes to {@code admission-hook} resources themselves never run hooks (see {@link #validate}).
 */
public final class AdmissionHookRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(AdmissionHookRegistry.class);

    private final ResourceStore store;
    private final Map<String, AdmissionHook> builtins;
    private final CelExpressions cel;
    private final WebhookClient webhooks;
    private final AdmissionMetrics metrics;

    /**
     * @param builtins the in-process hooks, each named by {@link AdmissionHook#name()}
     * @throws IllegalArgumentException when two built-in hooks share a name
     */
    public AdmissionHookRegistry(ResourceStore store, Collection<? extends AdmissionHook> builtins) {
        this(store, builtins, new CelExpressions(CelExpressions.DEFAULT_COST_LIMIT));
    }

    /**
     * @param builtins the in-process hooks, each named by {@link AdmissionHook#name()}
     * @param cel compiles and evaluates the expressions of expression hooks
     * @throws IllegalArgumentException when two built-in hooks share a name
     */
    public AdmissionHookRegistry(
            ResourceStore store, Collection<? extends AdmissionHook> builtins, CelExpressions cel) {
        this(store, builtins, cel, AdmissionMetrics.NONE);
    }

    /**
     * @param builtins the in-process hooks, each named by {@link AdmissionHook#name()}
     * @param cel compiles and evaluates the expressions of expression hooks
     * @param metrics records the latency and outcome of every review
     * @throws IllegalArgumentException when two built-in hooks share a name
     */
    public AdmissionHookRegistry(
            ResourceStore store,
            Collection<? extends AdmissionHook> builtins,
            CelExpressions cel,
            AdmissionMetrics metrics) {
        this.store = Objects.requireNonNull(store, "store");
        this.cel = Objects.requireNonNull(cel, "cel");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.webhooks = new WebhookClient();
        Map<String, AdmissionHook> byName = new HashMap<>();
        for (AdmissionHook hook : builtins) {
            if (byName.putIfAbsent(hook.name(), hook) != null) {
                throw new IllegalArgumentException("duplicate built-in admission hook '" + hook.name() + "'");
            }
        }
        this.builtins = Map.copyOf(byName);
    }

    /**
     * The chain of the hooks in scope for a write to {@code plan}: the plan's own and its ancestors', the root plan
     * included.
     */
    public AdmissionChain chainFor(String plan) {
        Set<String> scope = Set.copyOf(PlanPath.ancestorsOrSelf(plan));
        ListResult page = store.list(new ListQuery(AdmissionHookDefinition.TYPE, scope, false, null, null, 0, null));
        List<AdmissionHook> hooks = page.items().stream().map(this::scoped).toList();
        return new AdmissionChain(hooks);
    }

    /**
     * Checks an {@code admission-hook} resource before it is stored: it must parse, and a built-in must name a hook the
     * server ships.
     *
     * @throws InvalidException (400) when the hook is not usable
     */
    public void validate(Resource hook) {
        AdmissionHookDefinition definition = AdmissionHookDefinition.parse(hook);
        if (definition.kind() == Kind.BUILTIN && !builtins.containsKey(definition.target())) {
            throw new InvalidException("no built-in admission hook named '" + definition.target() + "'");
        }
        if (definition.kind() == Kind.EXPRESSION) {
            if (definition.phase() == Phase.MUTATING) {
                throw new InvalidException(
                        "hook '" + definition.id() + "': expression hooks can only be validating in this version");
            }
            // compiled now, so an expression that does not compile is refused when the hook is written (422)
            cel.check(definition.target());
        }
        if (definition.kind() == Kind.WEBHOOK) {
            // the caBundle is read now, so a broken bundle is refused when the hook is written (400)
            webhooks.prepare(definition.webhook());
        }
    }

    /** Wraps one stored hook; a hook that cannot be read rejects every write it would guard, failing closed. */
    private AdmissionHook scoped(Resource resource) {
        AdmissionHookDefinition definition;
        try {
            definition = AdmissionHookDefinition.parse(resource);
        } catch (InvalidException invalid) {
            LOG.error("admission hook {}/{} is unusable: {}", resource.plan(), resource.id(), invalid.getMessage());
            return new Unusable(resource.plan() + "/" + resource.id(), invalid.getMessage());
        }
        return new ScopedHook(definition, builtins.get(definition.target()), cel, webhooks, metrics);
    }

    /** A stored hook as the chain runs it: matching, the failure policy, and the rejection message. */
    private static final class ScopedHook implements AdmissionHook {
        private final AdmissionHookDefinition definition;
        /** The in-process implementation of a built-in, or null for the other forms. */
        private final AdmissionHook implementation;

        private final CelExpressions cel;
        private final WebhookClient webhooks;
        private final AdmissionMetrics metrics;

        ScopedHook(
                AdmissionHookDefinition definition,
                AdmissionHook implementation,
                CelExpressions cel,
                WebhookClient webhooks,
                AdmissionMetrics metrics) {
            this.definition = definition;
            this.implementation = implementation;
            this.cel = cel;
            this.webhooks = webhooks;
            this.metrics = metrics;
        }

        @Override
        public String name() {
            return definition.name();
        }

        @Override
        public Phase phase() {
            return definition.phase();
        }

        @Override
        public int order() {
            return definition.order();
        }

        @Override
        public boolean remote() {
            return definition.kind() == Kind.WEBHOOK;
        }

        @Override
        public boolean atCommit() {
            return definition.kind() == Kind.BUILTIN && implementation != null && implementation.atCommit();
        }

        @Override
        public AdmissionResponse review(AdmissionRequest request) {
            if (!definition.matches(request)) {
                return AdmissionResponse.allow();
            }
            long started = System.nanoTime();
            AdmissionResponse result;
            AdmissionMetrics.Outcome outcome;
            try {
                AdmissionResponse response = decide(request);
                if (response == null) {
                    result = onError("returned no decision");
                    outcome = AdmissionMetrics.Outcome.ERROR;
                } else if (!response.allowed()) {
                    result = definition.message() != null ? response.withMessage(definition.message()) : response;
                    outcome = AdmissionMetrics.Outcome.REJECTED;
                } else {
                    // tried here so that a patch that does not apply is a hook error, under the failure policy
                    if (definition.phase() == Phase.MUTATING && response.patch() != null && request.object() != null) {
                        JsonPatch.apply(request.object(), response.patch(), name());
                    }
                    result = response;
                    outcome = AdmissionMetrics.Outcome.ALLOWED;
                }
            } catch (RuntimeException error) {
                result = onError(
                        Objects.toString(error.getMessage(), error.getClass().getSimpleName()));
                outcome = isTimeout(error) ? AdmissionMetrics.Outcome.TIMEOUT : AdmissionMetrics.Outcome.ERROR;
            }
            metrics.hookReviewed(name(), phase(), outcome, Duration.ofNanos(System.nanoTime() - started));
            return result;
        }

        /** True when the failure is a webhook call that ran past its timeout. */
        private static boolean isTimeout(Throwable error) {
            for (Throwable cause = error; cause != null; cause = cause.getCause()) {
                if (cause instanceof HttpTimeoutException) {
                    return true;
                }
            }
            return false;
        }

        private AdmissionResponse decide(AdmissionRequest request) {
            if (definition.kind() == Kind.EXPRESSION) {
                return cel.evaluate(definition.target(), request)
                        ? AdmissionResponse.allow()
                        : AdmissionResponse.deny(422, "expression is false");
            }
            if (definition.kind() == Kind.WEBHOOK) {
                return webhooks.call(definition.name(), definition.webhook(), request);
            }
            if (implementation == null) {
                throw new UnsupportedOperationException(
                        "no built-in admission hook named '" + definition.target() + "'");
            }
            return implementation.review(request);
        }

        /** A hook error or timeout: rejects the write under {@code fail}, is skipped under {@code ignore}. */
        private AdmissionResponse onError(String reason) {
            String text = "admission hook '" + name() + "' failed: " + reason;
            if (definition.failurePolicy() == FailurePolicy.FAIL) {
                return AdmissionResponse.deny(500, text);
            }
            LOG.warn("{}; failurePolicy=ignore, the write goes on", text);
            return AdmissionResponse.allow();
        }
    }

    /** A stored hook that cannot be parsed: rejects every write it is in scope for. */
    private static final class Unusable implements AdmissionHook {
        private final String name;
        private final String reason;

        Unusable(String name, String reason) {
            this.name = name;
            this.reason = reason;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Phase phase() {
            return Phase.VALIDATING;
        }

        @Override
        public AdmissionResponse review(AdmissionRequest request) {
            return AdmissionResponse.deny(500, "admission hook '" + name + "' is unusable: " + reason);
        }
    }
}
