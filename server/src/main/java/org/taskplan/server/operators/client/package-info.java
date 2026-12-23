/**
 * The API client operators program against (PRD-technical.md, Operators and runner): the same CRUD and watch contract as
 * REST, used in-process by built-in operators under a {@code system:<operator>} principal. {@link ApiClient} is the
 * contract; {@link SharedInformer} keeps a cache of a watched set in the list-then-watch shape of client-go.
 */
package org.taskplan.server.operators.client;
