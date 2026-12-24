// Generated from api/openapi.json by `make codegen`. Do not edit.

import { HttpClient, HttpParams } from '@angular/common/http';
import { Injectable, InjectionToken, inject } from '@angular/core';
import { Observable } from 'rxjs';
import type {
  AdmissionHook,
  AdmissionHookCreate,
  AdmissionHookList,
  AdmissionHookReplace,
  ApiKey,
  ApiKeyCreate,
  ApiKeyList,
  ApiKeyReplace,
  Artifact,
  ArtifactCreate,
  ArtifactList,
  ArtifactReplace,
  Comment,
  CommentCreate,
  CommentList,
  CommentReplace,
  Lease,
  LeaseCreate,
  LeaseList,
  LeaseReplace,
  MergePatch,
  OidcClient,
  Plan,
  PlanCreate,
  PlanReplace,
  ResourceList,
  Role,
  RoleBinding,
  RoleBindingCreate,
  RoleBindingList,
  RoleBindingReplace,
  RoleCreate,
  RoleList,
  RoleReplace,
  ServerInfo,
  ServiceAccount,
  ServiceAccountCreate,
  ServiceAccountList,
  ServiceAccountReplace,
  Task,
  TaskCreate,
  TaskList,
  TaskReplace,
  Taskrun,
  TaskrunCreate,
  TaskrunList,
  TaskrunReplace,
  Type,
  TypeCreate,
  TypeList,
  TypeReplace,
  View,
  ViewCreate,
  ViewList,
  ViewReplace,
  WebhookSubscription,
  WebhookSubscriptionCreate,
  WebhookSubscriptionList,
  WebhookSubscriptionReplace,
  Workspace,
  WorkspaceCreate,
  WorkspaceList,
  WorkspacePool,
  WorkspacePoolCreate,
  WorkspacePoolList,
  WorkspacePoolReplace,
  WorkspaceReplace,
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

  /** The principal of this request and the rules in effect for it. */
  whoami(): Observable<Record<string, unknown>> {
    return this.http.request<Record<string, unknown>>('GET', `${this.base}/whoami`);
  }

  /** The OpenID Connect client settings the UI logs in with; public, no token needed. */
  oidcClient(): Observable<OidcClient> {
    return this.http.request<OidcClient>('GET', `${this.base}/oidc`);
  }

  /** This document, for the current types. */
  openapiDocument(): Observable<Record<string, unknown>> {
    return this.http.request<Record<string, unknown>>('GET', `${this.base}/openapi.json`);
  }

  /** List the plans, ordered by id. */
  listPlans(options: { limit?: number; continue?: string } = {}): Observable<Record<string, unknown>> {
    return this.http.request<Record<string, unknown>>('GET', `${this.base}/plans`, { params: queryParams({ limit: options.limit, continue: options.continue }) });
  }

  /** Create a plan under an existing parent plan. */
  createPlan(body: PlanCreate, options: { dryRun?: boolean; idempotencyKey?: string } = {}): Observable<Plan> {
    return this.http.request<Plan>('POST', `${this.base}/plans`, { body, params: queryParams({ dryRun: options.dryRun }), headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a plan. */
  getPlan(plan: string): Observable<Plan> {
    return this.http.request<Plan>('GET', `${this.base}/plans/${encodeURIComponent(plan)}`);
  }

  /** Replace a plan. */
  replacePlan(plan: string, body: PlanReplace, options: { dryRun?: boolean; ifMatch?: string } = {}): Observable<Plan> {
    return this.http.request<Plan>('PUT', `${this.base}/plans/${encodeURIComponent(plan)}`, { body, params: queryParams({ dryRun: options.dryRun }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a plan. */
  patchPlan(plan: string, body: MergePatch, options: { dryRun?: boolean; ifMatch?: string } = {}): Observable<Plan> {
    return this.http.request<Plan>('PATCH', `${this.base}/plans/${encodeURIComponent(plan)}`, { body, params: queryParams({ dryRun: options.dryRun }), headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a plan; returns its last state. */
  deletePlan(plan: string, options: { cascade?: boolean; dryRun?: boolean; ifMatch?: string } = {}): Observable<Plan> {
    return this.http.request<Plan>('DELETE', `${this.base}/plans/${encodeURIComponent(plan)}`, { params: queryParams({ cascade: options.cascade, dryRun: options.dryRun }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Outputs of the preceding tasks of a task: its blockedBy predecessors, and optionally its parents. */
  getTaskContext(plan: string, id: string, options: { depth?: string; parents?: boolean; status?: string; maxChars?: number } = {}): Observable<Record<string, unknown>> {
    return this.http.request<Record<string, unknown>>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/task/${encodeURIComponent(id)}/context`, { params: queryParams({ depth: options.depth, parents: options.parents, status: options.status, maxChars: options.maxChars }) });
  }

  /** Nodes and edges of a plan subtree, or of the neighbourhood of one task (DAG view). */
  getGraph(plan: string, options: { root?: string; depth?: string; direction?: "up" | "down" | "both"; include?: "closed" } = {}): Observable<Record<string, unknown>> {
    return this.http.request<Record<string, unknown>>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/graph`, { params: queryParams({ root: options.root, depth: options.depth, direction: options.direction, include: options.include }) });
  }

  /** Activity history: the audit log of writes, oldest first. */
  listAudit(options: { type?: string; plan?: string; id?: string; actor?: string; since?: string; limit?: number; continue?: string } = {}): Observable<Record<string, unknown>> {
    return this.http.request<Record<string, unknown>>('GET', `${this.base}/audit`, { params: queryParams({ type: options.type, plan: options.plan, id: options.id, actor: options.actor, since: options.since, limit: options.limit, continue: options.continue }) });
  }

  /** Force a store snapshot; answers the revision it covers (admin only). */
  adminSnapshot(): Observable<Record<string, unknown>> {
    return this.http.request<Record<string, unknown>>('POST', `${this.base}/admin/snapshot`);
  }

  /** Start the upload of artifact content over the inline cap; answers {contentRef, size}. */
  startArtifactUpload(plan: string, body: string): Observable<Record<string, unknown>> {
    return this.http.request<Record<string, unknown>>('POST', `${this.base}/plans/${encodeURIComponent(plan)}/artifact/uploads`, { body, headers: headerValues({ 'Content-Type': 'application/octet-stream' }) });
  }

  /** Append to an upload that no artifact names yet; answers {contentRef, size}. */
  appendArtifactUpload(plan: string, ref: string, body: string, options: { offset?: number } = {}): Observable<Record<string, unknown>> {
    return this.http.request<Record<string, unknown>>('PUT', `${this.base}/plans/${encodeURIComponent(plan)}/artifact/uploads/${encodeURIComponent(ref)}`, { body, params: queryParams({ offset: options.offset }), headers: headerValues({ 'Content-Type': 'application/octet-stream' }) });
  }

  /** Ask for a scoped token carrying at most the caller's own rules and expiry. */
  issueToken(body: Record<string, unknown>): Observable<Record<string, unknown>> {
    return this.http.request<Record<string, unknown>>('POST', `${this.base}/tokens`, { body });
  }

  /** The public keys the tokens are signed with; public, no token needed. */
  jwksDocument(): Observable<Record<string, unknown>> {
    return this.http.request<Record<string, unknown>>('GET', `${this.base}/jwks.json`);
  }

  /** List the resources of one type across every plan. */
  listEveryPlan(type: string, options: { labelSelector?: string; fieldSelector?: string; limit?: number; continue?: string } = {}): Observable<ResourceList> {
    return this.http.request<ResourceList>('GET', `${this.base}/resources/${encodeURIComponent(type)}`, { params: queryParams({ labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: watch several types across every plan. */
  watchTypesUrl(types: string[], options: { labelSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/watch`, { types: types, labelSelector: options.labelSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** List or watch the resources of type admission-hook. */
  listAdmissionHooks(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<AdmissionHookList> {
    return this.http.request<AdmissionHookList>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/admission-hook`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type admission-hook. */
  listAdmissionHooksWatchUrl(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/${encodeURIComponent(plan)}/admission-hook`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a admission-hook. */
  createAdmissionHook(plan: string, body: AdmissionHookCreate, options: { idempotencyKey?: string } = {}): Observable<AdmissionHook> {
    return this.http.request<AdmissionHook>('POST', `${this.base}/plans/${encodeURIComponent(plan)}/admission-hook`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a admission-hook of the plan or one of its ancestors. */
  getAdmissionHook(plan: string, id: string): Observable<AdmissionHook> {
    return this.http.request<AdmissionHook>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/admission-hook/${encodeURIComponent(id)}`);
  }

  /** Replace a admission-hook. */
  replaceAdmissionHook(plan: string, id: string, body: AdmissionHookReplace, options: { ifMatch?: string } = {}): Observable<AdmissionHook> {
    return this.http.request<AdmissionHook>('PUT', `${this.base}/plans/${encodeURIComponent(plan)}/admission-hook/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a admission-hook. */
  patchAdmissionHook(plan: string, id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<AdmissionHook> {
    return this.http.request<AdmissionHook>('PATCH', `${this.base}/plans/${encodeURIComponent(plan)}/admission-hook/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a admission-hook; returns its last state. */
  deleteAdmissionHook(plan: string, id: string, options: { propagation?: "background" | "orphan"; ifMatch?: string } = {}): Observable<AdmissionHook> {
    return this.http.request<AdmissionHook>('DELETE', `${this.base}/plans/${encodeURIComponent(plan)}/admission-hook/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type api-key. */
  listApiKeys(options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<ApiKeyList> {
    return this.http.request<ApiKeyList>('GET', `${this.base}/plans/root/api-key`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type api-key. */
  listApiKeysWatchUrl(options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/root/api-key`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a api-key. */
  createApiKey(body: ApiKeyCreate, options: { idempotencyKey?: string } = {}): Observable<ApiKey> {
    return this.http.request<ApiKey>('POST', `${this.base}/plans/root/api-key`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a api-key of the plan or one of its ancestors. */
  getApiKey(id: string): Observable<ApiKey> {
    return this.http.request<ApiKey>('GET', `${this.base}/plans/root/api-key/${encodeURIComponent(id)}`);
  }

  /** Replace a api-key. */
  replaceApiKey(id: string, body: ApiKeyReplace, options: { ifMatch?: string } = {}): Observable<ApiKey> {
    return this.http.request<ApiKey>('PUT', `${this.base}/plans/root/api-key/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a api-key. */
  patchApiKey(id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<ApiKey> {
    return this.http.request<ApiKey>('PATCH', `${this.base}/plans/root/api-key/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a api-key; returns its last state. */
  deleteApiKey(id: string, options: { propagation?: "background" | "orphan"; ifMatch?: string } = {}): Observable<ApiKey> {
    return this.http.request<ApiKey>('DELETE', `${this.base}/plans/root/api-key/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type artifact. */
  listArtifacts(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<ArtifactList> {
    return this.http.request<ArtifactList>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/artifact`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type artifact. */
  listArtifactsWatchUrl(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/${encodeURIComponent(plan)}/artifact`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a artifact. */
  createArtifact(plan: string, body: ArtifactCreate, options: { idempotencyKey?: string } = {}): Observable<Artifact> {
    return this.http.request<Artifact>('POST', `${this.base}/plans/${encodeURIComponent(plan)}/artifact`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a artifact of the plan or one of its ancestors. */
  getArtifact(plan: string, id: string): Observable<Artifact> {
    return this.http.request<Artifact>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/artifact/${encodeURIComponent(id)}`);
  }

  /** Replace a artifact. */
  replaceArtifact(plan: string, id: string, body: ArtifactReplace, options: { ifMatch?: string } = {}): Observable<Artifact> {
    return this.http.request<Artifact>('PUT', `${this.base}/plans/${encodeURIComponent(plan)}/artifact/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a artifact. */
  patchArtifact(plan: string, id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<Artifact> {
    return this.http.request<Artifact>('PATCH', `${this.base}/plans/${encodeURIComponent(plan)}/artifact/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a artifact; returns its last state. */
  deleteArtifact(plan: string, id: string, options: { propagation?: "background" | "orphan"; ifMatch?: string } = {}): Observable<Artifact> {
    return this.http.request<Artifact>('DELETE', `${this.base}/plans/${encodeURIComponent(plan)}/artifact/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type comment. */
  listComments(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; q?: string; limit?: number; continue?: string } = {}): Observable<CommentList> {
    return this.http.request<CommentList>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/comment`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, q: options.q, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type comment. */
  listCommentsWatchUrl(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; q?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/${encodeURIComponent(plan)}/comment`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, q: options.q, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a comment. */
  createComment(plan: string, body: CommentCreate, options: { idempotencyKey?: string } = {}): Observable<Comment> {
    return this.http.request<Comment>('POST', `${this.base}/plans/${encodeURIComponent(plan)}/comment`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a comment of the plan or one of its ancestors. */
  getComment(plan: string, id: string): Observable<Comment> {
    return this.http.request<Comment>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/comment/${encodeURIComponent(id)}`);
  }

  /** Replace a comment. */
  replaceComment(plan: string, id: string, body: CommentReplace, options: { ifMatch?: string } = {}): Observable<Comment> {
    return this.http.request<Comment>('PUT', `${this.base}/plans/${encodeURIComponent(plan)}/comment/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a comment. */
  patchComment(plan: string, id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<Comment> {
    return this.http.request<Comment>('PATCH', `${this.base}/plans/${encodeURIComponent(plan)}/comment/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a comment; returns its last state. */
  deleteComment(plan: string, id: string, options: { propagation?: "background" | "orphan"; ifMatch?: string } = {}): Observable<Comment> {
    return this.http.request<Comment>('DELETE', `${this.base}/plans/${encodeURIComponent(plan)}/comment/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type lease. */
  listLeases(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<LeaseList> {
    return this.http.request<LeaseList>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/lease`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type lease. */
  listLeasesWatchUrl(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/${encodeURIComponent(plan)}/lease`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a lease. */
  createLease(plan: string, body: LeaseCreate, options: { idempotencyKey?: string } = {}): Observable<Lease> {
    return this.http.request<Lease>('POST', `${this.base}/plans/${encodeURIComponent(plan)}/lease`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a lease of the plan or one of its ancestors. */
  getLease(plan: string, id: string): Observable<Lease> {
    return this.http.request<Lease>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/lease/${encodeURIComponent(id)}`);
  }

  /** Replace a lease. */
  replaceLease(plan: string, id: string, body: LeaseReplace, options: { ifMatch?: string } = {}): Observable<Lease> {
    return this.http.request<Lease>('PUT', `${this.base}/plans/${encodeURIComponent(plan)}/lease/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a lease. */
  patchLease(plan: string, id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<Lease> {
    return this.http.request<Lease>('PATCH', `${this.base}/plans/${encodeURIComponent(plan)}/lease/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a lease; returns its last state. */
  deleteLease(plan: string, id: string, options: { propagation?: "background" | "orphan"; ifMatch?: string } = {}): Observable<Lease> {
    return this.http.request<Lease>('DELETE', `${this.base}/plans/${encodeURIComponent(plan)}/lease/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type role. */
  listRoles(options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<RoleList> {
    return this.http.request<RoleList>('GET', `${this.base}/plans/root/role`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type role. */
  listRolesWatchUrl(options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/root/role`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a role. */
  createRole(body: RoleCreate, options: { idempotencyKey?: string } = {}): Observable<Role> {
    return this.http.request<Role>('POST', `${this.base}/plans/root/role`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a role of the plan or one of its ancestors. */
  getRole(id: string): Observable<Role> {
    return this.http.request<Role>('GET', `${this.base}/plans/root/role/${encodeURIComponent(id)}`);
  }

  /** Replace a role. */
  replaceRole(id: string, body: RoleReplace, options: { ifMatch?: string } = {}): Observable<Role> {
    return this.http.request<Role>('PUT', `${this.base}/plans/root/role/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a role. */
  patchRole(id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<Role> {
    return this.http.request<Role>('PATCH', `${this.base}/plans/root/role/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a role; returns its last state. */
  deleteRole(id: string, options: { propagation?: "background" | "orphan"; ifMatch?: string } = {}): Observable<Role> {
    return this.http.request<Role>('DELETE', `${this.base}/plans/root/role/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type role-binding. */
  listRoleBindings(options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<RoleBindingList> {
    return this.http.request<RoleBindingList>('GET', `${this.base}/plans/root/role-binding`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type role-binding. */
  listRoleBindingsWatchUrl(options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/root/role-binding`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a role-binding. */
  createRoleBinding(body: RoleBindingCreate, options: { idempotencyKey?: string } = {}): Observable<RoleBinding> {
    return this.http.request<RoleBinding>('POST', `${this.base}/plans/root/role-binding`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a role-binding of the plan or one of its ancestors. */
  getRoleBinding(id: string): Observable<RoleBinding> {
    return this.http.request<RoleBinding>('GET', `${this.base}/plans/root/role-binding/${encodeURIComponent(id)}`);
  }

  /** Replace a role-binding. */
  replaceRoleBinding(id: string, body: RoleBindingReplace, options: { ifMatch?: string } = {}): Observable<RoleBinding> {
    return this.http.request<RoleBinding>('PUT', `${this.base}/plans/root/role-binding/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a role-binding. */
  patchRoleBinding(id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<RoleBinding> {
    return this.http.request<RoleBinding>('PATCH', `${this.base}/plans/root/role-binding/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a role-binding; returns its last state. */
  deleteRoleBinding(id: string, options: { propagation?: "background" | "orphan"; ifMatch?: string } = {}): Observable<RoleBinding> {
    return this.http.request<RoleBinding>('DELETE', `${this.base}/plans/root/role-binding/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type service-account. */
  listServiceAccounts(options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<ServiceAccountList> {
    return this.http.request<ServiceAccountList>('GET', `${this.base}/plans/root/service-account`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type service-account. */
  listServiceAccountsWatchUrl(options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/root/service-account`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a service-account. */
  createServiceAccount(body: ServiceAccountCreate, options: { idempotencyKey?: string } = {}): Observable<ServiceAccount> {
    return this.http.request<ServiceAccount>('POST', `${this.base}/plans/root/service-account`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a service-account of the plan or one of its ancestors. */
  getServiceAccount(id: string): Observable<ServiceAccount> {
    return this.http.request<ServiceAccount>('GET', `${this.base}/plans/root/service-account/${encodeURIComponent(id)}`);
  }

  /** Replace a service-account. */
  replaceServiceAccount(id: string, body: ServiceAccountReplace, options: { ifMatch?: string } = {}): Observable<ServiceAccount> {
    return this.http.request<ServiceAccount>('PUT', `${this.base}/plans/root/service-account/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a service-account. */
  patchServiceAccount(id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<ServiceAccount> {
    return this.http.request<ServiceAccount>('PATCH', `${this.base}/plans/root/service-account/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a service-account; returns its last state. */
  deleteServiceAccount(id: string, options: { propagation?: "background" | "orphan"; ifMatch?: string } = {}): Observable<ServiceAccount> {
    return this.http.request<ServiceAccount>('DELETE', `${this.base}/plans/root/service-account/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type task. */
  listTasks(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; q?: string; limit?: number; continue?: string } = {}): Observable<TaskList> {
    return this.http.request<TaskList>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/task`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, q: options.q, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type task. */
  listTasksWatchUrl(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; q?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/${encodeURIComponent(plan)}/task`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, q: options.q, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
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
  deleteTask(plan: string, id: string, options: { propagation?: "background" | "orphan"; ifMatch?: string } = {}): Observable<Task> {
    return this.http.request<Task>('DELETE', `${this.base}/plans/${encodeURIComponent(plan)}/task/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type taskrun. */
  listTaskruns(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<TaskrunList> {
    return this.http.request<TaskrunList>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/taskrun`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type taskrun. */
  listTaskrunsWatchUrl(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/${encodeURIComponent(plan)}/taskrun`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a taskrun. */
  createTaskrun(plan: string, body: TaskrunCreate, options: { idempotencyKey?: string } = {}): Observable<Taskrun> {
    return this.http.request<Taskrun>('POST', `${this.base}/plans/${encodeURIComponent(plan)}/taskrun`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a taskrun of the plan or one of its ancestors. */
  getTaskrun(plan: string, id: string): Observable<Taskrun> {
    return this.http.request<Taskrun>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/taskrun/${encodeURIComponent(id)}`);
  }

  /** Replace a taskrun. */
  replaceTaskrun(plan: string, id: string, body: TaskrunReplace, options: { ifMatch?: string } = {}): Observable<Taskrun> {
    return this.http.request<Taskrun>('PUT', `${this.base}/plans/${encodeURIComponent(plan)}/taskrun/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a taskrun. */
  patchTaskrun(plan: string, id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<Taskrun> {
    return this.http.request<Taskrun>('PATCH', `${this.base}/plans/${encodeURIComponent(plan)}/taskrun/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a taskrun; returns its last state. */
  deleteTaskrun(plan: string, id: string, options: { propagation?: "background" | "orphan"; ifMatch?: string } = {}): Observable<Taskrun> {
    return this.http.request<Taskrun>('DELETE', `${this.base}/plans/${encodeURIComponent(plan)}/taskrun/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type type. */
  listTypes(options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<TypeList> {
    return this.http.request<TypeList>('GET', `${this.base}/plans/root/type`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type type. */
  listTypesWatchUrl(options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/root/type`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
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
  deleteType(id: string, options: { propagation?: "background" | "orphan"; ifMatch?: string } = {}): Observable<Type> {
    return this.http.request<Type>('DELETE', `${this.base}/plans/root/type/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type view. */
  listViews(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<ViewList> {
    return this.http.request<ViewList>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/view`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type view. */
  listViewsWatchUrl(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/${encodeURIComponent(plan)}/view`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a view. */
  createView(plan: string, body: ViewCreate, options: { idempotencyKey?: string } = {}): Observable<View> {
    return this.http.request<View>('POST', `${this.base}/plans/${encodeURIComponent(plan)}/view`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a view of the plan or one of its ancestors. */
  getView(plan: string, id: string): Observable<View> {
    return this.http.request<View>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/view/${encodeURIComponent(id)}`);
  }

  /** Replace a view. */
  replaceView(plan: string, id: string, body: ViewReplace, options: { ifMatch?: string } = {}): Observable<View> {
    return this.http.request<View>('PUT', `${this.base}/plans/${encodeURIComponent(plan)}/view/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a view. */
  patchView(plan: string, id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<View> {
    return this.http.request<View>('PATCH', `${this.base}/plans/${encodeURIComponent(plan)}/view/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a view; returns its last state. */
  deleteView(plan: string, id: string, options: { propagation?: "background" | "orphan"; ifMatch?: string } = {}): Observable<View> {
    return this.http.request<View>('DELETE', `${this.base}/plans/${encodeURIComponent(plan)}/view/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type webhook-subscription. */
  listWebhookSubscriptions(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<WebhookSubscriptionList> {
    return this.http.request<WebhookSubscriptionList>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/webhook-subscription`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type webhook-subscription. */
  listWebhookSubscriptionsWatchUrl(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/${encodeURIComponent(plan)}/webhook-subscription`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a webhook-subscription. */
  createWebhookSubscription(plan: string, body: WebhookSubscriptionCreate, options: { idempotencyKey?: string } = {}): Observable<WebhookSubscription> {
    return this.http.request<WebhookSubscription>('POST', `${this.base}/plans/${encodeURIComponent(plan)}/webhook-subscription`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a webhook-subscription of the plan or one of its ancestors. */
  getWebhookSubscription(plan: string, id: string): Observable<WebhookSubscription> {
    return this.http.request<WebhookSubscription>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/webhook-subscription/${encodeURIComponent(id)}`);
  }

  /** Replace a webhook-subscription. */
  replaceWebhookSubscription(plan: string, id: string, body: WebhookSubscriptionReplace, options: { ifMatch?: string } = {}): Observable<WebhookSubscription> {
    return this.http.request<WebhookSubscription>('PUT', `${this.base}/plans/${encodeURIComponent(plan)}/webhook-subscription/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a webhook-subscription. */
  patchWebhookSubscription(plan: string, id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<WebhookSubscription> {
    return this.http.request<WebhookSubscription>('PATCH', `${this.base}/plans/${encodeURIComponent(plan)}/webhook-subscription/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a webhook-subscription; returns its last state. */
  deleteWebhookSubscription(plan: string, id: string, options: { propagation?: "background" | "orphan"; ifMatch?: string } = {}): Observable<WebhookSubscription> {
    return this.http.request<WebhookSubscription>('DELETE', `${this.base}/plans/${encodeURIComponent(plan)}/webhook-subscription/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type workspace. */
  listWorkspaces(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<WorkspaceList> {
    return this.http.request<WorkspaceList>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/workspace`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type workspace. */
  listWorkspacesWatchUrl(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/${encodeURIComponent(plan)}/workspace`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a workspace. */
  createWorkspace(plan: string, body: WorkspaceCreate, options: { idempotencyKey?: string } = {}): Observable<Workspace> {
    return this.http.request<Workspace>('POST', `${this.base}/plans/${encodeURIComponent(plan)}/workspace`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a workspace of the plan or one of its ancestors. */
  getWorkspace(plan: string, id: string): Observable<Workspace> {
    return this.http.request<Workspace>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/workspace/${encodeURIComponent(id)}`);
  }

  /** Replace a workspace. */
  replaceWorkspace(plan: string, id: string, body: WorkspaceReplace, options: { ifMatch?: string } = {}): Observable<Workspace> {
    return this.http.request<Workspace>('PUT', `${this.base}/plans/${encodeURIComponent(plan)}/workspace/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a workspace. */
  patchWorkspace(plan: string, id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<Workspace> {
    return this.http.request<Workspace>('PATCH', `${this.base}/plans/${encodeURIComponent(plan)}/workspace/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a workspace; returns its last state. */
  deleteWorkspace(plan: string, id: string, options: { propagation?: "background" | "orphan"; force?: boolean; ifMatch?: string } = {}): Observable<Workspace> {
    return this.http.request<Workspace>('DELETE', `${this.base}/plans/${encodeURIComponent(plan)}/workspace/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation, force: options.force }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** List or watch the resources of type workspace-pool. */
  listWorkspacePools(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sort?: string; limit?: number; continue?: string } = {}): Observable<WorkspacePoolList> {
    return this.http.request<WorkspacePoolList>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/workspace-pool`, { params: queryParams({ inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sort: options.sort, limit: options.limit, continue: options.continue }) });
  }

  /** URL for an EventSource: list or watch the resources of type workspace-pool. */
  listWorkspacePoolsWatchUrl(plan: string, options: { inherit?: boolean; subtree?: boolean; labelSelector?: string; fieldSelector?: string; sinceVersion?: number; timeoutSeconds?: number } = {}): string {
    return withQuery(`${this.base}/plans/${encodeURIComponent(plan)}/workspace-pool`, { watch: true, inherit: options.inherit, subtree: options.subtree, labelSelector: options.labelSelector, fieldSelector: options.fieldSelector, sinceVersion: options.sinceVersion, timeoutSeconds: options.timeoutSeconds });
  }

  /** Create a workspace-pool. */
  createWorkspacePool(plan: string, body: WorkspacePoolCreate, options: { idempotencyKey?: string } = {}): Observable<WorkspacePool> {
    return this.http.request<WorkspacePool>('POST', `${this.base}/plans/${encodeURIComponent(plan)}/workspace-pool`, { body, headers: headerValues({ "Idempotency-Key": options.idempotencyKey }) });
  }

  /** Get a workspace-pool of the plan or one of its ancestors. */
  getWorkspacePool(plan: string, id: string): Observable<WorkspacePool> {
    return this.http.request<WorkspacePool>('GET', `${this.base}/plans/${encodeURIComponent(plan)}/workspace-pool/${encodeURIComponent(id)}`);
  }

  /** Replace a workspace-pool. */
  replaceWorkspacePool(plan: string, id: string, body: WorkspacePoolReplace, options: { ifMatch?: string } = {}): Observable<WorkspacePool> {
    return this.http.request<WorkspacePool>('PUT', `${this.base}/plans/${encodeURIComponent(plan)}/workspace-pool/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch }) });
  }

  /** Change some fields of a workspace-pool. */
  patchWorkspacePool(plan: string, id: string, body: MergePatch, options: { ifMatch?: string } = {}): Observable<WorkspacePool> {
    return this.http.request<WorkspacePool>('PATCH', `${this.base}/plans/${encodeURIComponent(plan)}/workspace-pool/${encodeURIComponent(id)}`, { body, headers: headerValues({ "If-Match": options.ifMatch, 'Content-Type': 'application/merge-patch+json' }) });
  }

  /** Delete a workspace-pool; returns its last state. */
  deleteWorkspacePool(plan: string, id: string, options: { propagation?: "background" | "orphan"; ifMatch?: string } = {}): Observable<WorkspacePool> {
    return this.http.request<WorkspacePool>('DELETE', `${this.base}/plans/${encodeURIComponent(plan)}/workspace-pool/${encodeURIComponent(id)}`, { params: queryParams({ propagation: options.propagation }), headers: headerValues({ "If-Match": options.ifMatch }) });
  }
}
