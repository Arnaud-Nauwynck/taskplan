package org.taskplan.server.admission;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.taskplan.server.admission.AdmissionHook.Phase;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.Selectors.LabelSelector;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A parsed {@code admission-hook} resource (PRD.md, Admission hooks). The body schema of the type checks the shape and
 * the one-of of {@code expression}, {@code webhook} and {@code builtin}; this class adds the rules a schema cannot state
 * and turns the body into what the registry matches and runs.
 *
 * @param plan plan the hook lives in; it guards writes in that plan and its sub-plans
 * @param id resource id, the hook's name within its plan
 * @param phase mutating or validating
 * @param types resource types the hook applies to; never empty
 * @param verbs writes the hook applies to; empty means every write
 * @param labelSelector restricts the hook to objects whose labels match; {@link LabelSelector#NONE} for all
 * @param kind which of the three forms the hook takes
 * @param target the expression, the webhook URL or the built-in name, depending on {@code kind}
 * @param message error text of a rejection, or null to keep the hook's own
 * @param order ascending order of a mutating hook; 0 for validating hooks
 * @param failurePolicy what a hook error or timeout does to the write
 * @param webhook the call settings of a {@code webhook} hook, or null for the other forms
 */
public record AdmissionHookDefinition(
        String plan,
        String id,
        Phase phase,
        Set<String> types,
        Set<AdmissionRequest.Verb> verbs,
        LabelSelector labelSelector,
        Kind kind,
        String target,
        String message,
        int order,
        FailurePolicy failurePolicy,
        WebhookConfig webhook) {

    /** Resource type of hooks. */
    public static final String TYPE = "admission-hook";

    /** The three forms of a hook; exactly one is set. */
    public enum Kind {
        EXPRESSION("expression"),
        WEBHOOK("webhook"),
        BUILTIN("builtin");

        private final String wire;

        Kind(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /** What a hook error or timeout does to the write (PRD.md, failurePolicy). */
    public enum FailurePolicy {
        /** The write is rejected. */
        FAIL,
        /** The hook is skipped. */
        IGNORE
    }

    public AdmissionHookDefinition {
        types = Set.copyOf(types);
        if (types.isEmpty()) {
            throw new IllegalArgumentException("a hook needs at least one type");
        }
        verbs = verbs.isEmpty() ? EnumSet.noneOf(AdmissionRequest.Verb.class) : EnumSet.copyOf(verbs);
    }

    /** Parses the body of an {@code admission-hook} resource. Schema-valid bodies are expected; this checks the rest. */
    public static AdmissionHookDefinition parse(Resource resource) {
        ObjectNode body = resource.body();
        String kindFound = null;
        Kind kind = null;
        String target = null;
        for (Kind candidate : Kind.values()) {
            JsonNode node = body.get(candidate.wire());
            if (node != null && !node.isNull()) {
                if (kindFound != null) {
                    throw invalid("hook '" + resource.id() + "' sets both " + kindFound + " and " + candidate.wire());
                }
                kindFound = candidate.wire();
                kind = candidate;
                target = candidate == Kind.WEBHOOK ? text(node.get("url")) : text(node);
            }
        }
        if (kind == null) {
            throw invalid("hook '" + resource.id() + "' needs one of expression, webhook or builtin");
        }
        if (target == null || target.isBlank()) {
            throw invalid("hook '" + resource.id() + "' has an empty " + kind.wire());
        }

        Phase phase = switch (text(body.get("mode"))) {
            case "mutating" -> Phase.MUTATING;
            case "validating" -> Phase.VALIDATING;
            case null, default -> throw invalid("hook '" + resource.id() + "' mode must be mutating or validating");
        };

        JsonNode match = body.get("match");
        if (match == null || !match.isObject()) {
            throw invalid("hook '" + resource.id() + "' needs a match object");
        }
        Set<String> types = new TreeSet<>();
        for (JsonNode type : arrayOf(match.get("types"))) {
            types.add(text(type));
        }
        Set<AdmissionRequest.Verb> verbs = EnumSet.noneOf(AdmissionRequest.Verb.class);
        for (JsonNode verb : arrayOf(match.get("verbs"))) {
            verbs.add(verbOf(text(verb), resource.id()));
        }
        String selector = text(match.get("labelSelector"));
        LabelSelector labelSelector = LabelSelector.parse(selector);

        int order = body.get("order") == null ? 0 : body.get("order").asInt();
        if (order != 0 && phase == Phase.VALIDATING) {
            throw invalid("hook '" + resource.id() + "' sets order, which only mutating hooks have");
        }

        FailurePolicy failurePolicy = switch (text(body.get("failurePolicy"))) {
            case "fail" -> FailurePolicy.FAIL;
            case "ignore" -> FailurePolicy.IGNORE;
            case null, default -> throw invalid("hook '" + resource.id() + "' failurePolicy must be fail or ignore");
        };

        WebhookConfig webhook = kind == Kind.WEBHOOK ? WebhookConfig.parse(body.get("webhook"), resource.id()) : null;

        return new AdmissionHookDefinition(
                resource.plan(),
                resource.id(),
                phase,
                types,
                verbs,
                labelSelector,
                kind,
                target,
                text(body.get("message")),
                order,
                failurePolicy,
                webhook);
    }

    /** The name the chain and rejections use: the plan and the id, unique because the resource key is. */
    public String name() {
        return plan + "/" + id;
    }

    /**
     * True when this hook applies to the request: its type, verb and labels all match. The labels match when the object
     * matches before or after the write, so an update cannot avoid a hook by removing or adding a label.
     */
    public boolean matches(AdmissionRequest request) {
        if (!types.contains(request.type())) {
            return false;
        }
        if (!verbs.isEmpty() && !verbs.contains(request.verb())) {
            return false;
        }
        return selects(request.object()) || selects(request.oldObject());
    }

    /** True when the object exists and the label selector matches it. */
    private boolean selects(ObjectNode object) {
        return object != null && labelSelector.matches(labelsOf(object));
    }

    /** The labels of a wire-form object, or none when it has none. */
    static Map<String, String> labelsOf(ObjectNode object) {
        Map<String, String> labels = new TreeMap<>();
        JsonNode node = object == null ? null : object.get("labels");
        if (node != null && node.isObject()) {
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                labels.put(field.getKey(), field.getValue().asString());
            }
        }
        return labels;
    }

    /** The verb named by a {@code match.verbs} entry; {@code update} is a replace. */
    static AdmissionRequest.Verb verbOf(String wire, String hook) {
        return switch (wire == null ? "" : wire) {
            case "create" -> AdmissionRequest.Verb.CREATE;
            case "update" -> AdmissionRequest.Verb.REPLACE;
            case "patch" -> AdmissionRequest.Verb.PATCH;
            case "delete" -> AdmissionRequest.Verb.DELETE;
            default -> throw invalid("hook '" + hook + "' has unknown verb '" + wire + "'");
        };
    }

    private static List<JsonNode> arrayOf(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        List<JsonNode> out = new ArrayList<>();
        node.forEach(out::add);
        return out;
    }

    private static String text(JsonNode node) {
        return node == null || node.isNull() ? null : node.asString();
    }

    private static InvalidException invalid(String detail) {
        return new InvalidException(detail);
    }
}
