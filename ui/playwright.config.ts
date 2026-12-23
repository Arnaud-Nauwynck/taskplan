import { defineConfig, devices } from '@playwright/test';

const PORT = 4300;

/** A system Chromium to use instead of the one of `npx playwright install chromium`. */
const executablePath = process.env['PLAYWRIGHT_CHROMIUM_EXECUTABLE'];

/** Smoke tests of the app in a browser. The API is mocked in the specs, so no server is needed. */
export default defineConfig({
  testDir: './e2e',
  outputDir: './test-results',
  reporter: 'list',
  use: {
    baseURL: `http://localhost:${PORT}`,
    trace: 'retain-on-failure',
  },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'], launchOptions: { executablePath } } }],
  webServer: {
    command: `npm start -- --port ${PORT}`,
    url: `http://localhost:${PORT}`,
    timeout: 180_000,
  },
});
