import type { Lease } from '../../api';
import { formatAge } from '../tasks/task-grid.model';

/** A task lease is a claim. A lease whose expireTime has passed is expired (the server hides it from lists soon after). */
export type ClaimState = 'active' | 'expired';

/** One claim (a task lease) as a grid row. */
export interface ClaimRow {
  /** The lease id, which is the id of the claimed task. */
  id: string;
  agent: string;
  holder: string;
  state: ClaimState;
  workspace: string;
  acquired: string;
  renewed: string;
  ttl: string;
  expires: string;
  lease: Lease;
}

/** One agent with its claims, as a grid row. An agent is the lease's agent name, or else its holder. */
export interface AgentRow {
  agent: string;
  holder: string;
  activeClaims: number;
  expiredClaims: number;
  /** Ids of the active claims, comma-separated. */
  claimed: string;
  lastRenew: string;
  /** Age of the last renewal, e.g. 3m; empty when never renewed. */
  renewAge: string;
}

/** Name of the agent of a lease: its agent field, else its holder. */
export function agentOf(lease: Lease): string {
  return lease.agent ?? lease.holder ?? '';
}

/** Active unless the expiry time has passed. A lease without expireTime is active. */
export function claimState(lease: Lease, now: number = Date.now()): ClaimState {
  if (lease.expireTime !== undefined && Date.parse(lease.expireTime) <= now) {
    return 'expired';
  }
  return 'active';
}

/** The claims: the task leases, one row each, expired ones last. Leases of workspaces and operators are left out. */
export function claimRows(leases: readonly Lease[], now: number = Date.now()): ClaimRow[] {
  return leases
    .filter((lease) => lease.resourceType === 'task')
    .map((lease) => ({
      id: lease.id,
      agent: agentOf(lease),
      holder: lease.holder ?? '',
      state: claimState(lease, now),
      workspace: lease.workspace ?? '',
      acquired: lease.acquiredTime ?? '',
      renewed: lease.renewTime ?? '',
      ttl: lease.ttl ?? '',
      expires: lease.expireTime ?? '',
      lease,
    }))
    .sort((a, b) => (a.state === b.state ? a.id.localeCompare(b.id) : a.state === 'active' ? -1 : 1));
}

/** One row per agent, from the task leases. Agents with only expired claims are listed too. */
export function agentRows(leases: readonly Lease[], now: number = Date.now()): AgentRow[] {
  const groups = new Map<string, { holder: string; active: string[]; expired: number; lastRenew: number }>();
  for (const lease of leases) {
    if (lease.resourceType !== 'task') {
      continue;
    }
    const agent = agentOf(lease);
    let group = groups.get(agent);
    if (group === undefined) {
      group = { holder: lease.holder ?? '', active: [], expired: 0, lastRenew: Number.NaN };
      groups.set(agent, group);
    }
    if (claimState(lease, now) === 'active') {
      group.active.push(lease.id);
    } else {
      group.expired++;
    }
    const renewed = Date.parse(lease.renewTime ?? '');
    if (!Number.isNaN(renewed) && (Number.isNaN(group.lastRenew) || renewed > group.lastRenew)) {
      group.lastRenew = renewed;
    }
  }
  return [...groups.entries()]
    .map(([agent, group]) => ({
      agent,
      holder: group.holder,
      activeClaims: group.active.length,
      expiredClaims: group.expired,
      claimed: [...group.active].sort((a, b) => a.localeCompare(b, undefined, { numeric: true })).join(', '),
      lastRenew: Number.isNaN(group.lastRenew) ? '' : new Date(group.lastRenew).toISOString(),
      renewAge: Number.isNaN(group.lastRenew) ? '' : `${formatAge(new Date(group.lastRenew).toISOString(), now)} ago`,
    }))
    .sort((a, b) => a.agent.localeCompare(b.agent));
}
