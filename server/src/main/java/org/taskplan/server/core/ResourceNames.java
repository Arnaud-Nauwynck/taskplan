package org.taskplan.server.core;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * Naming and label rules of the generic resource model (PRD.md, Resource model; PRD-technical.md, Ids).
 *
 * <ul>
 *   <li>Type: {@code [a-z][a-z0-9-]{0,62}}, e.g. {@code task}.
 *   <li>Plan: a dotted path of one or more segments, each {@code [a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?}, e.g.
 *       {@code proj.feature-x}. A root plan is a plan with one segment. There is no reserved or empty root name.
 *   <li>Id: either a day-based id {@code YYYY-MM-DD:N} or a name id {@code [A-Za-z0-9][A-Za-z0-9._/-]{0,252}}.
 *       Name ids may contain {@code /} (e.g. {@code host/repo/slot-1}); clients must URL-encode them in paths.
 *   <li>Labels: Kubernetes-like keys ({@code [prefix/]name}, name at most 63 characters, prefix a DNS subdomain of at
 *       most 253 characters) and values of at most 63 characters (empty allowed).
 * </ul>
 */
public final class ResourceNames {

    static final int MAX_LABELS = 64;

    /**
     * Labels a write may give a resource (PRD.md, Limits). Lower than what the model accepts, so that resources stored
     * before this limit still load.
     */
    public static final int MAX_RESOURCE_LABELS = 50;

    private static final String SEGMENT = "[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?";
    private static final String LABEL_NAME = "[A-Za-z0-9]([-A-Za-z0-9_.]{0,61}[A-Za-z0-9])?";
    private static final String DNS_LABEL = "[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?";

    private static final Pattern TYPE = Pattern.compile("[a-z][a-z0-9-]{0,62}");
    private static final Pattern PLAN = Pattern.compile(SEGMENT + "(\\." + SEGMENT + ")*");
    private static final Pattern DAY_ID = Pattern.compile("\\d{4}-\\d{2}-\\d{2}:\\d+");
    // A colon may join two alphanumeric parts, so a lease can carry the id of a day-id resource (2026-12-19:123).
    private static final Pattern NAME_ID = Pattern.compile("[A-Za-z0-9](?:[A-Za-z0-9._/-]|:(?=[A-Za-z0-9])){0,252}");
    private static final Pattern LABEL_KEY_NAME = Pattern.compile(LABEL_NAME);
    private static final Pattern LABEL_KEY_PREFIX = Pattern.compile(DNS_LABEL + "(\\." + DNS_LABEL + ")*");
    /** Kubernetes-style label values, or a canonical day id (the {@code comment} label {@code task} carries one). */
    private static final Pattern LABEL_VALUE = Pattern.compile("(?:(" + LABEL_NAME + ")?|" + DAY_ID.pattern() + ")");

    private ResourceNames() {}

    /** Checks a resource type name. */
    public static String checkType(String type) {
        if (type == null || !TYPE.matcher(type).matches()) {
            throw new ResourceValidationException("type must match [a-z][a-z0-9-]{0,62}, got " + describe(type));
        }
        return type;
    }

    /** Checks a plan id (dotted path of segments). */
    public static String checkPlan(String plan) {
        if (plan == null || !PLAN.matcher(plan).matches()) {
            throw new ResourceValidationException(
                    "plan must be a dotted path of segments [a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?, got " + describe(plan));
        }
        return plan;
    }

    /** Checks a day-based id ({@code YYYY-MM-DD:N}) or a name id. */
    public static String checkId(String id) {
        if (id == null || !(DAY_ID.matcher(id).matches() || NAME_ID.matcher(id).matches())) {
            throw new ResourceValidationException(
                    "id must be a day id YYYY-MM-DD:N or a name id [A-Za-z0-9][A-Za-z0-9._/-]{0,252}, got "
                            + describe(id));
        }
        return id;
    }

    /** Checks labels and returns an immutable copy. */
    public static Map<String, String> checkLabels(Map<String, String> labels) {
        if (labels == null) {
            return Map.of();
        }
        if (labels.size() > MAX_LABELS) {
            throw new ResourceValidationException("at most " + MAX_LABELS + " labels allowed");
        }
        labels.forEach(ResourceNames::checkLabel);
        return Map.copyOf(labels);
    }

    private static void checkLabel(String key, String value) {
        if (key == null || value == null) {
            throw new ResourceValidationException("label keys and values must not be null");
        }
        int slash = key.indexOf('/');
        String name = key;
        if (slash >= 0) {
            String prefix = key.substring(0, slash);
            name = key.substring(slash + 1);
            if (prefix.length() > 253 || !LABEL_KEY_PREFIX.matcher(prefix).matches() || name.contains("/")) {
                throw new ResourceValidationException("label key prefix must be a DNS subdomain: " + describe(key));
            }
        }
        if (!LABEL_KEY_NAME.matcher(name).matches()) {
            throw new ResourceValidationException(
                    "label key name must be 1-63 characters of [A-Za-z0-9_.-], starting and ending alphanumeric: "
                            + describe(key));
        }
        if (!LABEL_VALUE.matcher(value).matches()) {
            throw new ResourceValidationException(
                    "label value must be empty or 1-63 characters of [A-Za-z0-9_.-], starting and ending alphanumeric: "
                            + describe(value));
        }
    }

    private static String describe(String s) {
        if (s == null) {
            return "null";
        }
        return s.length() > 80 ? "'" + s.substring(0, 80) + "...'" : "'" + s + "'";
    }
}
