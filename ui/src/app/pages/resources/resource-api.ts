import { HttpClient, HttpErrorResponse } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable } from 'rxjs';
import { API_BASE, MergePatch } from '../../api';

/** A resource of any registered type: identity and version, plus its body fields. */
export interface GenericResource {
  id: string;
  version: number;
  /** The plan that owns the resource: writes go there, also when it is read from a sub-plan. */
  plan?: string;
  [field: string]: unknown;
}

/**
 * The generic verbs on /plans/{plan}/{type}, for types known only at run time. The generated ApiService covers the
 * built-in types; this one covers every registered type. Listing and watching go through the informer registry.
 */
@Injectable({ providedIn: 'root' })
export class ResourceApi {
  private readonly http = inject(HttpClient);
  private readonly base = inject(API_BASE);

  /** The `type` resource that registers the type (types live in the root plan). */
  getType(type: string): Observable<Record<string, unknown>> {
    return this.http.get<Record<string, unknown>>(`${this.base}/plans/root/type/${encodeURIComponent(type)}`);
  }

  get(plan: string, type: string, id: string): Observable<GenericResource> {
    return this.http.get<GenericResource>(this.url(plan, type, id));
  }

  create(plan: string, type: string, body: Record<string, unknown>): Observable<GenericResource> {
    return this.http.post<GenericResource>(this.url(plan, type), body);
  }

  /** Merge-patch; the version, when given, is sent as If-Match so that a concurrent edit answers 409. */
  patch(plan: string, type: string, id: string, patch: MergePatch, version?: number): Observable<GenericResource> {
    const headers: Record<string, string> = { 'Content-Type': 'application/merge-patch+json' };
    if (version !== undefined) {
      headers['If-Match'] = `"${version}"`;
    }
    return this.http.patch<GenericResource>(this.url(plan, type, id), patch, { headers });
  }

  delete(plan: string, type: string, id: string): Observable<GenericResource> {
    return this.http.delete<GenericResource>(this.url(plan, type, id));
  }

  private url(plan: string, type: string, id?: string): string {
    const path = `${this.base}/plans/${encodeURIComponent(plan)}/${encodeURIComponent(type)}`;
    return id === undefined ? path : `${path}/${encodeURIComponent(id)}`;
  }
}

/** The detail of the server's problem document (RFC 9457), else the fallback. The error interceptor shows a toast too. */
export function problemDetail(error: unknown, fallback: string): string {
  if (error instanceof HttpErrorResponse) {
    const body = error.error as { detail?: unknown; title?: unknown } | null;
    if (typeof body?.detail === 'string' && body.detail !== '') {
      return body.detail;
    }
    if (typeof body?.title === 'string' && body.title !== '') {
      return body.title;
    }
  }
  return fallback;
}
