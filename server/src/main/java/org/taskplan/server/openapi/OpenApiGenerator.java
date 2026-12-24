package org.taskplan.server.openapi;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import org.taskplan.server.core.ErrorCode;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.core.TypeDefinition.IdStrategy;
import org.taskplan.server.core.TypeDefinition.Scope;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Builds the OpenAPI 3.1 document of the API (PRD-technical.md, OpenAPI and MCP): the fixed endpoints, and the generic
 * resource paths instantiated for each registered type. The output depends only on the types, in name order.
 *
 * <p>Names are part of the contract: clients and MCP tools are generated from them.
 * <ul>
 *   <li>The generic operations of type {@code my-item} are {@code createMyItem}, {@code listMyItems}, {@code getMyItem},
 *       {@code replaceMyItem}, {@code patchMyItem} and {@code deleteMyItem}. A watch is {@code listMyItems} with
 *       {@code watch=true}: OpenAPI allows one operation per path and method.
 *   <li>The fixed ones are {@code listPlans}, {@code createPlan}, {@code getPlan}, {@code deletePlan},
 *       {@code watchTypes}, {@code serverInfo} and {@code openapiDocument}.
 *   <li>Schemas are {@code MyItem} and {@code MyItem_<Part>}; shared ones are {@code Api_<Name>}.
 * </ul>
 */
public final class OpenApiGenerator {

    private static final String JSON = "application/json";
    private static final String NDJSON = "application/x-ndjson";
    private static final String SSE = "text/event-stream";
    private static final String PROBLEM = "application/problem+json";
    private static final String SCHEMAS = "#/components/schemas/";

    private static final JsonMapper MAPPER = JsonMapper.shared();

    private final ObjectNode document = MAPPER.createObjectNode();
    private final ObjectNode paths;
    private final ObjectNode schemas;

    private OpenApiGenerator() {
        document.put("openapi", "3.1.0");
        document.putObject("info")
                .put("title", "taskplan API")
                .put("version", "v1")
                .put(
                        "description",
                        "Create, get, list, replace, merge-patch, delete and watch JSON resources identified by type, plan"
                                + " and id. The document is generated from the registered types.");
        document.putArray("servers").addObject().put("url", "/api/v1");
        paths = document.putObject("paths");
        ObjectNode components = document.putObject("components");
        schemas = components.putObject("schemas");
        addSharedSchemas();
        addParameters(components.putObject("parameters"));
        addResponses(components.putObject("responses"));
    }

    /** The document for {@code types}, which must be in a stable order. */
    public static ObjectNode generate(Collection<TypeDefinition> types) {
        OpenApiGenerator generator = new OpenApiGenerator();
        generator.addFixedPaths();
        for (TypeDefinition type : types) {
            if (!type.name().equals(Plans.TYPE)) { // plans have their own routes
                generator.addType(type);
            }
        }
        return generator.document;
    }

    /**
     * The name of a type in operation ids and schemas: {@code my-item} is {@code MyItem}. A dash that no letter follows
     * becomes two underscores ({@code v-1} is {@code V__1}). Schema parts are set off by one, so names never collide.
     */
    public static String pascal(String type) {
        StringBuilder out = new StringBuilder(type.substring(0, 1).toUpperCase(Locale.ROOT));
        for (int i = 1; i < type.length(); i++) {
            char c = type.charAt(i);
            if (c != '-') {
                out.append(c);
            } else if (i + 1 < type.length() && Character.isLetter(type.charAt(i + 1))) {
                out.append(Character.toUpperCase(type.charAt(++i)));
            } else {
                out.append("__");
            }
        }
        return out.toString();
    }

    // Paths

