package org.taskplan.server.openapi;

import java.util.Map;
import java.util.TreeMap;
import org.taskplan.server.core.TypeCatalog;
import org.taskplan.server.core.TypeCatalog.TypeChange;
import org.taskplan.server.core.TypeDefinition;

/**
 * The current OpenAPI document: follows the type registry, and generates the document on the first read after a change.
 *
 * <p>The listener runs under the catalog's lock, so this class keeps its own copy of the types and never calls the catalog.
 */
public final class OpenApiDocuments {

    private final Map<String, TypeDefinition> types = new TreeMap<>();
    private String json; // null when a type changed since the last generation

    public OpenApiDocuments(TypeCatalog catalog) {
        catalog.addListener(this::typeChanged);
    }

    private synchronized void typeChanged(TypeChange change) {
        if (change.removed()) {
            types.remove(change.name());
        } else {
            types.put(change.name(), change.definition());
        }
        json = null;
    }

    /** The document as JSON. */
    public synchronized String json() {
        if (json == null) {
            json = OpenApiGenerator.generate(types.values()).toString();
        }
        return json;
    }
}
