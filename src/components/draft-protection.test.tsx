/**
 * @vitest-environment jsdom
 *
 * Draft protection at the component level (P5-04).
 *
 * These tests render the real components against a mocked /api/v1 surface and
 * reproduce the three failure modes the gate names:
 *
 * - a server refresh (the App's 15s poll pushing a new project prop, or a
 *   tab/config-path switch) must not overwrite a dirty draft;
 * - an older response landing after a newer one must be dropped (stale file
 *   read after a fast file switch);
 * - a refused save (409/412) keeps the editor open with the draft intact;
 *   only an accepted save updates the baseline and disposes of the draft.
 */

import React, { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { FileView, ConfigVersionView, TargetView } from '../api/types';
import type { Project } from '../types';

vi.mock('../api/endpoints', () => ({
  api: {
    projects: {
      instances: vi.fn(),
      targets: vi.fn(),
      configVersions: vi.fn(),
      members: vi.fn(),
    },
    files: {
      read: vi.fn(),
    },
    jobs: {
      list: vi.fn(),
      get: vi.fn(),
    },
    deployments: {
      list: vi.fn(),
    },
  },
}));

import { api } from '../api/endpoints';
import { ProjectDetailModal } from './ProjectDetailModal';
import { DeploymentManagerView } from './DeploymentManagerView';

(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const flush = async () => {
  await act(async () => {});
};

function project(overrides: Partial<Project> = {}): Project {
  return {
    id: '42',
    name: 'Demo',
    path: 'demo',
    ecosystem: 'nodejs',
    tags: ['alpha'],
    scripts: [],
    process: { status: 'idle' },
    detectedFiles: [],
    editVersion: 3,
    ...overrides,
  };
}

function fileView(relativePath: string, content: string): FileView {
  return { relativePath, content, etag: '"1"', editable: true };
}

function targetView(): TargetView {
  return {
    id: '9',
    projectId: '42',
    environment: 'DEVELOPMENT',
    driver: 'SERVICE',
    buildScriptVersionId: '1',
    startScriptVersionId: '2',
    artifactPath: 'dist',
    port: 8181,
    healthPath: '/health',
    healthTimeoutSeconds: 5,
    version: 4,
    etag: '"4"',
    activeReleaseId: null,
    health: { status: 'UNKNOWN', checkedAt: null, latencyMs: null, errorCode: null },
  };
}

function configVersion(): ConfigVersionView {
  return {
    id: '5',
    projectId: '42',
    configId: '1',
    relativePath: '.env',
    versionNo: 2,
    fields: {},
    secrets: {},
    contentDigest: 'sha256:0',
    createdAt: '2026-09-14T00:00:00Z',
  };
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((r) => {
    resolve = r;
  });
  return { promise, resolve };
}

let container: HTMLDivElement;
let root: Root;

beforeEach(() => {
  container = document.createElement('div');
  document.body.appendChild(container);
  root = createRoot(container);

  // Baseline mock surface: every read succeeds with empty data unless a test
  // says otherwise. restoreMocks wipes implementations between tests, so the
  // defaults are re-established here.
  vi.mocked(api.projects.instances).mockResolvedValue({ items: [] } as never);
  vi.mocked(api.projects.targets).mockResolvedValue({ items: [] } as never);
  vi.mocked(api.projects.configVersions).mockResolvedValue({ items: [] } as never);
  vi.mocked(api.projects.members).mockResolvedValue({
    body: { items: [], version: 1 },
    etag: '"1"',
  } as never);
  vi.mocked(api.files.read).mockResolvedValue(fileView('README.md', ''));
  vi.mocked(api.jobs.list).mockResolvedValue({ items: [], page: 0, size: 20, total: 0 } as never);
  vi.mocked(api.deployments.list).mockResolvedValue({ items: [], page: 0, size: 20, total: 0 } as never);
});

afterEach(async () => {
  await act(async () => {
    root.unmount();
  });
  container.remove();
});

function buttons(): HTMLButtonElement[] {
  return Array.from(container.querySelectorAll('button')) as HTMLButtonElement[];
}

function buttonByText(text: string): HTMLButtonElement {
  const match = buttons().find((b) => (b.textContent ?? '').includes(text));
  if (!match) {
    throw new Error(
      `button "${text}" not found; have: ${buttons().map((b) => b.textContent).join(' | ')}`,
    );
  }
  return match;
}

function setFieldValue(field: HTMLInputElement | HTMLTextAreaElement, value: string) {
  const proto =
    field instanceof HTMLTextAreaElement
      ? window.HTMLTextAreaElement.prototype
      : window.HTMLInputElement.prototype;
  const setter = Object.getOwnPropertyDescriptor(proto, 'value')!.set!;
  setter.call(field, value);
  field.dispatchEvent(new Event('input', { bubbles: true }));
}

async function click(element: HTMLElement) {
  await act(async () => {
    element.click();
  });
}

const tagsInput = () =>
  container.querySelector<HTMLInputElement>('input[placeholder="前端, 后端, ai"]');

function renderModal(props: {
  project: Project;
  defaultTab?: 'overview' | 'env' | 'deploy';
  onSaveTags?: (project: Project, tags: string[]) => Promise<string | null>;
  onSubmitDeploy?: (project: Project, input: unknown, etag: string) => Promise<string | null>;
  onRollback?: (targetId: string, releaseId: string, etag: string) => Promise<string | null>;
}) {
  return (
    <ProjectDetailModal
      project={props.project}
      defaultTab={props.defaultTab ?? 'overview'}
      onClose={() => {}}
      onRunScript={() => {}}
      onStopProcess={() => {}}
      onSaveTags={props.onSaveTags ?? vi.fn(async () => null)}
      onAskAi={() => {}}
      onSubmitDeploy={
        (props.onSubmitDeploy as never) ?? vi.fn(async () => null)
      }
      onHealthCheck={vi.fn(async () => {})}
      onRollback={(props.onRollback as never) ?? vi.fn(async () => null)}
    />
  );
}

describe('tags editor: a poll refresh never overwrites a dirty draft', () => {
  it('keeps the draft, surfaces the conflict and adopts server truth only on demand', async () => {
    const onSaveTags = vi.fn(async () => null);
    renderRoot(renderModal({ project: project({ tags: ['alpha'] }), onSaveTags }));
    await flush();

    expect(container.textContent).toContain('#alpha');

    await click(buttonByText('编辑标签'));
    const input = tagsInput();
    expect(input).not.toBeNull();
    expect(input!.value).toBe('alpha');

    await act(async () => {
      setFieldValue(input!, 'draft, mine');
    });

    // The 15s poll lands with a server-side change underneath the dirty draft.
    renderRoot(renderModal({ project: project({ tags: ['alpha', 'beta'] }), onSaveTags }));
    await flush();

    expect(tagsInput()!.value).toBe('draft, mine');
    expect(container.textContent).toContain('服务端标签已被其他会话修改');

    await click(buttonByText('采用服务端最新值'));
    expect(tagsInput()).toBeNull();
    expect(container.textContent).toContain('#alpha');
    expect(container.textContent).toContain('#beta');
  });
});

function renderRoot(element: React.ReactElement) {
  act(() => {
    root.render(element);
  });
}

describe('tags editor: only an accepted save closes the editor', () => {
  it('a refused save keeps the draft open with the failure inline', async () => {
    const onSaveTags = vi.fn();
    onSaveTags.mockResolvedValueOnce('标签保存被拒绝：项目已被其他会话修改（If-Match 不符，412）。');
    renderRoot(renderModal({ project: project({ tags: ['alpha'] }), onSaveTags }));
    await flush();

    await click(buttonByText('编辑标签'));
    await act(async () => {
      setFieldValue(tagsInput()!, 'x, y');
    });
    await click(buttonByText('保存标签'));

    expect(onSaveTags).toHaveBeenCalledTimes(1);
    expect((onSaveTags.mock.calls[0][0] as Project).id).toBe('42');
    expect(onSaveTags.mock.calls[0][1]).toEqual(['x', 'y']);

    // Refused: editor still open, draft intact, failure visible, button back.
    expect(tagsInput()).not.toBeNull();
    expect(tagsInput()!.value).toBe('x, y');
    expect(container.textContent).toContain('412');
    expect(buttonByText('保存标签')).toBeTruthy();

    // Accepted: the editor closes only now.
    onSaveTags.mockResolvedValueOnce(null);
    await click(buttonByText('保存标签'));
    expect(onSaveTags).toHaveBeenCalledTimes(2);
    expect(tagsInput()).toBeNull();
  });
});

describe('file reads: an older response never lands over a newer one', () => {
  it('drops the slow package.json read after the user switched to requirements.txt', async () => {
    const slow = deferred<FileView>();
    const fast = deferred<FileView>();
    vi.mocked(api.files.read).mockImplementation(((_projectId: string, path: string) => {
      if (path === 'package.json') return slow.promise;
      if (path === 'requirements.txt') return fast.promise;
      return Promise.resolve(fileView('README.md', ''));
    }) as never);

    renderRoot(renderModal({ project: project(), defaultTab: 'env' }));
    await flush();

    await click(buttonByText('package.json'));
    await click(buttonByText('requirements.txt'));

    await act(async () => {
      fast.resolve(fileView('requirements.txt', 'NEW CONTENT'));
    });
    await act(async () => {
      slow.resolve(fileView('package.json', 'OLD CONTENT'));
    });
    await flush();

    const textarea = container.querySelector('textarea')!;
    expect(textarea.value).toBe('NEW CONTENT');
    expect(container.textContent).not.toContain('OLD CONTENT');
  });
});

describe('deployment manager: the version draft survives a refusal', () => {
  it('keeps the label on 412 and clears it only after acceptance', async () => {
    vi.mocked(api.projects.targets).mockResolvedValue({ items: [targetView()] } as never);
    vi.mocked(api.projects.configVersions).mockResolvedValue({ items: [configVersion()] } as never);
    const onSubmitDeploy = vi.fn();
    onSubmitDeploy.mockResolvedValueOnce('目标已被其他会话修改（If-Match 不符，412）。');

    renderRoot(
      <DeploymentManagerView
        projects={[project()]}
        onSubmitDeploy={onSubmitDeploy as never}
        onHealthCheck={vi.fn(async () => {})}
        onRollback={vi.fn(async () => null)}
        onOpenWebPreview={() => {}}
        isLoading={false}
      />,
    );
    await flush();

    const versionInput = container.querySelector<HTMLInputElement>(
      'input[placeholder="例如 2026.09.14-1"]',
    )!;
    await act(async () => {
      setFieldValue(versionInput, 'v9.9.9');
    });

    await click(buttonByText('提交发布任务'));
    // Two-step confirmation: the first click only opens the confirm panel and
    // nothing has been sent yet.
    expect(container.textContent).toContain('确认敏感操作');
    expect(onSubmitDeploy).toHaveBeenCalledTimes(0);

    await click(buttonByText('确认提交发布'));
    expect(onSubmitDeploy).toHaveBeenCalledTimes(1);
    expect(versionInput.value).toBe('v9.9.9');
    expect(container.textContent).toContain('412');

    onSubmitDeploy.mockResolvedValueOnce(null);
    await click(buttonByText('提交发布任务'));
    await click(buttonByText('确认提交发布'));
    expect(onSubmitDeploy).toHaveBeenCalledTimes(2);
    expect(versionInput.value).toBe('');
  });
});
