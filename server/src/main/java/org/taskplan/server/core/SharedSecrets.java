package org.taskplan.server.core;

import java.util.Optional;

/** Named server secrets that every instance on one database sees. The file backend has none: it uses local files. */
public interface SharedSecrets {

    /** The stored value, or empty. */
    Optional<String> get(String name);

    /** Stores the value unless the name has one already; returns the value that is stored, so racing instances agree. */
    String putIfAbsent(String name, String value);

    /** Stores the value, replacing any other. */
    void put(String name, String value);
}
