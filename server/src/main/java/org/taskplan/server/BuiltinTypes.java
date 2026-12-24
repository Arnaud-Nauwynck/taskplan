package org.taskplan.server;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.taskplan.server.core.Plans;
import org.taskplan.server.core.ResourceCodec;
import org.taskplan.server.core.TypeCatalog;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Built-in type definitions shipped on the classpath as {@code types/*.json} (PRD.md, Built-in type: type). Each file is
 * the body of a {@code type} resource in the root plan, with its id as the type name; the server marks them
 * {@code builtin}. {@link org.taskplan.server.core.BuiltinDefinitions} creates and upgrades them at startup.
 */
final class BuiltinTypes {

    /** Principal recorded on the resources the server writes itself. */
    static final String SYSTEM = "system";

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private BuiltinTypes() {}

    /** The {@code type} resources of the built-in definitions, in file-name order. */
    static List<org.taskplan.server.core.Resource> load(Clock clock) throws IOException {
        Resource[] files = new PathMatchingResourcePatternResolver().getResources("classpath*:types/*.json");
        Arrays.sort(files, Comparator.comparing(file -> String.valueOf(file.getFilename())));
        Instant now = clock.instant();
        java.util.ArrayList<org.taskplan.server.core.Resource> out = new java.util.ArrayList<>();
        for (Resource file : files) {
            ObjectNode node;
            try (var in = file.getInputStream()) {
                node = (ObjectNode) JSON.readTree(in.readAllBytes());
            }
            String name = node.get("id").stringValue();
            node.remove("id");
            node.put("builtin", true);
            ResourceCodec.Input input = ResourceCodec.parseInput(node);
            out.add(new org.taskplan.server.core.Resource(
                    TypeCatalog.DEFINITION_TYPE,
                    TypeCatalog.ROOT_PLAN,
                    name,
                    0,
                    now,
                    now,
                    SYSTEM,
                    SYSTEM,
                    input.labels() == null ? Map.of() : input.labels(),
                    input.expireTime(),
                    input.body()));
        }
        return out;
    }

    /** The root plan resource, created with the id {@link TypeCatalog#ROOT_PLAN}. */
    static org.taskplan.server.core.Resource rootPlan(Clock clock) {
        Instant now = clock.instant();
        return new org.taskplan.server.core.Resource(
                Plans.TYPE,
                TypeCatalog.ROOT_PLAN,
                TypeCatalog.ROOT_PLAN,
                0,
                now,
                now,
                SYSTEM,
                SYSTEM,
                Map.of(),
                null,
                JSON.createObjectNode());
    }
}
