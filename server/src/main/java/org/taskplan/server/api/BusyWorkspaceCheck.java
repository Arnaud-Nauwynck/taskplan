package org.taskplan.server.api;

import static org.taskplan.server.api.RequestBodies.textOf;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.taskplan.server.core.ApiExceptions.BusyException;
import org.taskplan.server.core.ListQuery;
import org.taskplan.server.core.Resource;
import org.taskplan.server.core.ResourceKey;
import org.taskplan.server.core.ResourceStore;
import org.taskplan.server.security.Authorizer;
import org.taskplan.server.security.Principal;
import org.taskplan.server.security.Principals;
import org.taskplan.server.security.Verb;

/** Refuses to delete a busy workspace (PRD.md, Garbage collection, Busy workspace). */
final class BusyWorkspaceCheck {

    private static final String WORKSPACE_TYPE = "workspace";
    private static final String TASKRUN_TYPE = "taskrun";
    private static final Set<String> UNFINISHED_PHASES = Set.of("pending", "running");

    private final ResourceStore store;
    private final Authorizer authorizer;
    private final Clock clock;

    BusyWorkspaceCheck(ResourceStore store, Authorizer authorizer, Clock clock) {
        this.store = store;
        this.authorizer = authorizer;
        this.clock = clock;
    }

    /**
     * {@code force} skips the check and needs the admin role, as a plan cascade does. A workspace already being deleted was
     * accepted before, so a repeated delete is not checked again. The system principals act for the server (cascade and
     * owner collection, pool scale down of a workspace whose runner still heartbeats) and are not refused.
     */
    void check(Resource workspace, boolean force) {
        if (force) {
            authorizer.checkAllTypes(Verb.DELETE);
            return;
        }
        boolean system = Principals.current()
                .map(principal -> principal.kind() == Principal.PrincipalKind.SYSTEM)
                .orElse(false);
        if (system || workspace.isDeleting()) {
            return;
        }
        String key = WORKSPACE_TYPE + "/" + workspace.plan() + "/" + workspace.id();
        Instant now = clock.instant();
        boolean leased = store.get(new ResourceKey(TaskShow.LEASE, workspace.plan(), workspace.id()))
                .filter(lease -> WORKSPACE_TYPE.equals(textOf(lease.body(), "resourceType")))
                .filter(lease -> !lease.isExpired(now))
                .isPresent();
        if (leased) {
            throw new BusyException(
                    "workspace '" + workspace.id() + "' holds an unexpired lease; delete with force=true to override",
                    key);
        }
        // runs of the workspace's plan and of its sub-plans, which see the workspace
        ListQuery runs = new ListQuery(TASKRUN_TYPE, Set.of(workspace.plan()), true, null, null, List.of(), 0, null);
        for (Resource run : store.list(runs).items()) {
            if (workspace.id().equals(textOf(run.body(), "workspace"))
                    && UNFINISHED_PHASES.contains(textOf(run.body(), "phase"))) {
                throw new BusyException(
                        "workspace '" + workspace.id() + "' has the unfinished taskrun '" + run.id()
                                + "'; delete with force=true to override",
                        key);
            }
        }
    }
}