    private void addFixedPaths() {
        ObjectNode info = operation(paths.putObject("/info"), "get", "serverInfo", "server", "Server facts");
        response(info, "200", "Version, timezone, current day and revision", JSON, ref("Api_ServerInfo"));

        ObjectNode whoami = operation(
                paths.putObject("/whoami"),
                "get",
                "whoami",
                "server",
                "The principal of this request and the rules in effect for it");
        response(whoami, "200", "Principal, groups, break-glass flag and effective rules", JSON, schema("object"));

        ObjectNode oidc = operation(
                paths.putObject("/oidc"),
                "get",
                "oidcClient",
                "server",
                "The OpenID Connect client settings the UI logs in with; public, no token needed");
        response(oidc, "200", "Issuer and public client id", JSON, ref("Api_OidcClient"));

        ObjectNode self = operation(
                paths.putObject("/openapi.json"),
                "get",
                "openapiDocument",
                "server",
                "This document, for the current types");
        response(self, "200", "An OpenAPI 3.1 document", JSON, schema("object"));

        addResourceSchemas(
                "Plan",
                "A plan: a container of resources. Its id is its dotted path.",
                Plans.TYPE,
                null,
                IdStrategy.NAME,
                null);
        ObjectNode plans = paths.putObject("/plans");
        ObjectNode listPlans = operation(plans, "get", "listPlans", "plan", "List the plans, ordered by id");
        ArrayNode listParameters = parametersOf(listPlans);
        queryParameter(
                listParameters,
                "limit",
                schema("integer").put("minimum", 1).put("maximum", 500).put("default", 100),
                "Page size.");
        queryParameter(listParameters, "continue", schema("string"), "Token of the next page.");
        response(listPlans, "200", "One page of plans and the token of the next page", JSON, schema("object"));
        errors(listPlans, 400, 403);
        ObjectNode create =
                operation(plans, "post", "createPlan", "plan", "Create a plan under an existing parent plan");
        parameters(create, "IdempotencyKey");
        dryRunParameter(create);
        body(create, JSON, ref("Plan_Create"));
        written(create, "201", "Plan", true);
        errors(create, 400, 404, 409, 422);

        ObjectNode plan = paths.putObject("/plans/{plan}");
        parameters(plan, "Plan");
        ObjectNode get = operation(plan, "get", "getPlan", "plan", "Get a plan");
        written(get, "200", "Plan", false);
        errors(get, 400, 404);
        ObjectNode replacePlan = operation(plan, "put", "replacePlan", "plan", "Replace a plan");
        replacePlan.put(
                "description",
                "Needs the expected version, in If-Match or in the version member; both must agree if sent.");
        parameters(replacePlan, "IfMatch");
        dryRunParameter(replacePlan);
        body(replacePlan, JSON, ref("Plan_Replace"));
        written(replacePlan, "200", "Plan", false);
        errors(replacePlan, 400, 404, 409, 422);
        ObjectNode patchPlan = operation(plan, "patch", "patchPlan", "plan", "Change some fields of a plan");
        patchPlan.put("description", "JSON merge-patch (RFC 7396): null removes a field, arrays are replaced whole.");
        parameters(patchPlan, "IfMatch");
        dryRunParameter(patchPlan);
        body(patchPlan, "application/merge-patch+json", ref("Api_MergePatch"));
        written(patchPlan, "200", "Plan", false);
        errors(patchPlan, 400, 404, 409, 422);
        ObjectNode delete = operation(plan, "delete", "deletePlan", "plan", "Delete a plan; returns its last state");
        queryParameter(
                parametersOf(delete),
                "cascade",
                schema("boolean").put("default", false),
                "Also delete the sub-plans and resources (admin only). Without it a plan that is not empty is refused"
                        + " with 409.");
        parameters(delete, "IfMatch");
        dryRunParameter(delete);
        written(delete, "200", "Plan", false);
        errors(delete, 400, 403, 404, 409);
        accepted(delete, "The plan is terminating: it is removed once its contents and finalizers are gone");

        ObjectNode taskContext = paths.putObject("/plans/{plan}/task/{id}/context");
        parameters(taskContext, "Plan", "Id");
        ObjectNode getTaskContext = operation(
                taskContext,
                "get",
                "getTaskContext",
                "task",
                "Outputs of the preceding tasks of a task: its blockedBy predecessors, and optionally its parents");
        ArrayNode contextParameters = parametersOf(getTaskContext);
        queryParameter(
                contextParameters,
                "depth",
                schema("string"),
                "How many levels of blockedBy to follow: all (the default) or a positive integer; 1 is the direct blockers.");
        queryParameter(
                contextParameters,
                "parents",
                schema("boolean").put("default", false),
                "Also list the parent chain, nearest first.");
        queryParameter(
                contextParameters,
                "status",
                schema("string").put("default", "completed"),
                "completed (the default) lists only completed predecessors; all lists every predecessor. Pending ones are"
                        + " always reported.");
        queryParameter(
                contextParameters,
                "maxChars",
                schema("integer").put("minimum", 0),
                "Bound on the total length of the outputSummary strings; the deepest, then the oldest, are cut first.");
        response(getTaskContext, "200", "The context of the task", JSON, schema("object"));
        errors(getTaskContext, 400, 403, 404);

        ObjectNode graph = paths.putObject("/plans/{plan}/graph");
        parameters(graph, "Plan");
        ObjectNode getGraph = operation(
                graph,
                "get",
                "getGraph",
                "task",
                "Nodes and edges of a plan subtree, or of the neighbourhood of one task (DAG view)");
        ArrayNode graphParameters = parametersOf(getGraph);
        queryParameter(
                graphParameters,
                "root",
                schema("string"),
                "Id of the task to walk from. Without it, every task of the plan subtree is returned.");
        queryParameter(
                graphParameters,
                "depth",
                schema("string"),
                "How many levels to walk from the root: all (the default) or a positive integer; 1 is the direct neighbours.");
        ObjectNode direction = schema("string").put("default", "both");
        direction.putArray("enum").add("up").add("down").add("both");
        queryParameter(
                graphParameters,
                "direction",
                direction,
                "up follows blockedBy and parent, down follows dependants and children, both follows all of them.");
        ObjectNode include = schema("string");
        include.putArray("enum").add("closed");
        queryParameter(
                graphParameters,
                "include",
                include,
                "closed also lists completed and canceled tasks, which are left out by default.");
        response(getGraph, "200", "Nodes, edges and the truncated flag (node cap 2000)", JSON, schema("object"));
        errors(getGraph, 400, 403, 404);

        ObjectNode audit = operation(
                paths.putObject("/audit"),
                "get",
                "listAudit",
                "server",
                "Activity history: the audit log of writes, oldest first");
        ArrayNode auditParameters = parametersOf(audit);
        queryParameter(auditParameters, "type", schema("string"), "Only records of this resource type.");
        queryParameter(auditParameters, "plan", schema("string"), "Only records of this exact plan.");
        queryParameter(auditParameters, "id", schema("string"), "Only records of this resource id.");
        queryParameter(auditParameters, "actor", schema("string"), "Only records written by this principal.");
        queryParameter(
                auditParameters,
                "since",
                schema("string").put("format", "date-time"),
                "Only records at or after this server time.");
        queryParameter(
                auditParameters,
                "limit",
                schema("integer").put("minimum", 1).put("maximum", 500).put("default", 100),
                "Page size.");
        queryParameter(auditParameters, "continue", schema("string"), "Token of the next page.");
        response(audit, "200", "One page of audit records and the token of the next page", JSON, schema("object"));
        errors(audit, 400);

        ObjectNode snapshot = operation(
                paths.putObject("/admin/snapshot"),
                "post",
                "adminSnapshot",
                "server",
                "Force a store snapshot; answers the revision it covers (admin only)");
        response(snapshot, "200", "The revision the snapshot covers", JSON, schema("object"));
        errors(snapshot, 403);

        ObjectNode uploadsPath = paths.putObject("/plans/{plan}/artifact/uploads");
        parameters(uploadsPath, "Plan");
        ObjectNode uploads = operation(
                uploadsPath,
                "post",
                "startArtifactUpload",
                "artifact",
                "Start the upload of artifact content over the inline cap; answers {contentRef, size}");
        body(uploads, "application/octet-stream", schema("string").put("format", "binary"));
        response(uploads, "201", "The new upload", JSON, schema("object"));
        errors(uploads, 403, 404);

        ObjectNode appendPath = paths.putObject("/plans/{plan}/artifact/uploads/{ref}");
        parameters(appendPath, "Plan", "UploadRef");
        ObjectNode append = operation(
                appendPath,
                "put",
                "appendArtifactUpload",
                "artifact",
                "Append to an upload that no artifact names yet; answers {contentRef, size}");
        queryParameter(parametersOf(append), "offset", schema("integer"), "The size the upload has now.");
        body(append, "application/octet-stream", schema("string").put("format", "binary"));
        response(append, "200", "The grown upload", JSON, schema("object"));
        errors(append, 403, 404, 409);

        ObjectNode contentPath = paths.putObject("/plans/{plan}/artifact/{id}/content");
        parameters(contentPath, "Plan", "Id");
        ObjectNode content = operation(
                contentPath, "get", "getArtifactContent", "artifact", "The content of an artifact, inline or uploaded");
        response(
                content,
                "200",
                "The bytes",
                "application/octet-stream",
                schema("string").put("format", "binary"));
        errors(content, 403, 404);

        ObjectNode tokens = operation(
                paths.putObject("/tokens"),
                "post",
                "issueToken",
                "server",
                "Ask for a scoped token carrying at most the caller's own rules and expiry");
        body(tokens, JSON, schema("object"));
        response(tokens, "201", "The token, its id and its expiry time", JSON, schema("object"));
        errors(tokens, 400, 403);

        ObjectNode jwks = operation(
                paths.putObject("/jwks.json"),
                "get",
                "jwksDocument",
                "server",
                "The public keys the tokens are signed with; public, no token needed");
        response(jwks, "200", "A JSON Web Key Set", JSON, schema("object"));

        ObjectNode everyPlan = paths.putObject("/resources/{type}");
        parameters(everyPlan, "TypeName");
        ObjectNode listEveryPlan = operation(
                everyPlan, "get", "listEveryPlan", "server", "List the resources of one type across every plan");
        parameters(listEveryPlan, "LabelSelector");
        queryParameter(
                parametersOf(listEveryPlan),
                "fieldSelector",
                schema("string"),
                "Comma-separated requirements on system fields and the type's indexed fields.");
        parameters(listEveryPlan, "Limit", "Continue");
        response(listEveryPlan, "200", "One page of resources", JSON, ref("Api_ResourceList"));
        errors(listEveryPlan, 400, 403, 404);

        ObjectNode watch = operation(
                paths.putObject("/watch"), "get", "watchTypes", "server", "Watch several types across every plan");
        ObjectNode types = MAPPER.createObjectNode()
                .put("name", "types")
                .put("in", "query")
                .put("required", true)
                .put("description", "Comma-separated type names; plan is one of them.")
                .put("style", "form")
                .put("explode", false);
        ObjectNode typesSchema = types.putObject("schema").put("type", "array").put("minItems", 1);
        typesSchema.putObject("items").put("type", "string");
        parametersOf(watch).add(types);
        parameters(watch, "LabelSelector", "SinceVersion", "TimeoutSeconds", "LastEventId");
        ObjectNode stream = ok(watch, "The event stream");
        streamContent(stream, "Api_AnyEvent");
        errors(watch, 400, 404, 410);
    }

