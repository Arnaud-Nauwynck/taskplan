import type { Lease } from '../../api';
import { agentOf, agentRows, claimRows, claimState } from './agents.model';

const NOW = Date.parse('2026-12-22T10:00:00Z');

function lease(id: string, patch: Partial<Lease> = {}): Lease {
  return {
    type: 'lease',
    plan: 'root',
    id,
    version: 1,
    resourceType: 'task',
    createdTime: '2026-12-22T09:00:00Z',
    updatedTime: '2026-12-22T09:00:00Z',
    createdBy: '',
    updatedBy: '',
    ...patch,
  } as Lease;
}

describe('agentOf', () => {
  it('names the agent of a lease, else its holder', () => {
    expect(agentOf(lease('t1', { agent: 'claude-1', holder: 'svc-a' }))).toBe('claude-1');
    expect(agentOf(lease('t1', { holder: 'svc-a' }))).toBe('svc-a');
    expect(agentOf(lease('t1'))).toBe('');
  });
});

describe('claimState', () => {
  it('is expired once expireTime has passed, active before and without expireTime', () => {
    expect(claimState(lease('t1', { expireTime: '2026-12-22T09:59:00Z' }), NOW)).toBe('expired');
    expect(claimState(lease('t1', { expireTime: '2026-12-22T10:05:00Z' }), NOW)).toBe('active');
    expect(claimState(lease('t1'), NOW)).toBe('active');
  });
});

describe('claimRows', () => {
  it('keeps only task leases, active ones first', () => {
    const rows = claimRows(
      [
        lease('t-old', { expireTime: '2026-12-22T09:00:00Z', agent: 'a' }),
        lease('t-live', { expireTime: '2026-12-22T10:30:00Z', agent: 'a', workspace: 'ws-1' }),
        lease('ws-1', { resourceType: 'workspace' }),
        lease('operator.ready', { resourceType: 'operator' }),
      ],
      NOW,
    );
    expect(rows.map((row) => `${row.id}:${row.state}`)).toEqual(['t-live:active', 't-old:expired']);
    expect(rows[0].workspace).toBe('ws-1');
  });
});

describe('agentRows', () => {
  it('groups task leases by agent with active and expired counts', () => {
    const rows = agentRows(
      [
        lease('t2', { agent: 'claude-1', renewTime: '2026-12-22T09:50:00Z', expireTime: '2026-12-22T10:20:00Z' }),
        lease('t10', { agent: 'claude-1', renewTime: '2026-12-22T09:58:00Z', expireTime: '2026-12-22T10:20:00Z' }),
        lease('t3', { agent: 'claude-1', expireTime: '2026-12-22T09:00:00Z' }),
        lease('t4', { holder: 'svc-runner', agent: undefined }),
        lease('ws-1', { resourceType: 'workspace', holder: 'svc-runner' }),
      ],
      NOW,
    );
    expect(rows.map((row) => row.agent)).toEqual(['claude-1', 'svc-runner']);
    const claude = rows[0];
    expect(claude.activeClaims).toBe(2);
    expect(claude.expiredClaims).toBe(1);
    expect(claude.claimed).toBe('t2, t10');
    expect(claude.lastRenew).toBe('2026-12-22T09:58:00.000Z');
    expect(claude.renewAge).toBe('2m ago');
    // No agent name: the holder stands for the agent; no renewal yet, so no age.
    expect(rows[1].holder).toBe('svc-runner');
    expect(rows[1].activeClaims).toBe(1);
    expect(rows[1].renewAge).toBe('');
  });

  it('is empty without task leases', () => {
    expect(agentRows([lease('ws-1', { resourceType: 'workspace' })], NOW)).toEqual([]);
  });
});
