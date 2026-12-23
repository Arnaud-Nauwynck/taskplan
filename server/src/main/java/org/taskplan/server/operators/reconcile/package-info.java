/**
 * The reconciler framework of built-in and in-process operators (PRD-technical.md, Built-in operators): a rate-limited work
 * queue keyed by resource, a level-based {@link org.taskplan.server.operators.reconcile.Reconciler}, leader election through
 * a {@code lease} of type {@code operator}, and the {@link org.taskplan.server.operators.reconcile.Controller} that wires
 * informers to workers.
 */
package org.taskplan.server.operators.reconcile;
