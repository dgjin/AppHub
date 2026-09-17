import { defineConfig, devices } from '@playwright/test';

/**
 * P6-02 browser E2E: a real chromium run against the seeded stack
 * (mysql:8.4 container + apphub-api jar + vite dev server). The stack is
 * started by tools/ci-e2e-stack.py; base URL and credentials come from the
 * environment so CI and the local controlled run share this exact file.
 *
 * Retries stay at 0 on purpose: a flaky E2E is a finding, not noise to hide.
 */
export default defineConfig({
  testDir: './e2e',
  outputDir: '.local/ci-e2e/test-results',
  timeout: 45_000,
  expect: { timeout: 10_000 },
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [
    ['list'],
    ['junit', { outputFile: '.local/ci-e2e/playwright-junit.xml' }],
    ['html', { outputFolder: '.local/ci-e2e/playwright-report', open: 'never' }],
  ],
  use: {
    baseURL: process.env.APPHUB_E2E_BASE_URL ?? 'http://127.0.0.1:5174',
    trace: 'retain-on-failure',
    screenshot: 'only-on-failure',
    ...devices['Desktop Chrome'],
  },
});
