// Generated from api/openapi.json by `make codegen`. Do not edit.

import { HttpClient, HttpParams } from '@angular/common/http';
import { Injectable, InjectionToken, inject } from '@angular/core';
import { Observable } from 'rxjs';
import type {
  MergePatch,
  Plan,
  PlanCreate,
  ServerInfo,
  Task,
  TaskCreate,
  TaskList,
  TaskReplace,
  Type,
  TypeCreate,
  TypeList,
  TypeReplace,
} from './models';

/** Where the API is served; override it to talk to another origin. */
export const API_BASE = new InjectionToken<string>('API_BASE', {
  providedIn: 'root',
  factory: () => '/api/v1',
});

type Value = string | number | boolean | readonly string[] | undefined;

/** The set values, arrays comma-separated. */
function present(values: Record<string, Value>): [string, string][] {
  return Object.entries(values)
    .filter(([, value]) => value !== undefined)
    .map(([name, value]) => [name, String(value)]);
}

function queryParams(values: Record<string, Value>): HttpParams {
  return present(values).reduce((params, [name, value]) => params.set(name, value), new HttpParams());
}

function headerValues(values: Record<string, Value>): Record<string, string> {
  return Object.fromEntries(present(values));
}

function withQuery(url: string, values: Record<string, Value>): string {
  const query = new URLSearchParams(present(values)).toString();
  return query ? `${url}?${query}` : url;
}

/** One method per operation of the API, and a URL per watch. */
@Injectable({ providedIn: 'root' })
export class ApiService {
  private readonly http = inject(HttpClient);
  private readonly base = inject(API_BASE);

  /** Server facts. */
  serverInfo(): Observable<ServerInfo> {
    return this.http.request<ServerInfo>('GET', `${this.base}/info`);
  }

  /** This document, for the current types. */
  openapiDocument(): Observable<Record<string, unknown>> {
    return this.http.request<Record<string, unknown>>('GET', `${this.base}/openapi.json`);
  }

  /** Create a plan under an existing parent plan. */
  createPlan(body: PlanCreate): Observable<Plan> {
    return this.http.request<Plan>('POST', `${this.base}/plans`, { body });
  }

  /** Get a plan. */
  getPlan(plan: string): Observable<Plan> {
    return this.http.request<Plan>('GET', `${this.base}/plans/${encodeURIComponent(plan)}`);
  }

  /** Delete an empty plan; returns its last state. */
  deletePlan(plan: string, options: { cascade?: boolean } = {}): Observable<Plan> {
    return this.http.request<Plan>('DELETE', `${this.base}/plans/${encodeURIComponent(plan)}`, { params: queryParams({ cascade: options.cascade }) });
  }

  /** URL for an EventSource: watch several types across every plan. */
  watchTypesUrl(types: string[], options: { labelSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/watch`, { types: types, labelSelector: options.labelSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** List or watch the resources of type task. */
  listTasks(plan: string, options: { inherit?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<TaskList> {
    return this.http.request<TaskList>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/task`, { params: queryParams({ inherit: options.inherit, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type task. */
  listTasksWatchUrl(plan: string, options: { inherit?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/${encodeURIComponent(plan)}/task`, { watch: true, inherit: options.inherit, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a task. */
  createTask(plan: string, body: TaskCreate, options: { idempotencyKey?: string } = {}): Observable<Task> {
    return this.http.request<Task>('POST', `${this.base}/plans/${encodeURIComponent(plan)}/task`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a task of the plan or one of its ancestors. */
  getTask(plan: string, id: string): Observable<Task> {
    return this.http.request<Task>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/task/${encodeURIComponent(id)}`);
  }

  /** Replace a task. */
  replaceTask(plan: string, id: string, body: TaskReplace, options: { ifMatch?: string } = {}): Observable<Task> {
    return this.http.request<Task>('PUT', `${this.base}/plans/${encodeURIComponent(plan)}/task/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a task. */
  patchTask(plan: string, id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<Task> {
    return this.http.request<Task>('PATCH', `${this.base}/plans/${encodeURIComponent(plan)}/task/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a task; returns its last state. */
  deleteTask(plan: string, id: string, options: { ifMatch?: string } = {}): Observable<Task> {
    return this.http.request<Task>('DELETE', `${this.base}/plans/${encodeURIComponent(plan)}/task/${encodeURIComponent(id)}`, { headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type type. */
  listTypes(options: { inherit?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<TypeList> {
    return this.http.request<TypeList>('GET', `${this.base}/plans/root/type`, { params: queryParams({ inherit: options.inherit, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type type. */
  listTypesWatchUrl(options: { inherit?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/root/type`, { watch: true, inherit: options.inherit, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a type. */
  createType(body: TypeCreate, options: { idempotencyKey?: string } = {}): Observable<Type> {
    return this.http.request<Type>('POST', `${this.base}/plans/root/type`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a type of the plan or one of its ancestors. */
  getType(id: string): Observable<Type> {
    return this.http.request<Type>('GET', `${this.base}/plans/root/type/${encodeURIComponent(id)}`);
  }

  /** Replace a type. */
  replaceType(id: string, body: TypeReplace, options: { ifMatch?: string } = {}): Observable<Type> {
    return this.http.request<Type>('PUT', `${this.base}/plans/root/type/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a type. */
  patchType(id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<Type> {
    return this.http.request<Type>('PATCH', `${this.base}/plans/root/type/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a type; returns its last state. */
  deleteType(id: string, options: { ifMatch?: string } = {}): Observable<Type> {
    return this.http.request<Type>('DELETE', `${this.base}/plans/root/type/${encodeURIComponent(id)}`, { headers: headerValues({ "If-Match": options.ifMatch }) });
  }
}
