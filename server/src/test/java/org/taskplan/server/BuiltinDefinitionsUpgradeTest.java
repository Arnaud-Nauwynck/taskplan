package org.taskplan.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.taskplan.server.admission.builtin.BuiltinAdmissionHooks;
import org.taskplan.server.core.BuiltinDefinitions;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.security.BuiltinRoles;
import org.taskplan.server.store.file.FileResourceStore;
import tools.jackson.databind.node.ObjectNode;

class BuiltinDefinitionsUpgradeTest {

    /** Digest of the definitions shipped at {@link BuiltinDefinitions#REVISION}. */
    private static final String SHIPPED_DIGEST = "ac58c871e1a46142c2648babe74b7fddea244786c3a0a16c685930cbc5ab4a19";

    private static final List<String> DEFINITION_TYPES = List.of("type", "role", "role-binding", "admission-hook");

    @TempDir
    Path dir;

    private FileResourceStore store;

    @BeforeEach
    void open() {
        store = new FileResourceStore(dir, Clock.systemUTC());
    }

    @AfterEach
    void close() {
        store.close();
    }

    @Test
    void aChangedDefinitionNeedsANewRevision() throws Exception {
        start();

        assertThat(digest())
                .as("a built-in definition changed: increase BuiltinDefinitions.REVISION, then update SHIPPED_DIGEST")
                .isEqualTo(SHIPPED_DIGEST);
    }

    @Test
    void anUneditedOlderDefinitionIsUpgraded() throws Exception {
        start();
        List<ResourceKey> keys = List.of(
                new ResourceKey("type", "root", "role"),
                new ResourceKey("role", "root", "agent"),
                new ResourceKey("admission-hook", "root", "close-reason"));
        for (ResourceKey key : keys) {
            Resource shipped = store.get(key).orElseThrow();
            age(shipped, "system", Map.of());

            start();

            Resource upgraded = store.get(key).orElseThrow();
            assertThat(upgraded.body()).isEqualTo(shipped.body());
            assertThat(upgraded.labels()).isEqualTo(shipped.labels());
            assertThat(upgraded.createdTime()).isEqualTo(shipped.createdTime());
        }
    }

    @Test
    void anEditedDefinitionIsKept() throws Exception {
        start();
        ResourceKey key = new ResourceKey("role", "root", "agent");
        Resource edited = age(store.get(key).orElseThrow(), "user:alice", Map.of());

        start();

        assertThat(store.get(key).orElseThrow()).isEqualTo(edited);
    }

    @Test
    void aNewerDefinitionIsNotDowngraded() throws Exception {
        start();
        ResourceKey key = new ResourceKey("role", "root", "agent");
        Resource newer = age(
                store.get(key).orElseThrow(),
                "system",
                Map.of(BuiltinDefinitions.REVISION_LABEL, Integer.toString(BuiltinDefinitions.REVISION + 1)));

        start();

        assertThat(store.get(key).orElseThrow()).isEqualTo(newer);
    }

    @Test
    void aDeletedBuiltinHookStaysDeletedAndADeletedRoleComesBack() throws Exception {
        start();
        ResourceKey hook = new ResourceKey("admission-hook", "root", "close-reason");
        ResourceKey role = new ResourceKey("role", "root", "viewer");
        store.delete(hook, null);
        store.delete(role, null);

        start();

        assertThat(store.get(hook)).isEmpty();
        assertThat(store.get(role)).isPresent();
    }

    /** What the server writes at startup. */
    private void start() throws IOException {
        for (Resource definition : BuiltinTypes.load(Clock.systemUTC())) {
            BuiltinDefinitions.createOrUpgrade(store, definition);
        }
        BuiltinRoles.seed(store, Clock.systemUTC());
        BuiltinAdmissionHooks.seed(store, Clock.systemUTC());
    }

    /** Makes the stored definition look like another release wrote it: an empty body and the given labels. */
    private Resource age(Resource current, String updatedBy, Map<String, String> revision) {
        Map<String, String> labels = new TreeMap<>(current.labels());
        labels.remove(BuiltinDefinitions.REVISION_LABEL);
        labels.putAll(revision);
        ObjectNode body = current.body();
        body.removeAll();
        return store.update(
                new Resource(
                        current.type(),
                        current.plan(),
                        current.id(),
                        current.version(),
                        current.createdTime(),
                        current.updatedTime(),
                        current.createdBy(),
                        updatedBy,
                        labels,
                        null,
                        body),
                current.version());
    }

    private String digest() throws NoSuchAlgorithmException {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        for (String type : DEFINITION_TYPES) {
            for (Resource resource : store.list(ListQuery.all(type)).items()) {
                String line = type + "/" + resource.id() + " " + resource.body() + "\n";
                sha.update(line.getBytes(StandardCharsets.UTF_8));
            }
        }
        return HexFormat.of().formatHex(sha.digest());
    }
}
