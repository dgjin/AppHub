/**
 * P6-02 browser E2E smoke, run against the real seeded stack.
 *
 * Scope (kept deliberately small so it stays a hard gate, not a flaky wall):
 * the login gate and its real 401, the authenticated project surface with
 * server-filtered authorization, the detail modal with persisted tags, the
 * non-PTY terminal statements, and the runtime request surface (only
 * /api/v1, never the legacy :3000 entry). Everything below asserts against
 * live server responses - no fixture stubs inside the browser.
 *
 * Credentials come from the environment (sourced from
 * .local/ci-e2e/creds.env); a missing password fails the test loudly.
 */

import { expect, test, type Page } from '@playwright/test';

const ADMIN = {
  username: process.env.APPHUB_BOOTSTRAP_ADMIN_USERNAME ?? 'admin',
  password: process.env.APPHUB_BOOTSTRAP_ADMIN_PASSWORD ?? '',
};
const VIEWER = {
  username: 'e2e-viewer',
  password: process.env.E2E_VIEWER_PASSWORD ?? '',
};
const SHOTS = '.local/ci-e2e/shots';

function requirePassword(credentials: { username: string; password: string }, label: string): void {
  if (!credentials.password) {
    throw new Error(`${label}: password missing; source .local/ci-e2e/creds.env before npx playwright test`);
  }
}

async function login(page: Page, credentials: { username: string; password: string }): Promise<void> {
  await page.goto('/');
  await page.locator('input[autocomplete="username"]').fill(credentials.username);
  await page.locator('input[autocomplete="current-password"]').fill(credentials.password);
  const projectsLoaded = page.waitForResponse(
    (response) =>
      response.url().includes('/api/v1/projects') &&
      response.request().method() === 'GET' &&
      response.status() === 200,
  );
  await page.getByRole('button', { name: '登录' }).click();
  await projectsLoaded;
}

test('anonymous visitor only gets the login gate (real 401)', async ({ page }) => {
  const sessionProbe = page.waitForResponse((response) => response.url().includes('/api/v1/auth/me'));
  await page.goto('/');
  expect((await sessionProbe).status()).toBe(401);
  await expect(page.locator('input[autocomplete="username"]')).toBeVisible();
  await expect(page.getByText('本地账户登录 · 会话置于服务端')).toBeVisible();
  await page.screenshot({ path: `${SHOTS}/01-login-gate.png` });
});

test('admin login reaches the real project list', async ({ page }) => {
  requirePassword(ADMIN, 'admin');
  await login(page, ADMIN);
  await expect(page.getByRole('button', { name: '应用门户' })).toBeVisible();
  await expect(page.getByText('Demo Portal').first()).toBeVisible();
  await expect(page.getByText('Demo Service').first()).toBeVisible();
  await page.screenshot({ path: `${SHOTS}/02-admin-portal.png` });
});

test('project detail shows persisted tags and the non-PTY terminal notice', async ({ page }) => {
  requirePassword(ADMIN, 'admin');
  await login(page, ADMIN);
  await page.getByRole('button', { name: '应用管理', exact: true }).click();
  await page.getByTitle('Demo Portal').click();
  await expect(page.getByRole('button', { name: '概览与文档', exact: true })).toBeVisible();
  // The cards behind the modal also render tags; scope the assertions to the
  // detail panel itself.
  const detail = page.locator('.fixed.inset-0.z-50').last();
  await expect(detail.getByText('#e2e')).toBeVisible();
  await expect(detail.getByText('#门户')).toBeVisible();
  await page.getByRole('button', { name: '终端说明', exact: true }).click();
  await expect(page.getByText('交互式终端在本阶段不可用')).toBeVisible();
  await expect(page.getByText('本面板不会执行任何命令')).toBeVisible();
  await page.screenshot({ path: `${SHOTS}/03-project-terminal-notice.png` });
});

test('task console states the controlled-submission boundary (no PTY)', async ({ page }) => {
  requirePassword(ADMIN, 'admin');
  await login(page, ADMIN);
  await page.getByRole('button', { name: '终端', exact: true }).click();
  await expect(page.getByText('受控任务控制台')).toBeVisible();
  await expect(page.getByText('非交互式 PTY · 仅单次受控任务')).toBeVisible();
  await expect(page.getByText('这里没有交互式 shell，只有一次性的受控任务')).toBeVisible();
  // The drawer lists the seeded project and its registered scripts by their
  // user-facing names (the same names the API returns to the UI).
  await expect(page.locator('select').filter({ hasText: 'Demo Portal' })).toHaveCount(1);
  await expect(page.locator('select').filter({ hasText: '构建 demo-portal' })).toHaveCount(1);
  await page.screenshot({ path: `${SHOTS}/04-task-console.png` });
});

test('viewer sees only the authorized project', async ({ page }) => {
  requirePassword(VIEWER, 'viewer');
  await login(page, VIEWER);
  await expect(page.getByText('Demo Portal').first()).toBeVisible();
  await expect(page.getByText('Demo Service')).toHaveCount(0);
  await page.screenshot({ path: `${SHOTS}/05-viewer-scope.png` });
});

test('browser request surface is /api/v1 only, never the legacy entry', async ({ page }) => {
  requirePassword(ADMIN, 'admin');
  const requests: string[] = [];
  page.on('request', (request) => requests.push(request.url()));
  await login(page, ADMIN);
  await page.getByRole('button', { name: '应用管理', exact: true }).click();
  await page.getByTitle('Demo Portal').click();
  await expect(page.getByRole('button', { name: '概览与文档', exact: true })).toBeVisible();
  const legacy = requests.filter((url) => /:3000\b/.test(url));
  // /src/ is vite's dev-time module serving, not an API call surface.
  const offApiV1 = requests.filter(
    (url) => url.includes('/api/') && !url.includes('/api/v1/') && !url.includes('/src/'),
  );
  expect(legacy).toEqual([]);
  expect(offApiV1).toEqual([]);
  await page.screenshot({ path: `${SHOTS}/06-request-surface.png` });
});
