import { APIRequestContext, Page, expect, test } from '@playwright/test';

const TOKEN = 'e2e-admin-token';

async function login(page: Page): Promise<void> {
  await page.goto('/');
  await page.getByLabel('Access token').fill(TOKEN);
  await page.getByRole('button', { name: 'Use token' }).click();
  await expect(page).toHaveURL(/\/plans\/root\/tasks$/);
}

/** Creates a task beside the UI, so that only a watch can tell the page about it. */
async function createTask(request: APIRequestContext, title: string): Promise<void> {
  const response = await request.post('/api/v1/plans/root/task', {
    headers: { Authorization: `Bearer ${TOKEN}` },
    data: { title, spec: 'end-to-end test' },
  });
  expect(response.status()).toBe(201);
}

/** Resolves with the next watch the page opens on a path that contains the given text. */
function nextWatch(page: Page, path: string) {
  return page.waitForResponse((response) => {
    const url = new URL(response.url());
    return url.pathname.includes(path) && url.searchParams.get('watch') === 'true';
  });
}

test('the task list follows changes on an authenticated server', async ({ page, request }) => {
  const watching = nextWatch(page, '/plans/root/task');
  await login(page);
  const watch = await watching;
  expect(watch.status()).toBe(200);
  expect(watch.request().headers()['authorization']).toBe(`Bearer ${TOKEN}`);
  expect(watch.url()).not.toContain(TOKEN);

  await createTask(request, 'created while watching');
  await expect(page.getByText('created while watching')).toBeVisible();
});

test('the dashboards refresh on a change on an authenticated server', async ({ page, request }) => {
  await login(page);
  const watching = nextWatch(page, '/plans/root/task');
  await page.getByRole('navigation', { name: 'Main' }).getByRole('link', { name: 'Dashboards', exact: true }).click();
  expect((await watching).status()).toBe(200);
  const ready = page.locator('.tile', { hasText: 'Ready queue' }).locator('.value');
  const before = Number(await ready.textContent());

  await createTask(request, 'ready for the dashboards');
  await expect(ready).toHaveText(String(before + 1));
});
