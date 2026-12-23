import { Page, expect, test } from '@playwright/test';

const TOKEN = 'e2e-token';

/**
 * Answers /api/v1 as a server without an OIDC issuer, with one plan "team" and no resources. Returns the paths that
 * were asked without the token.
 */
async function mockApi(page: Page): Promise<string[]> {
  const unauthorized: string[] = [];
  await page.route('**/api/v1/**', async (route) => {
    const request = route.request();
    const url = new URL(request.url());
    const path = url.pathname.replace('/api/v1', '');
    if (path === '/oidc') {
      return route.fulfill({ status: 404 });
    }
    // EventSource cannot send headers, so watches carry no Authorization.
    if (url.searchParams.get('watch') === 'true' || path === '/watch') {
      return route.fulfill({ contentType: 'text/event-stream', body: 'retry: 60000\n\n' });
    }
    if (request.headers()['authorization'] !== `Bearer ${TOKEN}`) {
      unauthorized.push(path);
      return route.fulfill({ status: 401 });
    }
    if (path === '/whoami') {
      return route.fulfill({
        json: { principal: 'user:e2e', kind: 'user', name: 'e2e', groups: [], breakGlass: false, rules: [] },
      });
    }
    if (path === '/plans/team') {
      return route.fulfill({ json: { id: 'team', version: 1 } });
    }
    if (/^\/plans\/[^/]+$/.test(path)) {
      return route.fulfill({ status: 404, json: { title: 'Not found', status: 404 } });
    }
    if (path.endsWith('/graph')) {
      return route.fulfill({ json: { nodes: [], edges: [] } });
    }
    // An empty list, which also answers the aggregate queries of the dashboards.
    return route.fulfill({ json: { items: [], groups: [], buckets: [], version: 1, continue: null } });
  });
  return unauthorized;
}

async function login(page: Page): Promise<void> {
  await page.goto('/');
  await expect(page).toHaveURL(/\/login\?returnTo=/);
  await page.getByLabel('Access token').fill(TOKEN);
  await page.getByRole('button', { name: 'Use token' }).click();
  await expect(page).toHaveURL(/\/plans\/root\/tasks$/);
}

test('logs in with a pasted token and logs out', async ({ page }) => {
  const unauthorized = await mockApi(page);

  await login(page);
  await expect(page.getByRole('heading', { name: 'Tasks', level: 1 })).toBeVisible();
  await expect(page.locator('tp-user-menu')).toContainText('e2e');
  expect(unauthorized).toEqual([]);

  await page.getByRole('button', { name: 'Log out' }).click();
  await expect(page).toHaveURL(/\/login$/);
});

test('navigates between the pages of the shell', async ({ page }) => {
  const errors: string[] = [];
  page.on('pageerror', (error) => errors.push(error.message));
  page.on('console', (message) => {
    // The browser logs the 404 of /oidc, which is how the server says that there is no issuer.
    if (message.type() === 'error' && !message.location().url.endsWith('/api/v1/oidc')) {
      errors.push(message.text());
    }
  });
  await mockApi(page);
  await login(page);
  const nav = page.getByRole('navigation', { name: 'Main' });

  for (const [label, url, heading] of [
    ['Board', '/plans/root/board', 'Board'],
    ['DAG', '/plans/root/dag', 'DAG'],
    ['Dashboards', '/dashboards', 'Dashboards'],
    ['Agents', '/agents', 'Agents'],
    ['Workspaces', '/workspaces', 'Workspaces'],
    ['Resources', '/resources/task', 'task'],
    ['Tasks', '/plans/root/tasks', 'Tasks'],
  ]) {
    await nav.getByRole('link', { name: label, exact: true }).click();
    await expect(page).toHaveURL(new RegExp(`${url}$`));
    await expect(page.getByRole('heading', { name: heading, level: 1, exact: true })).toBeVisible();
  }
  expect(errors).toEqual([]);
});

test('adds a plan and switches between plans', async ({ page }) => {
  await mockApi(page);
  await login(page);
  const toggle = page.getByRole('button', { name: /^Plan:/ });
  const boardLink = page.getByRole('navigation', { name: 'Main' }).getByRole('link', { name: 'Board', exact: true });

  await toggle.click();
  await page.getByLabel('Plan path to add').fill('missing');
  await page.getByRole('button', { name: 'Add', exact: true }).click();
  await expect(page.getByText('plan missing is not visible or does not exist')).toBeVisible();

  await page.getByLabel('Plan path to add').fill('team');
  await page.getByRole('button', { name: 'Add', exact: true }).click();
  await expect(page).toHaveURL(/\/plans\/team\/tasks$/);
  await expect(toggle).toContainText('team');
  await expect(boardLink).toHaveAttribute('href', '/plans/team/board');

  await toggle.click();
  await page.getByRole('menuitem', { name: 'root' }).click();
  await expect(page).toHaveURL(/\/plans\/root\/tasks$/);
  await expect(toggle).toContainText('root');
});
