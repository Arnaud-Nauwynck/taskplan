package org.taskplan.server.operators.dag;

import java.time.Clock;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import org.taskplan.server.core.Resource;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.operators.client.SharedInformer;
import org.taskplan.server.operators.ready.DagIndex;
import org.taskplan.server.operators.reconcile.Controller;
import org.taskplan.server.operators.reconcile.ControllerMetrics;
import org.taskplan.server.operators.reconcile.LeaderElection;
import tools.jackson.databind.JsonNode;

/**
 * The built-in DAG validator operator (PRD.md, Built-in operators): labels tasks {@code dagError=dangling} or
 * {@code dagError=cycle}, the backstop of the synchronous {@code dag-cycle-check} hook (PRD.md, DAG integrity).
 *
 * <p>It runs on the task informer of the ready-label operator, which feeds the shared {@link DagIndex}, so the index already
 * holds a change when the validator reconciles it. A task change reconciles the task, its dependants and its children (the
 * tasks that reference it), and the old and new {@code blockedBy} and {@code parent} ids of the change.
 *
 * <p>The informer must not be started yet when this operator is constructed, since handlers are added before the start.
 */
public final class DagValidatorOperator implements AutoCloseable {

    /** The operator name: its leader lease is {@code operator.dag}. */
    public static final String NAME = "dag";

    private static final int WORKERS = 2;

    private final DagIndex index;
    private final Controller<String> controller;

    /**
     * @param api the client, running as the {@code system:dag} principal
     * @param index the shared index, fed by the ready-label operator
     * @param tasks the task informer of the ready-label operator, not yet started
     * @param clock the time source
     * @param election the leader election, or {@code null} for a single replica that always leads
     */
    public DagValidatorOperator(
            ApiClient api, DagIndex index, SharedInformer<Resource> tasks, Clock clock, LeaderElection election) {
        this(api, index, tasks, clock, election, ControllerMetrics.NONE);
    }

    /**
     * @param metrics the controller's metrics hooks (queue depth, reconcile latency, leadership)
     * @see #DagValidatorOperator(ApiClient, DagIndex, SharedInformer, Clock, LeaderElection)
     */
    public DagValidatorOperator(
            ApiClient api,
            DagIndex index,
            SharedInformer<Resource> tasks,
            Clock clock,
            LeaderElection election,
            ControllerMetrics metrics) {
        this.index = index;
        this.controller = new Controller<>(
                NAME, new DagValidatorReconciler(api, index, this::enqueue), WORKERS, election, metrics);
        controller.watch(tasks, this::taskKeys);
    }

    /** Starts the controller. The task informer is started by the ready-label operator. */
    public void start() {
        controller.start();
    }

    /** Whether this replica currently runs the reconcile workers. */
    public boolean isLeading() {
        return controller.isLeading();
    }

    /** Stops the controller. */
    @Override
    public void close() {
        controller.close();
    }

    /** Re-queues a task for the reconciler, for the other members of a cycle it found. */
    private void enqueue(String taskId) {
        controller.enqueue(taskId);
    }

    /**
     * The keys a change of {@code task} reconciles: the task, the tasks that reference it, and the ids it references now or
     * referenced before (the change is called with the old and with the new object).
     */
    private Collection<String> taskKeys(Resource task) {
        Set<String> keys = new LinkedHashSet<>();
        keys.add(task.id());
        keys.addAll(index.dependants(task.id()));
        keys.addAll(index.children(task.id()));
        JsonNode body = task.body();
        for (JsonNode blocker : body.path("blockedBy")) {
            if (blocker.isString()) {
                keys.add(blocker.stringValue());
            }
        }
        JsonNode parent = body.path("parent");
        if (parent.isString()) {
            keys.add(parent.stringValue());
        }
        return keys;
    }
}