    private void addType(TypeDefinition type) {
        String name = pascal(type.name());
        addResourceSchemas(
                name,
                "A resource of type " + type.name() + ".",
                type.name(),
                type.schema(),
                type.idStrategy(),
                type.idPattern());
        addListSchemas(name);

        boolean root = type.scope() == Scope.ROOT;
        String collectionPath = "/plans/" + (root ? "root" : "{plan}") + "/" + type.name();
        ObjectNode collection = paths.putObject(collectionPath);
        ObjectNode item = paths.putObject(collectionPath + "/{id}");
        if (root) {
            parameters(item, "Id");
        } else {
            parameters(collection, "Plan");
            parameters(item, "Plan", "Id");
        }

        ObjectNode create = operation(collection, "post", "create" + name, type.name(), "Create a " + type.name());
        parameters(create, "IdempotencyKey");
        body(create, JSON, ref(name + "_Create"));
        written(create, "201", name, true);
        errors(create, 400, 404, 409, 422);

        addList(collection, type, name);

        ObjectNode get = operation(
                item,
                "get",
                "get" + name,
                type.name(),
                "Get a " + type.name() + " of the plan or one of its ancestors");
        written(get, "200", name, false);
        errors(get, 400, 404);

        ObjectNode replace = operation(item, "put", "replace" + name, type.name(), "Replace a " + type.name());
        replace.put(
                "description",
                "Needs the expected version, in If-Match or in the version member; both must agree if sent.");
        parameters(replace, "IfMatch");
        body(replace, JSON, ref(name + "_Replace"));
        written(replace, "200", name, false);
        errors(replace, 400, 404, 409, 422);

        ObjectNode patch =
                operation(item, "patch", "patch" + name, type.name(), "Change some fields of a " + type.name());
        patch.put(
                "description",
                "JSON merge-patch (RFC 7396): null removes a field, arrays are replaced whole. Without If-Match it applies"
                        + " to the latest version. The result must be a valid " + name + ".");
        parameters(patch, "IfMatch");
        body(patch, "application/merge-patch+json", ref("Api_MergePatch"));
        written(patch, "200", name, false);
        errors(patch, 400, 404, 409, 422);

        ObjectNode delete = operation(
                item, "delete", "delete" + name, type.name(), "Delete a " + type.name() + "; returns its last state");
        parameters(delete, "IfMatch");
        ObjectNode propagation = schema("string").put("default", "background");
        propagation.putArray("enum").add("background").add("orphan");
        queryParameter(
                parametersOf(delete),
                "propagation",
                propagation,
                "What happens to the dependents: background deletes them after the owner, orphan keeps them.");
        if (type.name().equals("workspace")) {
            queryParameter(
                    parametersOf(delete),
                    "force",
                    schema("boolean").put("default", false),
                    "Delete a busy workspace (unexpired lease or unfinished taskrun) instead of 409 busy; admin only.");
        }
        written(delete, "200", name, false);
        errors(delete, 400, 404, 409);
        accepted(delete, "Finalizers remain: the resource has a deletionTime and goes once they are removed");
    }

