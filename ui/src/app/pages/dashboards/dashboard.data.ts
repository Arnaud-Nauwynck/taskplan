import { HttpClient } from '@angular/common/http';
import { Injectable, inject } from '@angular/core';
import { Observable } from 'rxjs';
import { API_BASE } from '../../api';
import { AggregateQuery, aggregateParams, BucketsResponse, GroupsResponse } from './dashboard.model';

/**
 * Requests the aggregation endpoint: counts by field and time bucket, computed on the server. The generated API
 * client does not declare the aggregate parameters yet, so the request is made here.
 */
@Injectable({ providedIn: 'root' })
export class DashboardData {
  private readonly http = inject(HttpClient);
  private readonly base = inject(API_BASE);

  /** Counts per group; a query with a bucket returns buckets instead (see `aggregateBuckets`). */
  aggregateGroups(query: AggregateQuery): Observable<GroupsResponse> {
    return this.http.get<GroupsResponse>(this.url(query), { params: aggregateParams(query) });
  }

  /** Counts per group and time bucket. */
  aggregateBuckets(query: AggregateQuery): Observable<BucketsResponse> {
    return this.http.get<BucketsResponse>(this.url(query), { params: aggregateParams(query) });
  }

  private url(query: AggregateQuery): string {
    return `${this.base}/plans/${encodeURIComponent(query.plan)}/${encodeURIComponent(query.type)}`;
  }
}
