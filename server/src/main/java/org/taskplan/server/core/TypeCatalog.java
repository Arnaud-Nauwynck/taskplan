package org.taskplan.server.core;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaLocation;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import com.networknt.schema.dialect.DialectId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ApiExceptions.TypeConflictException;
import org.taskplan.server.core.ApiExceptions.UnknownTypeException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The registry of resource types (PRD.md, Built-in type: type): a cache of the {@code type} resources of the root plan,
 * kept current from the store's watch. A type written through the API is served as soon as the write returns.
 *
 * <p>The catalog also enforces the lifecycle rules: registration checks, immutable id strategy and scope, additive
 * schema changes, and deletion only of custom types without resources.
 */
public final class TypeCatalog {

    private static final Logger LOG = LoggerFactory.getLogger(TypeCatalog.class);

    /**
     * A change to the registered types: a new or changed definition, or a removal when {@link #definition()} is null.
     *
     * @param name the type name
     * @param definition the definition after the change, or null when the type was removed
     */
    public record TypeChange(String name, TypeDefinition definition) {

        /** True when the type was removed. */
        public boolean removed() {
            return definition == null;
        }
    }

    /**
     * Receives type changes: the consumers that must follow the registry (OpenAPI regeneration, MCP tool list, index
     * creation). A listener runs synchronously, under the catalog lock, on the thread that applies the store event. It
     * must be quick and must not write to the store. A failure is logged and does not stop the other listeners.
     */
    @FunctionalInterface
    public interface TypeListener {
        void typeChanged(TypeChange change);
    }

    /** Resource type whose resources define the served types. */
    public static final String DEFINITION_TYPE = "type";

    /** The server root plan, where type definitions live. */
    public static final String ROOT_PLAN = PlanPath.ROOT;

    private final ResourceStore store;
    private final TreeMap<String, TypeDefinition> definitions = new TreeMap<>();
    private final Map<String, CompiledSchema> compiled = new ConcurrentHashMap<>();
    private final List<TypeListener> listeners = new ArrayList<>();

    /** A compiled body schema, kept with the source it was compiled from so an update recompiles it. */
    private record CompiledSchema(JsonNode source, Schema schema) {}

    public TypeCatalog(ResourceStore store) {
        this.store = store;
    }

    /**
     * Loads the definitions present in the root plan and then follows the store's watch. Call once, after the built-in
     * definitions are in the store.
     */
    public void load() {
        ListResult page = listDefinitions();
        synchronized (this) {
            definitions.clear();
            for (Resource resource : page.items()) {
                TypeDefinition definition = TypeDefinition.parse(resource);
                definitions.put(resource.id(), definition);
                notifyListeners(new TypeChange(definition.name(), definition));
            }
        }
        store.watch(page.revision(), this::onEvent, compacted -> reload());
    }

    private ListResult listDefinitions() {
        return store.list(new ListQuery(DEFINITION_TYPE, Set.of(ROOT_PLAN), false, null, null, 0, null));
    }

    /** Lists the definitions again after lost events, telling the listeners only what differs. */
    private synchronized void reload() {
        Set<String> removed = new HashSet<>(definitions.keySet());
        for (Resource resource : listDefinitions().items()) {
            removed.remove(resource.id());
            TypeDefinition definition = TypeDefinition.parse(resource);
            if (!definition.equals(definitions.put(resource.id(), definition))) {
                notifyListeners(new TypeChange(definition.name(), definition));
            }
        }
        for (String name : removed) {
            definitions.remove(name);
            notifyListeners(new TypeChange(name, null));
        }
    }

    /**
     * Registers a listener and replays every current definition to it, so it starts from the full set and then receives
     * each later change: a new or changed definition, or a removal. Registering the same listener twice is not guarded
     * against.
     */
    public synchronized void addListener(TypeListener listener) {
        listeners.add(listener);
        for (TypeDefinition definition : definitions.values()) {
            deliver(listener, new TypeChange(definition.name(), definition));
        }
    }

    /** The definition of {@code type}.
     *
     * @throws UnknownTypeException when the type is not registered
     */
    public synchronized TypeDefinition get(String type) {
        TypeDefinition definition = definitions.get(type);
        if (definition == null) {
            throw new UnknownTypeException(type);
        }
        return definition;
    }

    /** The registered type names. */
    public synchronized Set<String> names() {
        return Set.copyOf(definitions.keySet());
    }

    /** True when {@code type} is registered. */
    public synchronized boolean contains(String type) {
        return definitions.containsKey(type);
    }

    /**
     * Requires the definition of {@code type} to be in the store. For commit guards: unlike {@link #get} it does not lag
     * behind the latest writes, and it takes no catalog lock.
     *
     * @throws UnknownTypeException when the type is not stored
     */
    public void requireStored(String type) {
        if (store.get(new ResourceKey(DEFINITION_TYPE, ROOT_PLAN, type)).isEmpty()) {
            throw new UnknownTypeException(type);
        }
    }

    /** The type names defined in the store; like {@link #requireStored}, safe to call from a commit guard. */
    public List<String> storedNames() {
        return listDefinitions().items().stream().map(Resource::id).toList();
    }