    private void addList(ObjectNode collection, TypeDefinition type, String name) {
        ObjectNode list = operation(
                collection,
                "get",
                "list" + name + "s",
                type.name(),
                "List or watch the resources of type " + type.name());
        list.put(
                "description",
                "Returns one page. With watch=true it is an event stream instead: sinceVersion and timeoutSeconds apply,"
                        + " and sort, limit and continue are ignored. To follow a list, watch from the version it returned.");
        parameters(list, "Inherit", "Subtree", "LabelSelector");
        TreeSet<String> filterable = new TreeSet<>(Selectors.systemFields());
        TreeSet<String> sortable = new TreeSet<>(Selectors.systemFields());
        for (String field : type.indexedFields()) {
            boolean many = field.endsWith("[]");
            filterable.add(many ? field.substring(0, field.length() - 2) : field);
            if (!many) {
                sortable.add(field);
            }
        }
        queryParameter(
                parametersOf(list),
                "fieldSelector",
                schema("string"),
                "Comma-separated requirements on fields, e.g. id=x. Fields: " + String.join(", ", filterable) + ".");
        queryParameter(
                parametersOf(list),
                "sort",
                schema("string"),
                "Comma-separated fields, - for descending; createdTime by default. Fields: "
                        + String.join(", ", sortable)
                        + ".");
        if (!type.textFields().isEmpty()) {
            queryParameter(
                    parametersOf(list),
                    "q",
                    schema("string"),
                    "Full-text search: every whole word (case-insensitive) must occur in one of: "
                            + String.join(", ", type.textFields())
                            + ".");
        }
        parameters(list, "Limit", "Continue", "Watch", "SinceVersion", "TimeoutSeconds", "LastEventId");
        ObjectNode ok = ok(list, "One page, or the event stream when watch=true");
        content(ok, JSON, ref(name + "_List"));
        streamContent(ok, name + "_Event");
        errors(list, 400, 404, 410);
    }

