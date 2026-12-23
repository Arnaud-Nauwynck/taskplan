package org.taskplan.cli.runner;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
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
     * @param cachePaths ignored paths that {@link Provisioner#clean} keeps, as {@code git clean -e} patterns
     * @param pushRemote where {@link Provisioner#keep} pushes the branch of a task's work, or null to push nothing
     */
    record Spec(
            String repository,
            String baseRef,
            JsonNode submodules,
            List<String> sparsePaths,
            List<String> setupCommands,
            List<String> cachePaths,
            String pushRemote) {

        public Spec {
            Objects.requireNonNull(repository, "repository");
            Objects.requireNonNull(baseRef, "baseRef");
            sparsePaths = List.copyOf(sparsePaths);
            setupCommands = List.copyOf(setupCommands);
            cachePaths = List.copyOf(cachePaths);
        }

        /** A spec with nothing to keep across cleanings and no push remote. */
        Spec(
                String repository,
                String baseRef,
                JsonNode submodules,
                List<String> sparsePaths,
                List<String> setupCommands) {
            this(repository, baseRef, submodules, sparsePaths, setupCommands, List.of(), null);
        }
    }

    /**
     * The work that was saved from a slot.
     *
     * @param branch the branch pushed to {@link Spec#pushRemote}, or null when none was
     * @param diff a file outside the slot with what no pushed branch holds, or null; the caller may delete it once stored
     */
    record Work(String branch, Path diff) {}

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

    /**
     * Saves the changes of the slot against what it was last provisioned or cleaned at: commits, modified and new files,
     * submodules included; ignored files and {@link Spec#cachePaths} are not changes. They are pushed as {@code branch},
     * or as {@code fallbackBranch} when the remote refuses that one; what cannot be pushed is written to a diff file. The
     * slot is left as it is.
     *
     * @param branch the branch to push, or null when the work belongs to no task
     * @return empty when there is nothing to keep, also for a slot that was never fully provisioned
     * @throws ProvisionException when the changes cannot be read: the slot must then not be cleaned
     */
    default Optional<Work> keep(int slot, Spec spec, String branch, String fallbackBranch)
            throws ProvisionException, InterruptedException {
        return Optional.empty();
    }

    /**
     * Resets a provisioned slot to the current {@code baseRef} for its next task: tracked changes and untracked and
     * ignored files are removed, except {@link Spec#cachePaths}. Setup commands are not run again.
     *
     * @throws ProvisionException when the tree cannot be restored
     */
    default void clean(int slot, Spec spec) throws ProvisionException, InterruptedException {}

    /**
     * Removes the working directory of a slot, whose workspace is deleted. The caller keeps the work first.
     *
     * @throws ProvisionException when the directory cannot be removed
     */
    default void remove(int slot) throws ProvisionException, InterruptedException {}

    /**
     * Ends the processes that a previous runner left running in the slot, to be called before this one uses it. Does
     * nothing when another live runner has the slot.
     *
     * @return how many processes were found
     * @throws IllegalStateException when some cannot be killed: the slot must then not be used
     */
    default int killLeftovers(int slot) throws InterruptedException {
        return 0;
    }

    /** Releases the slot directories for other runners. */
    @Override
    default void close() throws IOException {}
}
