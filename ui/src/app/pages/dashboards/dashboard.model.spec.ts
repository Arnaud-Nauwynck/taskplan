import {
  aggregateParams,
  claimsPerHolder,
  countsPerDay,
  dayLabels,
  openClosedPerDay,
  rangeEndingOn,
  seriesPerDay,
  totalCount,
} from './dashboard.model';

describe('dashboard model', () => {
  it('ends a range on today, UTC, with the to date exclusive', () => {
    const range = rangeEndingOn(7, new Date('2026-12-22T23:30:00Z'));
    expect(range).toEqual({ from: '2026-12-16', to: '2026-12-23' });
    expect(dayLabels(range)).toHaveLength(7);
    expect(dayLabels(range)[0]).toBe('2026-12-16');
    expect(dayLabels(range)[6]).toBe('2026-12-22');
  });

  it('crosses month and year boundaries', () => {
    const range = rangeEndingOn(90, new Date('2027-01-10T08:00:00Z'));
    const days = dayLabels(range);
    expect(days).toHaveLength(90);
    expect(days).toContain('2026-12-31');
    expect(days[days.length - 1]).toBe('2027-01-10');
  });

  it('builds the aggregation query parameters, leaving unset ones out', () => {
    expect(
      aggregateParams({
        plan: 'root',
        type: 'task',
        bucket: 'day',
        timeField: 'updatedTime',
        range: { from: '2026-12-16', to: '2026-12-23' },
        fieldSelector: 'status=completed',
      }),
    ).toEqual({
      aggregate: 'count',
      bucket: 'day',
      timeField: 'updatedTime',
      from: '2026-12-16',
      to: '2026-12-23',
      fieldSelector: 'status=completed',
    });
    expect(aggregateParams({ plan: 'root', type: 'lease', groupBy: ['holder'] })).toEqual({
      aggregate: 'count',
      groupBy: 'holder',
    });
  });

  it('zero-fills days without buckets and sums buckets of the same day', () => {
    const days = ['2026-12-20', '2026-12-21', '2026-12-22'];
    const buckets = [
      { groupBy: {}, time: '2026-12-20', count: 2 },
      { groupBy: {}, time: '2026-12-22', count: 1 },
      { groupBy: { status: 'completed' }, time: '2026-12-22', count: 4 },
      { groupBy: {}, time: '2026-11-01', count: 9 },
    ];
    expect(countsPerDay(buckets, days)).toEqual([2, 0, 5]);
  });

  it('splits open and closed created tasks per day', () => {
    const days = ['2026-12-20', '2026-12-21'];
    const buckets = [
      { groupBy: { status: 'backlog' }, time: '2026-12-20', count: 1 },
      { groupBy: { status: 'started' }, time: '2026-12-20', count: 2 },
      { groupBy: { status: 'completed' }, time: '2026-12-21', count: 3 },
      { groupBy: { status: 'canceled' }, time: '2026-12-21', count: 1 },
    ];
    expect(openClosedPerDay(buckets, days)).toEqual({ open: [3, 0], closed: [0, 4] });
  });

  it('builds one sorted series per value, aligned to the days', () => {
    const days = ['2026-12-20', '2026-12-21'];
    const series = seriesPerDay(
      [
        { groupBy: { phase: 'succeeded' }, time: '2026-12-21', count: 2 },
        { groupBy: { phase: 'failed' }, time: '2026-12-20', count: 1 },
        { groupBy: {}, time: '2026-12-20', count: 5 },
      ],
      'phase',
      days,
    );
    expect([...series.keys()]).toEqual(['failed', 'none', 'succeeded']);
    expect(series.get('failed')).toEqual([1, 0]);
    expect(series.get('succeeded')).toEqual([0, 2]);
  });

  it('lists claims per holder, largest first, without empty holders', () => {
    const claims = claimsPerHolder([
      { key: { holder: 'agent-b' }, count: 1 },
      { key: { holder: 'agent-a' }, count: 3 },
      { key: { holder: 'agent-c' }, count: 0 },
    ]);
    expect(claims).toEqual([
      { holder: 'agent-a', count: 3 },
      { holder: 'agent-b', count: 1 },
    ]);
    expect(totalCount([{ key: {}, count: 2 }, { key: {}, count: 5 }])).toBe(7);
  });
});