    // Schemas

    private void addResourceSchemas(
            String name, String description, String type, ObjectNode schema, IdStrategy ids, String idPattern) {
        ObjectNode body = BodySchemas.component(type, schema, SCHEMAS + name + "_Body");
        schemas.set(name + "_Body", body);

        ObjectNode envelope = envelope(description);
        ((ObjectNode) envelope.get("properties").get("type")).put("const", type);
        schemas.set(name, BodySchemas.merge(envelope, body));

        ObjectNode create = schema("object");
        create.put("description", "Input to create it. " + name + "_Body has the full rules of the body.");
        ObjectNode createProperties = create.putObject("properties");
        if (ids == IdStrategy.NAME) {
            createProperties
                    .putObject("id")
                    .put("type", "string")
                    .put("description", idPattern == null ? "The id." : "The id. All of it must match " + idPattern);
            create.putArray("required").add("id");
        }
        writableMembers(createProperties);
        if (type.equals(Plans.TYPE)) {
            finalizersMember(createProperties); // a plan cannot have owners
        } else {
            ownershipMembers(createProperties);
        }
        schemas.set(name + "_Create", BodySchemas.merge(create, body));

        ObjectNode replace = schema("object");
        replace.put(
                "description",
                "The whole new state; fields left out are removed. " + name + "_Body has the full rules of the body.");
        ObjectNode replaceProperties = replace.putObject("properties");
        replaceProperties
                .putObject("version")
                .put("type", "integer")
                .put("format", "int64")
                .put("description", "The version to replace, when If-Match is not sent.");
        writableMembers(replaceProperties);
        if (type.equals(Plans.TYPE)) {
            finalizersMember(replaceProperties);
        } else {
            ownershipMembers(replaceProperties);
        }
        schemas.set(name + "_Replace", BodySchemas.merge(replace, body));
    }

    private void addListSchemas(String name) {
        addPageSchema(name, name + "_List");
        addEventSchemas(name + "_Event", name);
    }

    /** {@code listName}: one page of {@code name} resources. */
    private void addPageSchema(String name, String listName) {
        ObjectNode list = schema("object");
        ObjectNode properties = list.putObject("properties");
        ObjectNode items = properties.putObject("items").put("type", "array");
        items.set("items", ref(name));
        properties
                .putObject("version")
                .put("type", "integer")
                .put("format", "int64")
                .put("description", "Revision of the list: watch from it to follow later changes.");
        ObjectNode next = properties.putObject("continue");
        next.putArray("type").add("string").add("null");
        next.put("description", "Token of the next page, null on the last one.");
        list.putArray("required").add("items").add("version").add("continue");
        schemas.set(listName, list);
    }

    /** {@code eventName}: a change of a {@code resource}, a bookmark or an error. */
    private void addEventSchemas(String eventName, String resource) {
        ObjectNode change = schema("object");
        ObjectNode properties = change.putObject("properties");
        properties
                .putObject("event")
                .put("type", "string")
                .putArray("enum")
                .add("ADDED")
                .add("MODIFIED")
                .add("DELETED");
        properties
                .putObject("version")
                .put("type", "integer")
                .put("format", "int64")
                .put("description", "Revision of the change: resume from it.");
        ObjectNode object = properties.putObject("object");
        object.put("$ref", SCHEMAS + resource)
                .put("description", "State after the change; the last state for DELETED.");
        change.putArray("required").add("event").add("version").add("object");
        schemas.set(resource + "_Change", change);

        ObjectNode event = MAPPER.createObjectNode();
        event.put("description", "One event of a watch. Ignore events of an unknown kind.");
        event.putArray("oneOf")
                .add(ref(resource + "_Change"))
                .add(ref("Api_Bookmark"))
                .add(ref("Api_WatchError"));
        schemas.set(eventName, event);
    }

