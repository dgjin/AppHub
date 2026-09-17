/**
 * P7-02 trial tour over the isolated stack, run by tools/trial-observation.py.
 *
 * Seven cases on the real browser surface: the login gate and its real 401, the
 * admin portal with the trial project, the maintainer's project detail with the
 * append-only release history, a controlled task submitted through the terminal
 * drawer with its live status panel, the AI panel answering over the configured
 * stub upstream with the untrusted-text notice, the viewer's server-side refusal
 * when it tries to submit through the same drawer, and the runtime request
 * surface (only /api/v1, never the legacy :3000 entry).
 *
 * The login rate limiter counts every attempt, successful ones included (10 per
 * 60 s window per peer), so the maintainer signs in through a real browser once
 * per hook execution (normally once per run) and every maintainer case reuses
 * that storage state. Credentials come from the environment the drill sets; a
 * missing password fails loudly.
 */

import { expect, test, type Page } from '@playwright/test';

const BASE_URL = process.env.APPHUB_E2E_BASE_URL ?? 'http://127.0.0.1:5181';
const STATE_DIR = process.env.APPHUB_P702_STATE_DIR ?? '.local/p702-trial';
const MAINT_STATE = `${STATE_DIR}/browser-maint-storage.json`;
const SHOTS = `${STATE_DIR}/shots`;

const ADMIN = {
  username: process.env.TRIAL_ADMIN_USERNAME ?? 'admin',
  password: process.env.TRIAL_ADMIN_PASSWORD ?? '',
};
const MAINTAINER = {
  username: process.env.TRIAL_MAINT_USERNAME ?? 'p702-maint-1',
  password: process.env.TRIAL_MAINT_PASSWORD ?? '',
};
const VIEWER = {
  username: process.env.TRIAL_VIEWER_USERNAME ?? 'p702-viewer',
  password: process.env.TRIAL_VIEWER_PASSWORD ?? '',
};

const PROJECT_NAME = 'Trial Service';
/**
 * The drawer lists a script by its display name: src/api/adapters.ts toScript()
 * maps displayName onto the UI model's name (the raw name lands in description),
 * so 'trial-sleep' itself never reaches the DOM, and the acceptance line echoes
 * the same display name back from the submission.
 */
const GENERAL_SCRIPT_LABEL = 'Trial: bounded sleep task';

