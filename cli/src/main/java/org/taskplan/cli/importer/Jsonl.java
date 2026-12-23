package org.taskplan.cli.importer;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.taskplan.client.Json;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Rules shared by the native JSONL {@code export} and {@code import} (PRD.md, Migration and import).
 *
 * <p>Provenance is kept as two labels. The PRD writes the origin as {@code origin=taskplan:<source-id>}, but label values
 * may not contain {@code :} (server {@code ResourceNames}), so the source id goes in the label {@code origin-id}, whose value
 * is the id itself: a day id is a valid label value.
 */
public final class Jsonl {

    /** Label naming the system a resource was imported from. */
    public static final String ORIGIN_LABEL = "origin";

    /** Value of {@link #ORIGIN_LABEL} for resources written by the native export. */
    public static final String ORIGIN_VALUE = "taskplan";

    /** Label holding the source id of an imported resource. */
    public static final String ORIGIN_ID_LABEL = "origin-id";

    /** Types exported when {@code --types} is not given. */
    public static final List<String> DEFAULT_TYPES = List.of("task", "comment");

    /** Types whose ids are always server-generated (day ids): {@code --keep-ids} cannot apply to them. */
    public static final Set<String> DAY_ID_TYPES = Set.of("task", "comment");

    /** A body field holding ids of other resources of {@code targetType}; {@code many} for a list. */
    public record Ref(String field, String targetType, boolean many) {}

    /**
     * Reference fields of the builtin types, mirroring {@code server/src/main/resources/types/*.json}. The server does not
     * serve them to the CLI, so the list is kept here; a change to a builtin type's references must be made in both places.
     */
    static final Map<String, List<Ref>> REFERENCES = Map.of(
            "task",
            List.of(
                    new Ref("parent", "task", false),
                    new Ref("blockedBy", "task", true),
                    new Ref("relatedTo", "task", true),
                    new Ref("duplicateOf", "task", false),
                    new Ref("discoveredFrom", "task", false)),
            "comment",
            List.of(new Ref("task", "task", false)));

    /** Envelope fields: written by the server or handled apart from the body. */
    static final Set<String> ENVELOPE = Set.of(
            "type",
            "plan",
            "id",
            "version",
            "createdTime",
            "updatedTime",
            "createdBy",
            "updatedBy",
            "labels",
            "expireTime",
            "ownerReferences",
            "finalizers",
            "deletionTime");

    /** Fields never written to an export line (execution metadata and derived owners). */
    static final Set<String> NOT_EXPORTED =
            Set.of("version", "createdBy", "updatedBy", "deletionTime", "ownerReferences", "finalizers");

    /** A label value the server accepts: a name-style value or a day id. */
    private static final Pattern LABEL_VALUE_OK =
            Pattern.compile("[A-Za-z0-9]([-A-Za-z0-9_.]{0,61}[A-Za-z0-9])?|\\d{4}-\\d{2}-\\d{2}:\\d+");

    private Jsonl() {}

    /** The reference of {@code type} stored in body field {@code field}, if any. */
    public static Optional<Ref> refOf(String type, String field) {
        return REFERENCES.getOrDefault(type, List.of()).stream()
                .filter(ref -> ref.field().equals(field))
                .findFirst();
    }

    /**
     * The types in dependency order: a type comes after the types its references point to, otherwise in the order given.
     * Types outside {@code types} are not visited.
     */
    public static List<String> typeOrder(Collection<String> types) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String type : types) {
            visit(type, types, seen, out);
        }
        return out;
    }

    private static void visit(String type, Collection<String> types, Set<String> seen, List<String> out) {
        if (!seen.add(type)) {
            return;
        }
        for (Ref ref : REFERENCES.getOrDefault(type, List.of())) {
            if (types.contains(ref.targetType())) {
                visit(ref.targetType(), types, seen, out);
            }
        }
        out.add(type);
    }

    /** Whether {@code id} can be stored as the value of {@link #ORIGIN_ID_LABEL}. */
    public static boolean isLabelValue(String id) {
        return LABEL_VALUE_OK.matcher(id).matches();
    }

    /**
     * The label selector that finds the imported copy of source resource {@code id} from {@code origin} (the system name:
     * {@link #ORIGIN_VALUE} for the native format, {@code beads} for a bd export).
     */
    public static String originSelector(String origin, String id) {
        return ORIGIN_LABEL + "=" + origin + "," + ORIGIN_ID_LABEL + "=" + id;
    }

    /** A line for an export: the envelope (without server metadata) followed by the body fields. */
    public static ObjectNode exportLine(JsonNode item) {
        ObjectNode line = Json.mapper().createObjectNode();
        for (String name : List.of("type", "plan", "id", "createdTime", "updatedTime", "labels", "expireTime")) {
            JsonNode value = item.get(name);
            if (value != null && !value.isNull()) {
                line.set(name, value);
            }
        }
        for (String name : item.propertyNames()) {
            if (!ENVELOPE.contains(name) && !NOT_EXPORTED.contains(name)) {
                line.set(name, item.get(name));
            }
        }
        return line;
    }

    /** The body of an import line with its references resolved through {@code ids} (keys from {@link #key}). */
    public static final class Resolved {
        public final ObjectNode body;
        public final List<String> deferred;

        Resolved(ObjectNode body, List<String> deferred) {
            this.body = body;
            this.deferred = deferred;
        }
    }

    /**
     * Copies the body fields of {@code line}. A reference whose targets are all in {@code ids} is written with the new ids;
     * any other reference field is left out and listed as deferred, to be patched once every id is known.
     */
    public static Resolved resolve(String type, JsonNode line, Map<String, String> ids) {
        ObjectNode body = Json.mapper().createObjectNode();
        List<String> deferred = new ArrayList<>();
        for (String name : line.propertyNames()) {
            if (ENVELOPE.contains(name)) {
                continue;
            }
            JsonNode value = line.get(name);
            Optional<Ref> ref = refOf(type, name);
            if (ref.isEmpty()) {
                body.set(name, value);
            } else if (value == null || value.isNull()) {
                continue;
            } else if (ref.get().many()) {
                if (!value.isArray()) {
                    continue;
                }
                ArrayNode mapped = body.putArray(name);
                boolean all = true;
                for (JsonNode target : value) {
                    String newId = ids.get(key(ref.get().targetType(), target.asString()));
                    if (newId == null) {
                        all = false;
                    } else {
                        mapped.add(newId);
                    }
                }
                if (!all) {
                    body.remove(name);
                    deferred.add(name);
                }
            } else {
                String newId = ids.get(key(ref.get().targetType(), value.asString()));
                if (newId == null) {
                    deferred.add(name);
                } else {
                    body.put(name, newId);
                }
            }
        }
        return new Resolved(body, deferred);
    }

    /** The key of a resource in an id map: its type and source id. */
    public static String key(String type, String id) {
        return type + "/" + id;
    }
}