    private void addSharedSchemas() {
        ObjectNode resource = envelope("A resource of any type: the system fields, plus the body fields of its type.");
        schemas.set("Api_Resource", resource);
        ObjectNode owner = schema("object");
        owner.put("description", "An owner of a resource.");
        ObjectNode ownerProperties = owner.putObject("properties");
        ownerProperties.putObject("type").put("type", "string");
        ownerProperties.putObject("id").put("type", "string");
        owner.putArray("required").add("type").add("id");
        schemas.set("Api_OwnerReference", owner);
        addEventSchemas("Api_AnyEvent", "Api_Resource");
        addPageSchema("Api_Resource", "Api_ResourceList");

        ObjectNode bookmark = schema("object");
        bookmark.put("description", "Everything up to version was delivered: resume from it.");
        ObjectNode bookmarkProperties = bookmark.putObject("properties");
        bookmarkProperties.putObject("event").put("type", "string").put("const", "BOOKMARK");
        bookmarkProperties.putObject("version").put("type", "integer").put("format", "int64");
        bookmark.putArray("required").add("event").add("version");
        schemas.set("Api_Bookmark", bookmark);

        ObjectNode error = schema("object");
        error.put("description", "The watch cannot be resumed: list again. The stream ends after it.");
        ObjectNode errorProperties = error.putObject("properties");
        errorProperties.putObject("event").put("type", "string").put("const", "ERROR");
        ObjectNode detail = errorProperties.putObject("error").put("type", "object");
        ObjectNode detailProperties = detail.putObject("properties");
        detailProperties.putObject("code").put("type", "string");
        detailProperties.putObject("status").put("type", "integer");
        detailProperties.putObject("title").put("type", "string");
        detailProperties.putObject("detail").put("type", "string");
        detail.putArray("required").add("code").add("status").add("title").add("detail");
        error.putArray("required").add("event").add("error");
        schemas.set("Api_WatchError", error);

        ObjectNode patch = schema("object");
        patch.put(
                "description",
                "The fields to change: body fields, labels, expireTime, ownerReferences and finalizers.");
        schemas.set("Api_MergePatch", patch);

        ObjectNode info = schema("object");
        ObjectNode infoProperties = info.putObject("properties");
        infoProperties.putObject("version").put("type", "string").put("description", "Server build version.");
        infoProperties
                .putObject("apiVersions")
                .put("type", "array")
                .putObject("items")
                .put("type", "string");
        infoProperties.putObject("timezone").put("type", "string").put("description", "IANA timezone of day ids.");
        infoProperties
                .putObject("today")
                .put("type", "string")
                .put("format", "date")
                .put("description", "The server's current day in that timezone.");
        infoProperties
                .putObject("revision")
                .put("type", "integer")
                .put("format", "int64")
                .put("description", "Revision of the last write.");
        ObjectNode oidcProperty = ref("Api_OidcClient");
        oidcProperty.put("description", "The UI's OpenID Connect client; absent when no issuer is configured.");
        infoProperties.set("oidc", oidcProperty);
        info.putArray("required")
                .add("version")
                .add("apiVersions")
                .add("timezone")
                .add("today")
                .add("revision");
        schemas.set("Api_ServerInfo", info);

        ObjectNode oidcClient = schema("object");
        ObjectNode oidcClientProperties = oidcClient.putObject("properties");
        oidcClientProperties
                .putObject("issuer")
                .put("type", "string")
                .put("description", "Issuer URI of the provider.");
        oidcClientProperties
                .putObject("clientId")
                .put("type", "string")
                .put("description", "Public client id of the UI.");
        oidcClient.putArray("required").add("issuer").add("clientId");
        schemas.set("Api_OidcClient", oidcClient);

        schemas.set("Api_Problem", problem());
    }

    private static ObjectNode problem() {
        ObjectNode problem = schema("object");
        problem.put("description", "An error (RFC 9457). Some codes add members of their own.");
        ObjectNode properties = problem.putObject("properties");
        properties.putObject("type").put("type", "string").put("format", "uri-reference");
        properties.putObject("title").put("type", "string");
        properties.putObject("status").put("type", "integer");
        properties.putObject("detail").put("type", "string");
        properties.putObject("instance").put("type", "string").put("format", "uri-reference");
        ObjectNode code = properties.putObject("code").put("type", "string");
        code.put("description", "Stable error code to switch on. New codes may be added.");
        ArrayNode examples = code.putArray("examples");
        for (ErrorCode value : ErrorCode.values()) {
            examples.add(value.code());
        }
        ObjectNode errors = properties.putObject("errors").put("type", "array");
        errors.put("description", "The offending places of the request body.");
        ObjectNode error = errors.putObject("items").put("type", "object");
        ObjectNode errorProperties = error.putObject("properties");
        errorProperties.putObject("pointer").put("type", "string").put("description", "JSON pointer.");
        errorProperties.putObject("message").put("type", "string");
        error.putArray("required").add("pointer").add("message");
        properties.putObject("resourceKey").put("type", "string").put("description", "type/plan/id concerned.");
        problem.putArray("required").add("type").add("title").add("status").add("code");
        return problem;
    }

