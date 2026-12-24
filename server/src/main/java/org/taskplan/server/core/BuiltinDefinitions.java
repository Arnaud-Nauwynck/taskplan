package org.taskplan.server.core;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.taskplan.server.core.ApiExceptions.AlreadyExistsException;
import org.taskplan.server.core.ApiExceptions.NotFoundException;
import org.taskplan.server.core.ApiExceptions.VersionConflictException;

/**
 * Writes the definitions the server ships (types, roles, role bindings, admission hooks) at startup and upgrades them on a
 * later release (PRD-technical.md, Built-in definitions).
 *
 * <p>Each written resource carries the label {@link #REVISION_LABEL}. A stored definition is replaced only when nobody
 * edited it ({@code updatedBy} is still the server) and its revision is older than {@link #REVISION}; a resource without
 * the label has revision 0. An older replica therefore never downgrades what a newer one wrote.
 */
public final class BuiltinDefinitions {

    /**
     * Revision of the shipped definitions. Increase it with every change to a built-in type, role, role binding or
     * admission hook, or existing servers keep the old one; {@code BuiltinDefinitionsRevisionTest} enforces this.
     */
    public static final int REVISION = 2;

    /** Label holding the revision a built-in definition was written at. */
    public static final String REVISION_LABEL = "builtin-revision";

    /** Principal recorded on the resources the server writes itself. */
    public static final String SERVER = "system";

    private static final Logger LOG = LoggerFactory.getLogger(BuiltinDefinitions.class);

    private BuiltinDefinitions() {}

    /**
     * Creates {@code definition} when its key is absent, or upgrades the stored resource when it is unedited and older.
     *
     * @return true when the resource was created
     */
    public static boolean createOrUpgrade(ResourceStore store, Resource definition) {
        Resource stored = store.get(ResourceKey.of(definition)).orElse(null);
        if (stored == null) {
            try {
                store.create(stamped(definition, definition, definition.updatedTime()));
                return true;
            } catch (AlreadyExistsException e) {
                return false; // another replica created it
            }
        }
        if (revisionOf(stored) >= REVISION || stored.isDeleting()) {
            return false;
        }
        if (!SERVER.equals(stored.updatedBy())) {
            LOG.warn(
                    "built-in {} '{}' was edited by {}: revision {} of its definition is not applied",
                    stored.type(),
                    stored.id(),
                    stored.updatedBy(),
                    REVISION);
            return false;
        }
        try {
            store.update(stamped(definition, stored, definition.updatedTime()), stored.version());
            LOG.info("upgraded built-in {} '{}' to revision {}", stored.type(), stored.id(), REVISION);
        } catch (VersionConflictException | NotFoundException e) {
            LOG.info("built-in {} '{}' changed while upgrading it; left as it is", stored.type(), stored.id());
        }
        return false;
    }

    /** The definition with the revision label, keeping the envelope of {@code envelope} (the stored resource, if any). */
    private static Resource stamped(Resource definition, Resource envelope, Instant now) {
        Map<String, String> labels = new LinkedHashMap<>(definition.labels());
        labels.put(REVISION_LABEL, Integer.toString(REVISION));
        return new Resource(
                definition.type(),
                definition.plan(),
                definition.id(),
                envelope.version(),
                envelope.createdTime(),
                now,
                envelope.createdBy(),
                SERVER,
                labels,
                envelope.expireTime(),
                definition.body(),
                envelope.ownerReferences(),
                envelope.finalizers(),
                null);
    }

    private static int revisionOf(Resource resource) {
        try {
            return Integer.parseInt(resource.labels().getOrDefault(REVISION_LABEL, "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
