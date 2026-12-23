import { planFromUrl } from './shell';

describe('planFromUrl', () => {
  it('reads the plan of a plan-scoped URL', () => {
    expect(planFromUrl('/plans/a.b/tasks')).toBe('a.b');
    expect(planFromUrl('/plans/a.b/task/2026-12-22%3A1?x=1')).toBe('a.b');
  });

  it('falls back to root when the page is not plan-scoped', () => {
    expect(planFromUrl('/dashboards')).toBe('root');
    expect(planFromUrl('/')).toBe('root');
  });
});