    /** The system fields every stored resource has. */
    private static ObjectNode envelope(String description) {
        ObjectNode envelope = schema("object");
        envelope.put("description", description);
        ObjectNode properties = envelope.putObject("properties");
        properties.putObject("type").put("type", "string");
        properties.putObject("plan").put("type", "string").put("description", "Dotted path of the owning plan.");
        properties.putObject("id").put("type", "string");
        properties
                .putObject("version")
                .put("type", "integer")
                .put("format", "int64")
                .put("description", "Revision of the last write.");
        ArrayNode required = envelope.putArray("required");
        List.of("type", "plan", "id", "version").forEach(required::add);
        for (String time : List.of("createdTime", "updatedTime")) {
            properties.putObject(time).put("type", "string").put("format", "date-time");
            required.add(time);
        }
        for (String principal : List.of("createdBy", "updatedBy")) {
            properties.putObject(principal).put("type", "string");
            required.add(principal);
        }
        writableMembers(properties);
        ownershipMembers(properties);
        properties
                .putObject("deletionTime")
                .put("type", "string")
                .put("format", "date-time")
                .put("description", "Set by a delete while finalizers remain; set by the server only.");
        return envelope;
    }

    private static void dryRunParameter(ObjectNode operation) {
        queryParameter(
                parametersOf(operation),
                "dryRun",
                schema("boolean").put("default", false),
                "Check the write, admission included, without storing it.");
    }

    /** The garbage collection fields a client may set. */
    private static void ownershipMembers(ObjectNode properties) {
        ObjectNode owners = properties.putObject("ownerReferences").put("type", "array");
        owners.put("description", "The resources that own this one.");
        owners.set("items", ref("Api_OwnerReference"));
        finalizersMember(properties);
    }

    private static void finalizersMember(ObjectNode properties) {
        ObjectNode finalizers = properties.putObject("finalizers").put("type", "array");
        finalizers.put("description", "Names that block the removal of a deleted resource until they are removed.");
        finalizers.putObject("items").put("type", "string");
    }

    /** The system fields a client may set. */
    private static void writableMembers(ObjectNode properties) {
        properties
                .putObject("labels")
                .put("type", "object")
                .putObject("additionalProperties")
                .put("type", "string");
        properties
                .putObject("expireTime")
                .put("type", "string")
                .put("format", "date-time")
                .put("description", "From this time on the resource is absent.");
    }

    // Shared parameters and responses

    private static void addParameters(ObjectNode parameters) {
        ObjectNode positive = schema("integer").put("format", "int64").put("minimum", 1);
        ObjectNode revision = schema("integer").put("format", "int64").put("minimum", 0);
        parameter(parameters, "Plan", "plan", "path", schema("string"), "Dotted path of the plan, e.g. a.b.");
        parameter(parameters, "Id", "id", "path", schema("string"), "Id of the resource.");
        parameter(parameters, "UploadRef", "ref", "path", schema("string"), "The contentRef of an upload.");
        parameter(parameters, "TypeName", "type", "path", schema("string"), "Name of a registered type.");
        parameter(
                parameters, "IfMatch", "If-Match", "header", schema("string"), "Expected version, quoted as in ETag.");
        parameter(
                parameters,
                "IdempotencyKey",
                "Idempotency-Key",
                "header",
                schema("string"),
                "Makes a retry safe: the same key and body return the first result.");
        parameter(
                parameters,
                "Inherit",
                "inherit",
                "query",
                schema("boolean").put("default", true),
                "Include the resources of the ancestor plans. Exclusive with subtree=true.");
        parameter(
                parameters,
                "Subtree",
                "subtree",
                "query",
                schema("boolean").put("default", false),
                "Include the resources of all sub-plans of the plan instead of its ancestors'. Exclusive with inherit=true.");
        parameter(
                parameters,
                "LabelSelector",
                "labelSelector",
                "query",
                schema("string"),
                "Comma-separated requirements on labels, e.g. ready=true.");
        parameter(
                parameters,
                "Limit",
                "limit",
                "query",
                schema("integer").put("minimum", 1).put("maximum", 500).put("default", 100),
                "Page size.");
        parameter(
                parameters,
                "Continue",
                "continue",
                "query",
                schema("string"),
                "The continue token of the previous page, with the same other parameters.");
        parameter(
                parameters,
                "Watch",
                "watch",
                "query",
                schema("boolean").put("default", false),
                "Stream changes instead of listing: NDJSON, or SSE with Accept: text/event-stream.");
        parameter(
                parameters,
                "SinceVersion",
                "sinceVersion",
                "query",
                revision,
                "Watch the changes after this revision; new changes only when absent.");
        parameter(
                parameters,
                "TimeoutSeconds",
                "timeoutSeconds",
                "query",
                positive,
                "End the stream after this time; the server may end it earlier.");
        parameter(
                parameters,
                "LastEventId",
                "Last-Event-ID",
                "header",
                revision.deepCopy(),
                "Resume a watch after this revision; wins over sinceVersion. Sent by SSE clients.");
    }

    private static void parameter(
            ObjectNode parameters, String component, String name, String in, ObjectNode schema, String description) {
        ObjectNode parameter =
                parameters.putObject(component).put("name", name).put("in", in).put("description", description);
        if (in.equals("path")) {
            parameter.put("required", true);
        }
        parameter.set("schema", schema);
    }

