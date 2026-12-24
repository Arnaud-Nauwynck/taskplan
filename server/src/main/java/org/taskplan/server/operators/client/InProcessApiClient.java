package org.taskplan.server.operators.client;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import org.taskplan.server.api.QueryRules;
import org.taskplan.server.api.ResourceController;
import org.taskplan.server.core.ApiExceptions.GoneException;
import org.taskplan.server.core.ApiExceptions.InvalidException;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.ListResult;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.SecretFields;
import org.taskplan.server.core.Selectors;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.operators.webhook.WebhookSubscriptions;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import org.taskplan.server.security.Verb;
import org.taskplan.server.watch.WatchFilter;
import org.taskplan.server.watch.WatchHub;
import org.taskplan.server.watch.WatchItem;
import org.taskplan.server.watch.WatchSubscription;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The {@link ApiClient} of built-in operators: calls the REST handlers' service code directly, in the same JVM, so there is
 * no HTTP hop and no table access. Each call runs as {@link #principal()} through {@link Principals#runAs}, so admission
 * and RBAC are exactly those of a request by that principal.
 */
public final class InProcessApiClient implements ApiClient {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ResourceController controller;
    private final WatchHub hub;
    private final Authorizer authorizer;
    private final TypeCatalog types;
    private final Plans plans;
    private final Principal principal;

    /**
     * @param principal the operator's identity, usually {@code Principal.system("<operator>")}
     */
    public InProcessApiClient(
            ResourceController controller,
            WatchHub hub,
            Authorizer authorizer,
            TypeCatalog types,
            Plans plans,
            Principal principal) {
        this.controller = controller;
        this.hub = hub;
        this.authorizer = authorizer;
        this.types = types;
        this.plans = plans;
        this.principal = principal;
    }

    /** The principal every call of this client runs as. */
    public Principal principal() {
        return principal;
    }

    @Override
    public Resource get(ResourceKey key) {
        return as(() -> parseResource(controller.get(key.plan(), key.type(), key.id())));
    }

    @Override
    public ListResult list(ListOptions options) {
        if (options.plan() == null) {
            return listEveryPlan(options);
        }
        return as(() -> {
            ResponseEntity<String> response = options.subtree()
                    ? controller.listSubtree(
                            options.plan(),
                            options.type(),
                            options.labelSelector(),
                            options.fieldSelector(),
                            options.limit(),
                            options.continueToken())
                    : controller.list(
                            options.plan(),
                            options.type(),
                            options.inherit(),
                            options.labelSelector(),
                            options.fieldSelector(),
                            null,
                            options.limit(),
                            options.continueToken());
            JsonNode page = readTree(response.getBody());
            List<Resource> items = new ArrayList<>();
            for (JsonNode item : page.get("items")) {
                items.add(ResourceCodec.fromJson(item.toString().getBytes(StandardCharsets.UTF_8)));
            }
            JsonNode next = page.get("continue");
            String token = next == null || next.isNull() ? null : next.stringValue();
            return new ListResult(items, page.get("version").longValue(), token);
        });
    }

    @Override
    public Resource create(String plan, String type, ObjectNode body) {
        return as(() -> parseResource(controller.create(plan, type, null, false, bytes(body))));
    }

    @Override
    public Resource patch(ResourceKey key, ObjectNode patch, Long expectedVersion) {
        return as(() -> parseResource(
                controller.patch(key.plan(), key.type(), key.id(), etag(expectedVersion), false, bytes(patch))));
    }

    @Override
    public Resource delete(ResourceKey key, Long expectedVersion) {
        return as(
                () -> parseResource(controller.delete(key.plan(), key.type(), key.id(), etag(expectedVersion), false)));
    }

    /** The list of every plan: every top-level plan tree, not only {@code root}'s (see {@link ListOptions#everyPlan}). */
    private ListResult listEveryPlan(ListOptions options) {
        return as(() -> {
            if (options.limit() < 1 || options.limit() > ResourceController.MAX_PAGE_SIZE) {
                throw new InvalidException(
                        "limit must be between 1 and " + ResourceController.MAX_PAGE_SIZE + ", got " + options.limit());
            }
            TypeDefinition definition = types.get(options.type());
            authorizer.checkList(options.type(), null);
            Selectors.FieldSelector fields = Selectors.FieldSelector.parse(options.fieldSelector());
            fields = QueryRules.checkDeclared(definition, fields, List.of());
            ListResult page = plans.listEveryPlan(new ListQuery(
                    options.type(),
                    Set.of(),
                    false,
                    Selectors.LabelSelector.parse(options.labelSelector()),
                    fields,
                    List.of(),
                    options.limit(),
                    options.continueToken()));
            // The same redaction as the REST list, but for subscriptions: this list never leaves the server, and the
            // webhook dispatcher reads the secret from it to sign its deliveries.
            List<Resource> items = WebhookSubscriptions.TYPE.equals(options.type())
                    ? page.items()
                    : page.items().stream().map(SecretFields::redact).toList();
            return new ListResult(items, page.revision(), page.continueToken());
        });
    }

    @Override
    public ApiWatch watch(WatchOptions options) {
        return as(() -> {
            // every plan (plan == null) is the whole server: the watch filter with no plans sees all of them
            TypeDefinition definition = options.plan() == null
                    ? types.get(options.type())
                    : QueryRules.definitionFor(types, options.plan(), options.type());
            authorizer.check(options.type(), Verb.WATCH);
            Selectors.FieldSelector fields = Selectors.FieldSelector.parse(options.fieldSelector());
            fields = QueryRules.checkDeclared(definition, fields, List.of());
            if (options.plan() != null) {
                plans.requireExists(options.plan());
            }
            // a subtree watch is the plan's own scope plus its sub-plans (includeSubPlans); an inherited one, the
            // ancestors
            Set<String> scope = options.plan() == null
                    ? Set.of()
                    : options.inherit() ? WatchFilter.inheritedScope(options.plan()) : Set.of(options.plan());
            WatchFilter filter = new WatchFilter(
                    options.type(),
                    scope,
                    options.subtree(),
                    Selectors.LabelSelector.parse(options.labelSelector()),
                    fields,
                    authorizer.watchAccess(principal));
            long current = hub.storeRevision();
            if (options.sinceVersion() > current) {
                // as REST: the store was reset or restored, and the caller's cache belongs to another history
                throw new GoneException(
                        "revision " + options.sinceVersion() + " is ahead of the current revision " + current);
            }
            WatchSubscription subscription =
                    hub.subscribe(options.sinceVersion(), filter, WatchHub.DEFAULT_QUEUE_CAPACITY);
            return new ApiWatch() {
                @Override
                public WatchItem next(Duration idle) throws InterruptedException {
                    return subscription.next(idle);
                }

                @Override
                public void close() {
                    subscription.close();
                }
            };
        });
    }

    private <T> T as(java.util.function.Supplier<T> call) {
        return Principals.runAs(principal, call);
    }

    private static String etag(Long expectedVersion) {
        return expectedVersion == null ? null : "\"" + expectedVersion + "\"";
    }

    private static byte[] bytes(ObjectNode node) {
        return node.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static JsonNode readTree(String json) {
        return JSON.readTree(json);
    }

    private static Resource parseResource(ResponseEntity<String> response) {
        return ResourceCodec.fromJson(response.getBody().getBytes(StandardCharsets.UTF_8));
    }
}