function requirePassword(credentials: { username: string; password: string }, label: string): void {
  if (!credentials.password) {
    throw new Error(`${label}: password missing; this tour is driven by tools/trial-observation.py`);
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

/** Opens the app with an already-authenticated session (storage state). */
async function openApp(page: Page): Promise<void> {
  const projectsLoaded = page.waitForResponse(
    (response) =>
      response.url().includes('/api/v1/projects') &&
      response.request().method() === 'GET' &&
      response.status() === 200,
  );
  await page.goto('/');
  await projectsLoaded;
}

async function openTrialDetail(page: Page): Promise<void> {
  await page.getByRole('button', { name: '应用管理', exact: true }).click();
  await page.getByTitle(PROJECT_NAME).click();
  await expect(page.getByRole('button', { name: '概览与文档', exact: true })).toBeVisible();
}

/** Selects the trial project and its GENERAL script in the terminal drawer. */
async function openDrawerWithGeneralScript(page: Page): Promise<void> {
  await page.getByRole('button', { name: '终端', exact: true }).click();
  await expect(page.getByText('受控任务控制台')).toBeVisible();
  const projectSelect = page.locator('select').filter({ hasText: PROJECT_NAME });
  await expect(projectSelect).toHaveCount(1);
  await projectSelect.selectOption({ label: PROJECT_NAME });
  const scriptSelect = page.locator('select').filter({ hasText: GENERAL_SCRIPT_LABEL });
  await expect(scriptSelect).toHaveCount(1);
  await scriptSelect.selectOption({ label: GENERAL_SCRIPT_LABEL });
}

// One real browser sign-in for the maintainer; every maintainer case below
// reuses this storage state instead of logging in again. The context starts
// explicitly anonymous: after any failure Playwright re-runs this root hook for
// the following test, and such a re-run would otherwise inherit the describe's
// storageState, skip the login gate and time the hook out on a missing form.
test.beforeAll(async ({ browser }) => {
  requirePassword(MAINTAINER, 'maintainer');
  const context = await browser.newContext({
    baseURL: BASE_URL,
    storageState: { cookies: [], origins: [] },
  });
  const page = await context.newPage();
  await login(page, MAINTAINER);
  await context.storageState({ path: MAINT_STATE });
  await context.close();
});

test('anonymous visitor only gets the login gate (real 401)', async ({ page }) => {
  const sessionProbe = page.waitForResponse((response) => response.url().includes('/api/v1/auth/me'));
  await page.goto('/');
  expect((await sessionProbe).status()).toBe(401);
  await expect(page.locator('input[autocomplete="username"]')).toBeVisible();
  await expect(page.getByText('本地账户登录 · 会话置于服务端')).toBeVisible();
  await page.screenshot({ path: `${SHOTS}/01-login-gate.png` });
});

test('admin login reaches the portal with the trial project', async ({ page }) => {
  requirePassword(ADMIN, 'admin');
  await login(page, ADMIN);
  await expect(page.getByRole('button', { name: '应用门户' })).toBeVisible();
  await expect(page.getByText(PROJECT_NAME).first()).toBeVisible();
  await page.screenshot({ path: `${SHOTS}/02-admin-portal.png` });
});

test.describe('maintainer surfaces (one real browser sign-in reused)', () => {
  test.use({ storageState: MAINT_STATE });

  test('maintainer opens the trial project detail with its release history', async ({ page }) => {
    await openApp(page);
    await openTrialDetail(page);
    await page.getByRole('button', { name: '部署与发布', exact: true }).click();
    await expect(page.getByText('发布历史（append-only）')).toBeVisible();
    await expect(page.getByText(/release #\d+ · v[12]/).first()).toBeVisible();
    await expect(page.getByText('verified: true').first()).toBeVisible();
    await page.screenshot({ path: `${SHOTS}/03-maint-release-history.png` });
  });

  test('maintainer submits a controlled task through the terminal drawer', async ({ page }) => {
    await openApp(page);
    await openDrawerWithGeneralScript(page);
    await page.getByRole('button', { name: '提交受控任务' }).click();
    await expect(page.getByText(new RegExp(`已提交「${GENERAL_SCRIPT_LABEL}」`))).toBeVisible({
      timeout: 30_000,
    });
    await page.screenshot({ path: `${SHOTS}/04-task-submission.png` });
  });

  test('AI assistant answers over the stub with the untrusted-text notice', async ({ page }) => {
    await openApp(page);
    await openTrialDetail(page);
    await page.getByRole('button', { name: '任务日志', exact: true }).click();
    const detail = page.locator('.fixed.inset-0.z-50').last();
    const jobButton = detail.locator('button').filter({ hasText: /^#\d+/ }).first();
    await expect(jobButton).toBeVisible({ timeout: 20_000 });
    await jobButton.click();
    await page.getByRole('button', { name: 'AI 诊断' }).click();
    await expect(page.getByText('AppHub AI 项目助手')).toBeVisible();
    await page.getByPlaceholder(/这个项目最近一次任务为什么失败/).fill('演练请求：请给出排查步骤。');
    await page.getByRole('button', { name: '获取建议' }).click();
    await expect(page.getByText('AI 建议（不可信文本，仅供人工参考）')).toBeVisible({
      timeout: 30_000,
    });
    await expect(page.getByText(/建议：先核对最近一次任务的状态与日志尾部/).first()).toBeVisible();
    await page.screenshot({ path: `${SHOTS}/05-ai-assistant.png` });
  });

  test('browser request surface is /api/v1 only, never the legacy entry', async ({ page }) => {
    const requests: string[] = [];
    page.on('request', (request) => requests.push(request.url()));
    await openApp(page);
    // Portal -> drawer -> submission, the real path to a controlled task: the project
    // detail is a modal over the navbar (closed only by its icon-only button), so the
    // walk records this journey instead of dead-ending behind the modal. The detail
    // surfaces themselves are exercised by the cases above.
    await openDrawerWithGeneralScript(page);
    await page.getByRole('button', { name: '提交受控任务' }).click();
    await expect(page.getByText(new RegExp(`已提交「${GENERAL_SCRIPT_LABEL}」`))).toBeVisible({
      timeout: 30_000,
    });
    const legacy = requests.filter((url) => /:3000\b/.test(url));
    // /src/ is vite's dev-time module serving, not an API call surface.
    const offApiV1 = requests.filter(
      (url) => url.includes('/api/') && !url.includes('/api/v1/') && !url.includes('/src/'),
    );
    expect(legacy).toEqual([]);
    expect(offApiV1).toEqual([]);
    await page.screenshot({ path: `${SHOTS}/07-request-surface.png` });
  });
});

test('viewer reads the trial project and the server refuses its submission', async ({ page }) => {
  requirePassword(VIEWER, 'viewer');
  await login(page, VIEWER);
  await expect(page.getByText(PROJECT_NAME).first()).toBeVisible();
  await openDrawerWithGeneralScript(page);
  await page.getByRole('button', { name: '提交受控任务' }).click();
  await expect(page.getByText(/提交被拒绝/)).toBeVisible({ timeout: 30_000 });
  await page.screenshot({ path: `${SHOTS}/06-viewer-refusal.png` });
});