    private static void addResponses(ObjectNode responses) {
        for (int status : new int[] {400, 403, 404, 409, 410, 422}) {
            problemResponse(responses, responseName(status), description(status));
        }
        problemResponse(responses, "Error", "Any other error.");
    }

    private static void problemResponse(ObjectNode responses, String name, String description) {
        content(responses.putObject(name).put("description", description), PROBLEM, ref("Api_Problem"));
    }

    private static String responseName(int status) {
        return switch (status) {
            case 400 -> "BadRequest";
            case 403 -> "Forbidden";
            case 404 -> "NotFound";
            case 409 -> "Conflict";
            case 410 -> "Gone";
            case 422 -> "Unprocessable";
            default -> throw new IllegalArgumentException("no response component for status " + status);
        };
    }

    private static String description(int status) {
        return switch (status) {
            case 400 -> "The request is malformed.";
            case 403 -> "Not allowed.";
            case 404 -> "The plan, type or resource does not exist.";
            case 409 -> "The request conflicts with the current state, e.g. another version.";
            case 410 -> "The revision is no longer available: list again.";
            case 422 -> "The request is well-formed but breaks a rule of the type.";
            default -> throw new IllegalArgumentException("no response component for status " + status);
        };
    }

    // Building blocks

    private static ObjectNode operation(ObjectNode path, String method, String id, String tag, String summary) {
        ObjectNode operation = path.putObject(method).put("operationId", id).put("summary", summary);
        operation.putArray("tags").add(tag);
        return operation;
    }

    /** The parameter list of a path or operation, created on first use. */
    private static ArrayNode parametersOf(ObjectNode owner) {
        return owner.withArray("/parameters");
    }

    /** Adds references to shared parameters. */
    private static void parameters(ObjectNode owner, String... components) {
        for (String component : components) {
            parametersOf(owner).addObject().put("$ref", "#/components/parameters/" + component);
        }
    }

    private static void queryParameter(ArrayNode parameters, String name, ObjectNode schema, String description) {
        ObjectNode parameter =
                parameters.addObject().put("name", name).put("in", "query").put("description", description);
        parameter.set("schema", schema);
    }

    private static void body(ObjectNode operation, String mediaType, ObjectNode schema) {
        content(operation.putObject("requestBody").put("required", true), mediaType, schema);
    }

    private static ObjectNode ok(ObjectNode operation, String description) {
        return operation.putObject("responses").putObject("200").put("description", description);
    }

    private static void response(
            ObjectNode operation, String status, String description, String mediaType, ObjectNode schema) {
        ObjectNode response = operation.putObject("responses").putObject(status).put("description", description);
        content(response, mediaType, schema);
        errors(operation);
    }

    /** A success response carrying one resource, with its version as the ETag. */
    private static void written(ObjectNode operation, String status, String resource, boolean created) {
        ObjectNode response = operation
                .putObject("responses")
                .putObject(status)
                .put("description", created ? "The created resource" : "The resource");
        ObjectNode headers = response.putObject("headers");
        headers.putObject("ETag").put("description", "The version, quoted.").set("schema", schema("string"));
        if (created) {
            headers.putObject("Location")
                    .put("description", "Path of the resource.")
                    .set("schema", schema("string"));
        }
        content(response, JSON, ref(resource));
    }

    /** A 202 response with the same headers and content as the 200 one, for a deletion that finishes later. */
    private static void accepted(ObjectNode operation, String description) {
        ObjectNode responses = (ObjectNode) operation.get("responses");
        ObjectNode accepted = (ObjectNode) responses.get("200").deepCopy();
        accepted.put("description", description);
        responses.set("202", accepted);
    }

    private static void errors(ObjectNode operation, int... statuses) {
        ObjectNode responses = (ObjectNode) operation.get("responses");
        for (int status : statuses) {
            responses.putObject(String.valueOf(status)).put("$ref", "#/components/responses/" + responseName(status));
        }
        responses.putObject("default").put("$ref", "#/components/responses/Error");
    }

    private static void content(ObjectNode owner, String mediaType, ObjectNode schema) {
        owner.withObject("/content").putObject(mediaType).set("schema", schema);
    }

    /** Both watch formats. OpenAPI 3.1 cannot type the items of a stream, so the schema is that of one event. */
    private static void streamContent(ObjectNode response, String event) {
        content(response, NDJSON, ref(event).put("description", "One line of the stream."));
        content(
                response,
                SSE,
                schema("string")
                        .put(
                                "description",
                                "Frames with id (the revision), event (the kind) and data (a " + event + ")."));
    }

    private static ObjectNode schema(String type) {
        return MAPPER.createObjectNode().put("type", type);
    }

    private static ObjectNode ref(String component) {
        return MAPPER.createObjectNode().put("$ref", SCHEMAS + component);
    }
}
