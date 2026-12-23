package org.taskplan.cli.runner;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import tools.jackson.databind.JsonNode;

/**
 * Prepares the slot directories of a {@link Runner}: {@link WorkspaceProvisioner} does it with git, tests replace it.
 * Calls for different slots may run at the same time; calls for one slot do not.
 */
interface Provisioner extends AutoCloseable {

    /**
     * What a slot is provisioned from, taken from the pool template.
     *
     * @param submodules {@code "all"}, an array of submodule paths or names, or null for none
     */
    record Spec(
            String repository,
            String baseRef,
            JsonNode submodules,
            List<String> sparsePaths,
            List<String> setupCommands) {

        public Spec {
            Objects.requireNonNull(repository, "repository");
            Objects.requireNonNull(baseRef, "baseRef");
            sparsePaths = List.copyOf(sparsePaths);
            setupCommands = List.copyOf(setupCommands);
        }
    }

    /** A step failed. The message says which one and ends with the last lines of its output. */
    final class ProvisionException extends Exception {

        private static final long serialVersionUID = 1L;

        ProvisionException(String message) {
            super(message);
        }

        ProvisionException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Whether the slot was fully provisioned for this workspace with the same repository, sparse paths and submodules. A
     * change of anything else in the spec does not require a new checkout.
     */
    boolean isCurrent(int slot, String workspace, Spec spec);

    /**
     * Removes whatever the slot holds and provisions it anew.
     *
     * @throws InterruptedException when interrupted; the running command is then killed
     */
    void provision(int slot, String workspace, Spec spec) throws ProvisionException, InterruptedException;

    /** Releases the slot directories for other runners. */
    @Override
    default void close() throws IOException {}
}
