import { defineConfig, devices } from '@playwright/test';

const UI_PORT = 4301;
const SERVER_PORT = 8931; // also in e2e-server/proxy.conf.json
const TOKEN = 'e2e-admin-token'; // also in e2e-server/live.spec.ts

const executablePath = process.env['PLAYWRIGHT_CHROMIUM_EXECUTABLE'];
const jar = process.env['TASKPLAN_SERVER_JAR'] ?? '../server/target/taskplan-server.jar';

/**
 * End-to-end tests of the app against a real server with authentication on, the UI served by the dev server with a
 * proxy. Needs the server jar (`make server`) and JDK 25 as JAVA_HOME or `java`: `npm run e2e:server`.
 */
export default defineConfig({
  testDir: './e2e-server',
  outputDir: './test-results',
  reporter: 'list',
  use: {
    baseURL: `http://localhost:${UI_PORT}`,
    trace: 'retain-on-failure',
  },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'], launchOptions: { executablePath } } }],
  webServer: [
    {
      // A fresh data directory per run.
      command:
        `data=$(mktemp -d) && exec "\${JAVA_HOME:+$JAVA_HOME/bin/}java" -jar "${jar}" --server.port=${SERVER_PORT}` +
        ` --server.address=127.0.0.1 --taskplan.data-dir="$data" --taskplan.security.bootstrap-token=${TOKEN}`,
      url: `http://127.0.0.1:${SERVER_PORT}/actuator/health`,
      timeout: 120_000,
    },
    {
      command: `npm start -- --port ${UI_PORT} --proxy-config e2e-server/proxy.conf.json`,
      url: `http://localhost:${UI_PORT}`,
      timeout: 180_000,
    },
  ],
});
