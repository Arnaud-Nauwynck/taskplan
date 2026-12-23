import type { EChartsCoreOption } from 'echarts/core';

/** ECharts options of the dashboard charts. Pure: the data is already aggregated, the charts only lay it out. */

const GRID = { left: 8, right: 16, top: 36, bottom: 8, containLabel: true };

export function throughputOption(days: readonly string[], completed: readonly number[]): EChartsCoreOption {
  return {
    tooltip: { trigger: 'axis' },
    grid: GRID,
    xAxis: { type: 'category', data: [...days] },
    yAxis: { type: 'value', minInterval: 1, name: 'tasks' },
    series: [{ name: 'Completed', type: 'bar', data: [...completed] }],
  };
}

export function openClosedOption(
  days: readonly string[],
  open: readonly number[],
  closed: readonly number[],
): EChartsCoreOption {
  return {
    tooltip: { trigger: 'axis' },
    legend: { top: 0 },
    grid: GRID,
    xAxis: { type: 'category', data: [...days] },
    yAxis: { type: 'value', minInterval: 1, name: 'tasks created' },
    series: [
      { name: 'Open', type: 'bar', stack: 'created', data: [...open] },
      { name: 'Closed', type: 'bar', stack: 'created', data: [...closed] },
    ],
  };
}

export function runOutcomesOption(days: readonly string[], phases: ReadonlyMap<string, number[]>): EChartsCoreOption {
  return {
    tooltip: { trigger: 'axis' },
    legend: { top: 0 },
    grid: GRID,
    xAxis: { type: 'category', data: [...days] },
    yAxis: { type: 'value', minInterval: 1, name: 'runs started' },
    series: [...phases.entries()].map(([phase, values]) => ({ name: phase, type: 'bar' as const, stack: 'runs', data: [...values] })),
  };
}

export function claimsOption(claims: readonly { holder: string; count: number }[]): EChartsCoreOption {
  // Bar charts draw the first category at the bottom: reverse so the largest claim is on top.
  const ordered = [...claims].reverse();
  return {
    tooltip: { trigger: 'axis' },
    grid: GRID,
    xAxis: { type: 'value', minInterval: 1, name: 'active claims' },
    yAxis: { type: 'category', data: ordered.map((claim) => claim.holder) },
    series: [{ name: 'Active claims', type: 'bar', data: ordered.map((claim) => claim.count) }],
  };
}
