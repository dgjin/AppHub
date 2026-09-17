/**
 * @vitest-environment jsdom
 *
 * AiAssistantModal against the real endpoint (P5-06).
 *
 * The panel posts one prompt to POST /api/v1/ai/explanations, attaching the
 * selected project and (optionally) one job; the server derives its own
 * minimal, redacted context. The panel renders only what the server returned
 * - answer text, trace id, truncation flag - frames the answer as untrusted
 * and non-executing, and shows provider failures (503/504/429) verbatim
 * instead of fabricating advice.
 */

import React, { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiError } from '../api/client';
import type { ExplanationView } from '../api/types';
import type { Project } from '../types';

vi.mock('../api/endpoints', () => ({
  api: {
    ai: {
      explain: vi.fn(),
    },
  },
}));

import { api } from '../api/endpoints';
import { AiAssistantModal, describeAiError } from './AiAssistantModal';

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
    tags: [],
    scripts: [],
    process: { status: 'idle' },
    detectedFiles: [],
    editVersion: 1,
    ...overrides,
  };
}

function explanation(overrides: Partial<ExplanationView> = {}): ExplanationView {
  return {
    projectId: '42',
    text: '来自服务端的建议：请检查最近一次任务日志中的错误行。',
    createdAt: '2026-09-15T08:00:00Z',
    traceId: 'trace-abc-123',
    contextTruncated: false,
    ...overrides,
  };
}

function apiError(status: number, code: string): ApiError {
  return new ApiError({
    kind: 'http',
    status,
    code,
    title: code,
    detail: 'server wording kept out of the panel',
  });
}

let container: HTMLDivElement;
let root: Root;

beforeEach(() => {
  // The module mock is one shared vi.fn for the whole file; vitest 4's restoreMocks only
  // restores spyOn spies, so call history must be cleared here or the final
  // "not called without a project" assertion would see earlier tests' calls.
  vi.clearAllMocks();
  container = document.createElement('div');
  document.body.appendChild(container);
  root = createRoot(container);
});

afterEach(async () => {
  await act(async () => {
    root.unmount();
  });
  container.remove();
});

async function render(props: Partial<React.ComponentProps<typeof AiAssistantModal>> = {}) {
  await act(async () => {
    root.render(
      <AiAssistantModal isOpen onClose={() => {}} selectedProject={project()} {...props} />,
    );
  });
  await flush();
}

function textarea(): HTMLTextAreaElement {
  const element = container.querySelector('textarea');
  if (!element) throw new Error('prompt textarea not found');
  return element;
}

function buttonByText(text: string): HTMLButtonElement {
  const match = Array.from(container.querySelectorAll('button')).find((b) =>
    (b.textContent ?? '').includes(text),
  );
  if (!match) {
    throw new Error(
      `button "${text}" not found; have: ${Array.from(container.querySelectorAll('button'))
        .map((b) => b.textContent)
        .join(' | ')}`,
    );
  }
  return match as HTMLButtonElement;
}

async function submitPrompt(value: string) {
  await act(async () => {
    const element = textarea();
    const setter = Object.getOwnPropertyDescriptor(
      window.HTMLTextAreaElement.prototype,
      'value',
    )!.set!;
    setter.call(element, value);
    element.dispatchEvent(new Event('input', { bubbles: true }));
  });
  await act(async () => {
    buttonByText('获取建议').click();
  });
  await flush();
}

describe('AiAssistantModal over POST /ai/explanations', () => {
  it('submits the project and the attached job, then renders the answer with its auditable trace id', async () => {
    vi.mocked(api.ai.explain).mockResolvedValue(explanation() as never);

    await render({ contextJobId: '77' });
    await submitPrompt('这个项目为什么启动失败？');

    expect(api.ai.explain).toHaveBeenCalledWith('42', '这个项目为什么启动失败？', '77');
    expect(container.textContent).toContain('来自服务端的建议：请检查最近一次任务日志中的错误行。');
    expect(container.textContent).toContain('trace-abc-123');
    expect(container.textContent).toContain('不可信文本');
    expect(container.textContent).toContain('不会自动执行任何命令、git 推送或部署');
    // The context was complete, so no truncation banner appears.
    expect(container.textContent).not.toContain('日志上下文已截断');
  });

  it('sends jobId only when a job is attached and states the derived context before submitting', async () => {
    vi.mocked(api.ai.explain).mockResolvedValue(explanation() as never);

    await render();
    expect(container.textContent).toContain('不含绝对路径、秘密或配置原文');
    expect(container.textContent).toContain('密钥仅保存在后端');
    expect(container.textContent).not.toContain('将附带任务');

    await submitPrompt('帮我看看');

    expect(api.ai.explain).toHaveBeenCalledWith('42', '帮我看看', null);
  });

  it('discloses a truncated log context instead of hiding the bound', async () => {
    vi.mocked(api.ai.explain).mockResolvedValue(
      explanation({ contextTruncated: true }) as never,
    );

    await render({ contextJobId: '77' });
    await submitPrompt('总结最近输出');

    expect(container.textContent).toContain('日志上下文已截断');
  });

  it('shows the honest unavailable wording on 503 and fabricates nothing', async () => {
    vi.mocked(api.ai.explain).mockRejectedValue(apiError(503, 'SERVICE_UNAVAILABLE'));

    await render();
    await submitPrompt('还在吗？');

    expect(container.textContent).toContain('AI 服务未配置或暂不可用');
    expect(container.textContent).toContain('不会返回虚构建议');
    expect(container.textContent).not.toContain('来自服务端的建议');
  });

  it('reports an upstream timeout as a timeout, not as advice', async () => {
    vi.mocked(api.ai.explain).mockRejectedValue(apiError(504, 'UPSTREAM_TIMEOUT'));

    await render();
    await submitPrompt('超时测试');

    expect(container.textContent).toContain('上游 AI 超时');
    expect(container.textContent).toContain('不会伪造结果');
  });

  it('names the two quota dimensions when the request is rate limited', async () => {
    vi.mocked(api.ai.explain).mockRejectedValue(apiError(429, 'RATE_LIMITED'));

    await render();
    await submitPrompt('配额测试');

    expect(container.textContent).toContain('已达到 AI 说明配额');
    expect(container.textContent).toContain('按用户与项目两个维度限制');
  });

  it('asks for a project instead of offering an unbound request', async () => {
    await render({ selectedProject: null });

    expect(container.textContent).toContain('请先选择一个项目');
    expect(container.querySelector('textarea')).toBeNull();
    expect(Array.from(container.querySelectorAll('button')).map((b) => b.textContent)).not.toContain(
      '获取建议',
    );
    expect(api.ai.explain).not.toHaveBeenCalled();
  });

  it('renders nothing while closed', async () => {
    await act(async () => {
      root.render(<AiAssistantModal isOpen={false} onClose={() => {}} selectedProject={project()} />);
    });

    expect(container.textContent).toBe('');
  });
});

describe('describeAiError', () => {
  it('keeps AI-specific statuses and falls back to shared wording for everything else', () => {
    expect(describeAiError(apiError(504, 'UPSTREAM_TIMEOUT'))).toContain('上游 AI 超时');
    expect(describeAiError(apiError(404, 'PROJECT_NOT_FOUND'))).toContain('对当前账户不可见');
    const network = new ApiError({
      kind: 'network',
      status: 0,
      code: 'NETWORK',
      title: 'network',
      detail: 'offline',
    });
    expect(describeAiError(network)).toContain('无法连接后端服务');
  });
});
