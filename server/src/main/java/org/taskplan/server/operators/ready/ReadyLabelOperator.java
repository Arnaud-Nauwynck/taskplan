package org.taskplan.server.operators.ready;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.taskplan.server.core.Resource;
import org.taskplan.server.operators.client.ApiClient;
import org.taskplan.server.operators.client.ApiClient.ListOptions;
import org.taskplan.server.operators.client.SharedInformer;
import org.taskplan.server.operators.client.SharedInformer.EventHandler;
import org.taskplan.server.operators.reconcile.Controller;
import org.taskplan.server.operators.reconcile.ControllerMetrics;
import org.taskplan.server.operators.reconcile.LeaderElection;

/**
 * The built-in ready-label operator (PRD.md, Ready; PRD-technical.md, Ready-label). Two informers, over every task and every
 * lease of every plan (each top-level plan is its own tree, so the root plan's subtree does not cover them), feed the
 * {@link DagIndex}; a {@link Controller} keyed by task id reconciles the label.
 *
 * <ul>
 *   <li>A task change reconciles the task and its dependants (the tasks that list it in {@code blockedBy}).
 *   <li>A lease change reconciles the task with the lease's id. The reaper's {@code DELETED} for an expired lease is such a
 *       change, so an expired claim makes its task ready again within one reaper period.
 * </ul>
 *
 * <p>The index is kept current whether or not this replica leads, so leadership changes need no rebuild. Only the leader runs
 * the reconcile workers (the controller replays every cached task when it takes over).
 */
public final class ReadyLabelOperator implements AutoCloseable {

    /** The operator name: its leader lease is {@code operator.ready}. */
    public static final String NAME = "ready";

    private static final int WORKERS = 4;
    private static final int PAGE_SIZE = 500;

    private final DagIndex index;
    private final SharedInformer<Resource> tasks;
    private final SharedInformer<Resource> leases;
    private final Controller<String> controller;

    /**
     * @param api the client, running as the ready operator's principal
     * @param index the shared index, fed by this operator
     * @param clock the time source
     * @param election the leader election, or {@code null} for a single replica that always leads
     */
    public ReadyLabelOperator(ApiClient api, DagIndex index, Clock clock, LeaderElection election) {
        this(api, index, clock, election, ControllerMetrics.NONE);
    }

    /**
     * @param metrics the controller's metrics hooks (queue depth, reconcile latency, leadership)
     * @see #ReadyLabelOperator(ApiClient, DagIndex, Clock, LeaderElection)
     */
    public ReadyLabelOperator(
            ApiClient api, DagIndex index, Clock clock, LeaderElection election, ControllerMetrics metrics) {
        this.index = index;
        SharedInformer.Settings settings = SharedInformer.Settings.defaults();
        // every plan: tasks and leases of all top-level plan trees and their sub-plans are indexed (a subtree view of
        // the
        // root plan would see the root's own sub-plans only)
        this.tasks = new SharedInformer<>(
                api, ListOptions.everyPlan(DagIndex.TASK_TYPE, PAGE_SIZE, null), resource -> resource, settings);
        this.leases = new SharedInformer<>(
                api, ListOptions.everyPlan(DagIndex.LEASE_TYPE, PAGE_SIZE, null), resource -> resource, settings);

        // The index handlers are registered before the controller's, so a reconcile sees the change it was queued for.
        tasks.addHandler(new EventHandler<Resource>() {
            @Override
            public void onAdd(Resource task) {
                index.putTask(task);
            }

            @Override
            public void onUpdate(Resource oldTask, Resource newTask) {
                index.putTask(newTask);
            }

            @Override
            public void onDelete(Resource lastTask) {
                index.removeTask(lastTask.id());
            }
        });
        leases.addHandler(new EventHandler<Resource>() {
            @Override
            public void onAdd(Resource lease) {
                index.putLease(lease);
            }

            @Override
            public void onUpdate(Resource oldLease, Resource newLease) {
                index.putLease(newLease);
            }

            @Override
            public void onDelete(Resource lastLease) {
                index.removeLease(lastLease);
            }
        });

        this.controller =
                new Controller<>(NAME, new ReadyLabelReconciler(api, index, clock), WORKERS, election, metrics);
        controller.watch(tasks, this::taskKeys);
        controller.watch(leases, this::leaseKeys);
    }

    /** The shared index this operator maintains. */
    public DagIndex index() {
        return index;
    }

    /**
     * The task informer, which feeds the index. Other operators on the same task tree add their handlers here, before
     * {@link #start}.
     */
    public SharedInformer<Resource> tasks() {
        return tasks;
    }

    /** Starts the controller and the informers. */
    public void start() {
        controller.start();
        tasks.start();
        leases.start();
    }

    /** Whether this replica currently runs the reconcile workers. */
    public boolean isLeading() {
        return controller.isLeading();
    }

    /** Stops the controller, then the informers. */
    @Override
    public void close() {
        controller.close();
        tasks.close();
        leases.close();
    }

    private Collection<String> taskKeys(Resource task) {
        List<String> keys = new ArrayList<>();
        keys.add(task.id());
        keys.addAll(index.dependants(task.id()));
        return keys;
    }

    private Collection<String> leaseKeys(Resource lease) {
        if (!DagIndex.TASK_TYPE.equals(DagIndex.text(lease.body().path("resourceType")))) {
            return List.of();
        }
        return List.of(lease.id());
    }
}
