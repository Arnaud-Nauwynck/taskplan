import { safeReturnTo } from './login';

describe('safeReturnTo', () => {
  it('keeps paths inside the app and falls back to root for anything else', () => {
    expect(safeReturnTo('/plans/a/tasks')).toBe('/plans/a/tasks');
    expect(safeReturnTo('//evil.example')).toBe('/');
    expect(safeReturnTo('https://evil.example')).toBe('/');
    expect(safeReturnTo('/login?returnTo=/')).toBe('/');
    expect(safeReturnTo(null)).toBe('/');
  });
});
