package org.taskplan.server.store.file;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.Mutation;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.Selectors.FieldSelector;
import org.taskplan.server.core.Selectors.LabelSelector;
import org.taskplan.server.core.TypeDefinition;
import org.taskplan.server.core.TypeDefinition.IdStrategy;
import org.taskplan.server.core.TypeDefinition.Reference;
import org.taskplan.server.core.TypeDefinition.Scope;
import org.taskplan.server.store.StoreSupport;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The indexed list must return what a full scan returns. Random writes (creates, updates, deletes, batches, expired
 * resources) and random queries run against the store and against a model that is scanned in full. The model is
 * checked after snapshots and restarts too, which rebuild the indexes from the snapshot and the log.
 */
class ResourceIndexConsistencyTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final List<String> PLANS = List.of("root", "a", "a.b", "a.c", "b");
    private static final List<String> LABEL_QUERIES = List.of(
            "",
            "ready=true",
            "ready=false",
            "ready in (true,false)",
            "team in (x,y)",
            "team",
            "!zone",
            "ready!=true",
            "team=z,ready=true",
            "zone notin (x)",
            "zone=x",
            "team=nobody");
    private static final List<String> FIELD_QUERIES = List.of(
            "",
            "status==todo",
            "status!=done",
            "priority>=2",
            "priority<3",
            "priority>1",
            "score==7",
            "score>5",
            "score<=7",
            "score>=10",
            "score<abc",
            "blockedBy==t3",
            "blockedBy!=t3",
            "status==todo,priority>=2",
            "priority>2,blockedBy==t5",
            "status==nothing");

    /** Declared as the indexed fields and references of the test type: arrays, numbers, strings and a reference. */
    static final TypeDefinition TASK = new TypeDefinition(
            "task",
            IdStrategy.NAME,
            null,
            Scope.PLAN,
            null,
            List.of("status", "priority", "score", "blockedBy[]"),
            List.of(),
            List.of(),
            List.of(new Reference("blockedBy", "task", true)),
            false);

    @TempDir
    Path dir;

    @Test
    void indexedListsMatchFullScanAcrossWritesSnapshotsAndRestarts() {
        Random rnd = new Random(20261222L);
        TreeMap<ResourceKey, Resource> model = new TreeMap<>(StoreSupport.ORDER);
        long[] revision = {0};

        FileResourceStore store = open();
        store.declareIndexes(TASK);
        for (int phase = 0; phase < 3; phase++) {
            for (int i = 0; i < 400; i++) {
                commitRandom(store, model, revision, rnd);
            }
            assertSameAsScan(store, model, revision[0], rnd, 80);
            if (phase == 0) {
                store.snapshot();
            }
            store.close();
            store = open(); // rebuilds the indexes by replay, from the snapshot when there is one
            store.declareIndexes(TASK);
            assertSameAsScan(store, model, revision[0], rnd, 80);
        }
        store.close();
    }

    @Test
    void droppedDeclarationStillAnswersCorrectly() {
        Random rnd = new Random(7L);
        TreeMap<ResourceKey, Resource> model = new TreeMap<>(StoreSupport.ORDER);
        long[] revision = {0};
        try (FileResourceStore store = open()) {
            store.declareIndexes(TASK);
            for (int i = 0; i < 200; i++) {
                commitRandom(store, model, revision, rnd);
            }
            store.dropIndexes("task");
            // without a declaration there is no reference index: lists still scan, referrers are not answered
            assertSameAsScan(store, model, revision[0], rnd, 40, false);
            for (int i = 0; i < 100; i++) {
                commitRandom(store, model, revision, rnd);
            }
            store.declareIndexes(TASK);
            assertSameAsScan(store, model, revision[0], rnd, 40);
        }
    }

    private FileResourceStore open() {
        return new FileResourceStore(dir, CLOCK);
    }

    private static void commitRandom(
            FileResourceStore store, TreeMap<ResourceKey, Resource> model, long[] revision, Random rnd) {
        int size = 1 + rnd.nextInt(3);
        List<Mutation> batch = new ArrayList<>();
        Set<ResourceKey> touched = new HashSet<>();
        for (int i = 0; i < size; i++) {
            Mutation mutation = randomMutation(model, rnd);
            ResourceKey key = keyOf(mutation);
            if (touched.add(key)) {
                batch.add(mutation);
            }
        }
        StoreSupport.Plan plan = StoreSupport.plan(model, batch, revision[0], NOW);
        for (Map.Entry<ResourceKey, Resource> change : plan.changes().entrySet()) {
            if (change.getValue() == null) {
                model.remove(change.getKey());
            } else {
                model.put(change.getKey(), change.getValue());
            }
        }
        revision[0] = plan.revision();
        store.commit(batch);
        assertThat(store.currentRevision()).isEqualTo(revision[0]);
    }

    private static Mutation randomMutation(TreeMap<ResourceKey, Resource> model, Random rnd) {
        ResourceKey key = new ResourceKey("task", PLANS.get(rnd.nextInt(PLANS.size())), "t" + rnd.nextInt(40));
        Resource current = StoreSupport.live(model, key, NOW);
        if (current == null) {
            return new Mutation.Create(randomTask(key, rnd));
        }
        return rnd.nextInt(3) == 0 ? new Mutation.Delete(key, null) : new Mutation.Update(randomTask(key, rnd), null);
    }

    private static ResourceKey keyOf(Mutation mutation) {
        return switch (mutation) {
            case Mutation.Create create -> ResourceKey.of(create.resource());
            case Mutation.Update update -> ResourceKey.of(update.resource());
            case Mutation.Delete delete -> delete.key();
            case Mutation.Expire expire -> expire.key();
        };
    }

    private static Resource randomTask(ResourceKey key, Random rnd) {
        ObjectNode body = JSON.createObjectNode();
        body.put("status", pick(rnd, "todo", "doing", "done"));
        if (rnd.nextInt(4) > 0) {
            body.put("priority", rnd.nextInt(6));
        }
        switch (rnd.nextInt(4)) {
            case 0 -> body.put("score", pick(rnd, "7", "10", "abc"));
            case 1 -> body.put("score", rnd.nextInt(12));
            default -> {
                // absent
            }
        }
        if (rnd.nextBoolean()) {
            ArrayNode blockers = body.putArray("blockedBy");
            for (int i = rnd.nextInt(3); i > 0; i--) {
                blockers.add("t" + rnd.nextInt(8));
            }
        }
        Map<String, String> labels = new TreeMap<>();
        if (rnd.nextInt(3) > 0) {
            labels.put("ready", pick(rnd, "true", "false"));
        }
        if (rnd.nextInt(2) == 0) {
            labels.put("team", pick(rnd, "x", "y", "z"));
        }
        if (rnd.nextInt(4) == 0) {
            labels.put("zone", pick(rnd, "x", "w"));
        }
        // an expired resource is absent to every read and list, and its key may be created again
        Instant expire = rnd.nextInt(10) == 0 ? NOW.minusSeconds(3600) : null;
        return new Resource(key.type(), key.plan(), key.id(), 0, NOW, NOW, "agent-1", "agent-1", labels, expire, body);
    }

    private static void assertSameAsScan(
            FileResourceStore store, TreeMap<ResourceKey, Resource> model, long revision, Random rnd, int queries) {
        assertSameAsScan(store, model, revision, rnd, queries, true);
    }

    private static void assertSameAsScan(
            FileResourceStore store,
            TreeMap<ResourceKey, Resource> model,
            long revision,
            Random rnd,
            int queries,
            boolean withReferrers) {
        for (int i = 0; i < queries; i++) {
            ListQuery query = randomQuery(rnd);
            List<ResourceKey> expected =
                    keys(StoreSupport.page(model, query, NOW, revision).items());
            List<ResourceKey> actual = keys(store.list(query).items());
            assertThat(actual).as("query %s", query.fingerprint()).isEqualTo(expected);
        }
        for (int target = 0; withReferrers && target < 8; target++) {
            String id = "t" + target;
            List<ResourceKey> expected = new ArrayList<>();
            for (Resource resource : model.values()) {
                if (StoreSupport.live(model, ResourceKey.of(resource), NOW) != null && holds(resource, id)) {
                    expected.add(ResourceKey.of(resource));
                }
            }
            List<ResourceKey> actual = keys(store.referrers("task", "blockedBy", id));
            assertThat(actual).as("referrers of %s", id).isEqualTo(expected);
        }
    }

    private static boolean holds(Resource resource, String id) {
        var blockers = resource.body().get("blockedBy");
        if (blockers == null) {
            return false;
        }
        for (var blocker : blockers) {
            if (blocker.stringValue().equals(id)) {
                return true;
            }
        }
        return false;
    }

    private static ListQuery randomQuery(Random rnd) {
        Set<String> plans = new TreeSet<>();
        for (int i = rnd.nextInt(3); i > 0; i--) {
            plans.add(pick(rnd, PLANS.toArray(String[]::new)));
        }
        return new ListQuery(
                "task",
                plans,
                rnd.nextBoolean(),
                LabelSelector.parse(pick(rnd, LABEL_QUERIES.toArray(String[]::new))),
                FieldSelector.parse(pick(rnd, FIELD_QUERIES.toArray(String[]::new))),
                List.of(),
                0,
                null);
    }

    private static List<ResourceKey> keys(Iterable<Resource> resources) {
        List<ResourceKey> keys = new ArrayList<>();
        resources.forEach(resource -> keys.add(ResourceKey.of(resource)));
        return keys;
    }

    private static String pick(Random rnd, String... values) {
        return values[rnd.nextInt(values.length)];
    }
}
