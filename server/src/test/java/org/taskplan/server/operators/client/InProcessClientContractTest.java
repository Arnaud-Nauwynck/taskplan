package org.taskplan.server.operators.client;

import java.time.Duration;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.taskplan.client.Json;
import org.taskplan.client.api.ApiClient;
import org.taskplan.client.api.ApiException;
import org.taskplan.client.api.GoneException;
import org.taskplan.client.api.ListPage;
import org.taskplan.client.api.WatchItem;
import org.taskplan.client.model.Resource;
import org.taskplan.server.api.ResourceController;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.watch.WatchHub;
import tools.jackson.databind.node.ObjectNode;

/** {@link ClientContractTest} in-process: the client library's interface over the server's {@link InProcessApiClient}. */
class InProcessClientContractTest extends ClientContractTest {

    @Autowired
    ResourceController controller;

    @Autowired
    WatchHub hub;

    @Autowired
    Authorizer authorizer;

    @Autowired
    TypeCatalog types;

    @Autowired
    Plans plans;

    @Override
    ApiClient createClient() {
        return new Adapter(new InProcessApiClient(
                controller, hub, authorizer, types, plans, Principal.user(Authorizer.BREAK_GLASS_ADMIN)));
    }

    /** Maps the types and errors of the in-process client to those of the client library. */
    private record Adapter(InProcessApiClient server) implements ApiClient {

        @Override
        public Resource get(String plan, String type, String id) {
            return mapped(() -> convert(server.get(new ResourceKey(type, plan, id))));
        }

        @Override
        public ListPage list(ListOptions options) {
            return mapped(() -> {
                var page = server.list(new org.taskplan.server.operators.client.ApiClient.ListOptions(
                        options.plan(),
                        options.type(),
                        options.inherit(),
                        options.subtree(),
                        options.labelSelector(),
                        options.fieldSelector(),
                        options.limit() > 0 ? options.limit() : ResourceController.MAX_PAGE_SIZE,
                        options.continueToken()));
                return new ListPage(
                        page.items().stream().map(Adapter::convert).toList(), page.revision(), page.continueToken());
            });
        }

        @Override
        public Resource create(String plan, String type, ObjectNode body) {
            return mapped(() -> convert(server.create(plan, type, body)));
        }

        @Override
        public Resource patch(String plan, String type, String id, ObjectNode patch, Long expectedVersion) {
            return mapped(() -> convert(server.patch(new ResourceKey(type, plan, id), patch, expectedVersion)));
        }

        @Override
        public Resource delete(String plan, String type, String id, Long expectedVersion) {
            return mapped(() -> convert(server.delete(new ResourceKey(type, plan, id), expectedVersion)));
        }

        @Override
        public ApiWatch watch(WatchOptions options) {
            var watch = mapped(() -> server.watch(new org.taskplan.server.operators.client.ApiClient.WatchOptions(
                    options.plan(),
                    options.types().get(0),
                    options.inherit(),
                    options.subtree(),
                    options.labelSelector(),
                    options.fieldSelector(),
                    options.sinceVersion())));
            return new ApiWatch() {
                @Override
                public WatchItem next(Duration idle) throws InterruptedException {
                    return switch (watch.next(idle)) {
                        case org.taskplan.server.watch.WatchItem.Change change ->
                            new WatchItem.Change(
                                    change.event().type().name(),
                                    change.event().version(),
                                    convert(change.event().object()));
                        case org.taskplan.server.watch.WatchItem.Bookmark bookmark ->
                            new WatchItem.Bookmark(bookmark.revision());
                        case org.taskplan.server.watch.WatchItem.Closed closed -> new WatchItem.Closed(closed.reason());
                    };
                }

                @Override
                public void close() {
                    watch.close();
                }
            };
        }

        private static Resource convert(org.taskplan.server.core.Resource resource) {
            return Json.mapper().readValue(ResourceCodec.toJson(resource), Resource.class);
        }

        private static <T> T mapped(Supplier<T> call) {
            try {
                return call.get();
            } catch (org.taskplan.server.core.ApiExceptions.GoneException e) {
                throw new GoneException(e.getMessage(), "");
            } catch (org.taskplan.server.core.ApiException e) {
                throw new ApiException(e.status(), e.getMessage(), "");
            }
        }
    }
}
