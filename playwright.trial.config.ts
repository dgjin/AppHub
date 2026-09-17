import { defineConfig, devices } from '@playwright/test';

/**
 * P7-02 trial tour: a real chromium run against the isolated trial stack
 * (mysql:8.4 container + apphub-api jar + vite dev server on dedicated
 * loopback ports), driven by tools/trial-observation.py. Base URL and
 * credentials come from the environment that drill sets; the JUnit file
 * lands inside the drill's own state directory so the tool can judge it.
 *
 * Kept separate from playwright.config.ts on purpose: the CI smoke suite
 * (testDir './e2e') must never pick up trial-only fixtures, and vice versa.
 * Retries stay at 0 on purpose: a flaky tour is a finding, not noise to hide.
 */
const stateDir = process.env.APPHUB_P702_STATE_DIR ?? '.local/p702-trial';

export default defineConfig({
  testDir: './e2e-trial',
  outputDir: `${stateDir}/test-results`,
  timeout: 60_000,
  expect: { timeout: 15_000 },
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [
    ['list'],
    ['junit', { outputFile: `${stateDir}/playwright-junit.xml` }],
  ],
  use: {
    baseURL: process.env.APPHUB_E2E_BASE_URL ?? 'http://127.0.0.1:5181',
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
    ...devices['Desktop Chrome'],
  },
});