    /**
     * Checks a new type definition before it is written.
     *
     * @param serverWrite true for the built-in definitions the server writes at startup; only those may set
     *     {@code builtin}
     * @throws InvalidException {@code invalid_type} (422) for the reserved name 'plan', or {@code invalid_type} or
     *     {@code invalid_reference} (422)
     */
    public void validateCreate(Resource candidate, boolean serverWrite) {
        TypeDefinition definition = TypeDefinition.parse(candidate);
        if (definition.name().equals(Plans.TYPE)) {
            // plans are stored outside the registry and have their own routes: the name is reserved
            throw invalidType("type name '" + Plans.TYPE + "' is reserved for plans");
        }
        checkBuiltin(definition, false, serverWrite);
        checkAgainstSchema(definition);
        checkSchemaCompiles(definition);
    }

    /**
     * Validates a resource body against the body schema of {@code type} (PRD.md, Schema). The envelope is not part of
     * the body. Types without a schema accept any body; unknown body fields are accepted unless the schema forbids them.
     *
     * @throws UnknownTypeException when the type is not registered
     * @throws InvalidException {@code schema_violation} (422), with one error per violation: JSON pointer and message
     */
    public void validateBody(String type, ObjectNode body) {
        TypeDefinition definition = get(type);
        if (definition.schema() == null) {
            return;
        }
        List<Error> errors = schemaOf(definition).validate(body);
        if (!errors.isEmpty()) {
            List<ApiException.FieldError> fieldErrors = new ArrayList<>();
            for (Error error : errors) {
                fieldErrors.add(
                        new ApiException.FieldError(error.getInstanceLocation().toString(), error.getMessage()));
            }
            throw new InvalidException(
                    ErrorCode.SCHEMA_VIOLATION,
                    "the body does not match the schema of type '" + type + "'",
                    fieldErrors);
        }
    }

    /**
     * Checks a replacement or patch of a type definition against the stored one.
     *
     * @throws InvalidException {@code invalid_type} (422) for a changed immutable field or a breaking schema change
     */
    public void validateUpdate(Resource previous, Resource candidate) {
        TypeDefinition before = TypeDefinition.parse(previous);
        TypeDefinition after = TypeDefinition.parse(candidate);
        if (after.idStrategy() != before.idStrategy()) {
            throw invalidType("idStrategy of type '" + before.name() + "' is immutable");
        }
        if (after.scope() != before.scope()) {
            throw invalidType("scope of type '" + before.name() + "' is immutable");
        }
        checkBuiltin(after, before.builtin(), false);
        checkAgainstSchema(after);
        checkSchemaCompiles(after);
        checkAdditive(before, after);
    }

    /**
     * Checks that a type may be deleted: built-in types never, custom types only while no resource of the type exists.
     *
     * @throws TypeConflictException {@code builtin_type} or {@code type_in_use} (409)
     */
    public void validateDelete(Resource current) {
        TypeDefinition definition = TypeDefinition.parse(current);
        String key = DEFINITION_TYPE + "/" + ROOT_PLAN + "/" + definition.name();
        if (definition.builtin()) {
            throw new TypeConflictException(
                    ErrorCode.BUILTIN_TYPE, "built-in type '" + definition.name() + "' cannot be deleted", key);
        }
        if (!store.list(ListQuery.all(definition.name())).items().isEmpty()) {
            throw new TypeConflictException(
                    ErrorCode.TYPE_IN_USE,
                    "type '" + definition.name() + "' still has resources; delete them first",
                    key);
        }
    }

    private void onEvent(Event event) {
        if (!ROOT_PLAN.equals(event.key().plan())
                || !DEFINITION_TYPE.equals(event.key().type())) {
            return;
        }
        synchronized (this) {
            String name = event.key().id();
            if (event.type() == Event.EventType.DELETED) {
                if (definitions.remove(name) != null) {
                    notifyListeners(new TypeChange(name, null));
                }
            } else {
                TypeDefinition definition = TypeDefinition.parse(event.object());
                TypeDefinition previous = definitions.put(name, definition);
                if (!definition.equals(previous)) {
                    notifyListeners(new TypeChange(name, definition));
                }
            }
        }
    }

    /** Tells every listener about {@code change}. Call under the lock. */
    private void notifyListeners(TypeChange change) {
        for (TypeListener listener : listeners) {
            deliver(listener, change);
        }
    }

    private static void deliver(TypeListener listener, TypeChange change) {
        try {
            listener.typeChanged(change);
        } catch (RuntimeException e) {
            LOG.warn("type listener failed on type '{}'; other listeners still receive the change", change.name(), e);
        }
    }

    /** The compiled body schema of {@code definition}, recompiled when its source changed. */
    private Schema schemaOf(TypeDefinition definition) {
        CompiledSchema cached = compiled.get(definition.name());
        if (cached != null && cached.source().equals(definition.schema())) {
            return cached.schema();
        }
        Schema schema = compile(definition);
        compiled.put(definition.name(), new CompiledSchema(definition.schema(), schema));
        return schema;
    }

    /** A definition's schema must be a valid JSON Schema 2020-12 document, or the registration is refused. */
    private void checkSchemaCompiles(TypeDefinition definition) {
        if (definition.schema() != null) {
            schemaOf(definition);
        }
    }

    /**
     * Compiles a body schema. The schema is first checked against the 2020-12 meta-schema, because the compiler alone
     * accepts documents that are not valid schemas.
     */
    private static Schema compile(TypeDefinition definition) {
        SchemaRegistry registry = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12);
        try {
            List<Error> problems = registry.getSchema(SchemaLocation.of(DialectId.DRAFT_2020_12))
                    .validate(definition.schema());
            if (!problems.isEmpty()) {
                throw invalidType("schema of type '" + definition.name() + "' is not a valid JSON Schema: "
                        + problems.getFirst().getMessage());
            }
            return registry.getSchema(definition.schema());
        } catch (RuntimeException e) {
            if (e instanceof InvalidException invalid) {
                throw invalid;
            }
            throw invalidType(
                    "schema of type '" + definition.name() + "' is not a valid JSON Schema: " + e.getMessage());
        }
    }

    private static void checkBuiltin(TypeDefinition definition, boolean previous, boolean serverWrite) {
        if (!serverWrite && definition.builtin() != previous) {
            throw invalidType("'builtin' is set by the server; clients cannot change it");
        }
    }

    /** Reference targets and every path that names a body field must exist in the schema, when there is one. */
    private void checkAgainstSchema(TypeDefinition definition) {
        for (TypeDefinition.Reference reference : definition.references()) {
            if (!reference.targetType().equals(definition.name()) && !contains(reference.targetType())) {
                throw new InvalidException(
                        ErrorCode.INVALID_REFERENCE,
                        "reference '" + reference.field() + "' targets unknown type '" + reference.targetType() + "'",
                        List.of());
            }
        }
        Set<String> properties = definition.schemaProperties();
        if (properties == null) {
            return;
        }
        for (TypeDefinition.Reference reference : definition.references()) {
            requireProperty(properties, TypeDefinition.topLevel(reference.field()), definition.name());
        }
        for (String path : definition.indexedFields()) {
            requireProperty(properties, TypeDefinition.topLevel(path), definition.name());
        }
        for (String path : definition.textFields()) {
            requireProperty(properties, TypeDefinition.topLevel(path), definition.name());
        }
        for (TypeDefinition.PrinterColumn column : definition.printerColumns()) {
            if (!column.jsonPath().startsWith("$.")) {
                throw invalidType("printer column '" + column.name() + "' needs a jsonPath starting with '$.'");
            }
            requireProperty(
                    properties, TypeDefinition.topLevel(column.jsonPath().substring(2)), definition.name());
        }
    }

    private static void requireProperty(Set<String> properties, String property, String type) {
        if (!properties.contains(property)) {
            throw invalidType("type '" + type + "' refers to '" + property + "', which its schema does not declare");
        }
    }

    /**
     * The additive-only rule: no declared field may disappear or change type, and no field may become required. A type
     * that had no schema may gain one. Removing the schema of a typed type is a removal of all its fields.
     */
    private static void checkAdditive(TypeDefinition before, TypeDefinition after) {
        if (before.schema() == null) {
            return;
        }
        if (after.schema() == null) {
            throw breaking("the schema of '" + before.name() + "' was removed");
        }
        ObjectNode oldSchema = before.schema();
        ObjectNode newSchema = after.schema();
        for (String field : before.schemaProperties()) {
            if (!after.schemaProperties().contains(field)) {
                throw breaking("field '" + field + "' was removed from '" + before.name() + "'");
            }
            String oldType = typeOf(oldSchema, field);
            String newType = typeOf(newSchema, field);
            if (oldType != null && newType != null && !oldType.equals(newType)) {
                throw breaking("field '" + field + "' of '" + before.name() + "' changed type");
            }
        }
        Set<String> oldRequired = requiredOf(oldSchema);
        for (String field : requiredOf(newSchema)) {
            if (!oldRequired.contains(field)) {
                throw breaking("field '" + field + "' of '" + before.name() + "' became required");
            }
        }
    }

    private static String typeOf(ObjectNode schema, String field) {
        JsonNode properties = schema.get("properties");
        JsonNode property = properties == null ? null : properties.get(field);
        JsonNode type = property == null ? null : property.get("type");
        return type != null && type.isString() ? type.stringValue() : null;
    }

    private static Set<String> requiredOf(ObjectNode schema) {
        JsonNode required = schema.get("required");
        if (required == null || !required.isArray()) {
            return Set.of();
        }
        Set<String> out = new java.util.HashSet<>();
        Iterator<JsonNode> items = required.iterator();
        while (items.hasNext()) {
            JsonNode item = items.next();
            if (item.isString()) {
                out.add(item.stringValue());
            }
        }
        return out;
    }

    private static InvalidException invalidType(String detail) {
        return new InvalidException(ErrorCode.INVALID_TYPE, detail, List.of());
    }

    private static InvalidException breaking(String detail) {
        return invalidType("breaking schema change: " + detail + "; add a new type instead");
    }
}
