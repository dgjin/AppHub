/**
 * @vitest-environment jsdom
 *
 * Portal surface integration (src/components/PortalView.tsx).
 *
 * The portal renders two kinds of entries on one grid - project apps and
 * hand-registered custom apps - and every visit/like counter must come from
 * the server-recorded interactions the caller passed in. These tests lock:
 *
 * - hand-registered cards show name/description/url/category and the real
 *   visit count, and never invent numbers when no interaction row exists;
 * - opening an entry records a visit through the matching target kind and
 *   hand-registered apps open their published address in a new tab;
 * - the like button issues the idempotent assignment for the right target;
 * - ADMIN-only entries (register toolbar button, edit pencil) appear only for
 *   ADMIN callers;
 * - search narrows both lists and the empty state is only claimed when both
 *   are genuinely empty.
 */

import React, { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { CustomApp, PortalInteraction } from '../api/types';
import type { Project } from '../types';
import { PortalView } from './PortalView';

(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const flush = async () => {
  await act(async () => {});
};

function project(overrides: Partial<Project> = {}): Project {
  return {
    id: '42',
    name: '示例项目',
    path: 'demo',
    ecosystem: 'nodejs',
    tags: [],
    scripts: [],
    process: { status: 'idle' },
    detectedFiles: [],
    ...overrides,
  };
}

function customApp(overrides: Partial<CustomApp> = {}): CustomApp {
  return {
    id: '9',
    name: '订单中心控制台',
    description: '面向运营的订单查询与处理入口。',
    url: 'https://orders.example.com/',
    category: 'Ops',
    iconType: 'AUTO',
    iconUrl: null,
    version: 3,
    createdBy: '1',
    createdAt: '2026-09-16T00:00:00Z',
    updatedAt: '2026-09-16T00:00:00Z',
    ...overrides,
  };
}

function interaction(overrides: Partial<PortalInteraction> = {}): PortalInteraction {
  return {
    targetKind: 'CUSTOM_APP',
    targetId: '9',
    likeCount: 0,
    likedByMe: false,
    visitCount: 0,
    myVisitCount: 0,
    myLastVisitedAt: null,
    ...overrides,
  };
}

let container: HTMLDivElement;
let root: Root;

beforeEach(() => {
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

function setFieldValue(field: HTMLInputElement, value: string) {
  const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value')!.set!;
  setter.call(field, value);
  field.dispatchEvent(new Event('input', { bubbles: true }));
}

async function click(element: HTMLElement) {
  await act(async () => {
    element.click();
  });
}

function renderPortal(props: {
  projects?: Project[];
  customApps?: CustomApp[];
  interactions?: PortalInteraction[];
  isAdmin?: boolean;
}) {
  const handlers = {
    onOpenWebPreview: vi.fn(),
    onToggleFavorite: vi.fn(),
    onToggleLike: vi.fn(),
    onRecordVisit: vi.fn(),
    onAddCustomApp: vi.fn(),
    onEditCustomApp: vi.fn(),
  };
  act(() => {
    root.render(
      <PortalView
        projects={props.projects ?? []}
        customApps={props.customApps ?? []}
        interactions={props.interactions ?? []}
        isAdmin={props.isAdmin ?? false}
        onOpenWebPreview={handlers.onOpenWebPreview}
        onToggleFavorite={handlers.onToggleFavorite}
        onToggleLike={handlers.onToggleLike}
        onRecordVisit={handlers.onRecordVisit}
        onAddCustomApp={handlers.onAddCustomApp}
        onEditCustomApp={handlers.onEditCustomApp}
      />,
    );
  });
  return handlers;
}

describe('hand-registered app cards', () => {
  it('render the entry metadata and the real server-recorded counters', async () => {
    renderPortal({
      customApps: [customApp()],
      interactions: [
        interaction({
          targetKind: 'CUSTOM_APP',
          targetId: '9',
          likeCount: 2,
          likedByMe: false,
          visitCount: 5,
          myVisitCount: 2,
          myLastVisitedAt: '2026-09-16T08:00:00Z',
        }),
      ],
    });
    await flush();

    expect(container.textContent).toContain('订单中心控制台');
    expect(container.textContent).toContain('面向运营的订单查询与处理入口。');
    expect(container.textContent).toContain('https://orders.example.com/');
    expect(container.textContent).toContain('Ops');
    expect(container.textContent).toContain('手工登记');
    expect(container.textContent).toContain('5 次访问');
    // The like counter renders the real total, not a fabricated one.
    expect(container.textContent).toContain('2');
    // The header counts project entries and hand-registered apps together.
    expect(container.textContent).toContain('已收录应用');
    expect(buttonByText('全部应用').textContent).toContain('1');
  });

  it('never invent counters for an entry with no interaction row', async () => {
    renderPortal({ customApps: [customApp()] });
    await flush();

    expect(container.textContent).toContain('订单中心控制台');
    expect(container.textContent).not.toContain('次访问');
  });

  it('opening an entry records a visit and opens the published address in a new tab', async () => {
    const openSpy = vi.spyOn(window, 'open').mockReturnValue(null);
    const handlers = renderPortal({ customApps: [customApp()] });
    await flush();

    await click(buttonByText('进入应用'));

    expect(handlers.onRecordVisit).toHaveBeenCalledTimes(1);
    expect(handlers.onRecordVisit).toHaveBeenCalledWith('CUSTOM_APP', '9');
    expect(openSpy).toHaveBeenCalledWith('https://orders.example.com/', '_blank', 'noopener,noreferrer');
  });

  it('the like button issues the idempotent assignment for the custom app', async () => {
    const handlers = renderPortal({
      customApps: [customApp()],
      interactions: [interaction({ targetKind: 'CUSTOM_APP', targetId: '9', likeCount: 4 })],
    });
    await flush();

    await click(container.querySelector('button[title="为该应用点赞"]')!);
    expect(handlers.onToggleLike).toHaveBeenCalledWith('CUSTOM_APP', '9', true);
  });
});

describe('admin-only entries', () => {
  it('hides the register toolbar and the edit pencil from non-admin callers', async () => {
    renderPortal({ customApps: [customApp()], isAdmin: false });
    await flush();

    expect(buttons().some((b) => (b.textContent ?? '').includes('手工添加应用'))).toBe(false);
    expect(container.querySelector('button[title^="编辑该门户条目"]')).toBeNull();
  });

  it('shows the register toolbar and the edit pencil for ADMIN callers', async () => {
    const handlers = renderPortal({ customApps: [customApp()], isAdmin: true });
    await flush();

    await click(buttonByText('手工添加应用'));
    expect(handlers.onAddCustomApp).toHaveBeenCalledTimes(1);

    await click(container.querySelector('button[title^="编辑该门户条目"]') as HTMLButtonElement);
    expect(handlers.onEditCustomApp).toHaveBeenCalledTimes(1);
    expect(handlers.onEditCustomApp).toHaveBeenCalledWith(expect.objectContaining({ id: '9' }));
  });
});

describe('project cards share the same interaction surface', () => {
  it('show the real visit count and record a visit when the app is entered', async () => {
    const handlers = renderPortal({
      projects: [project()],
      interactions: [
        interaction({
          targetKind: 'PROJECT',
          targetId: '42',
          likeCount: 1,
          likedByMe: true,
          visitCount: 7,
          myVisitCount: 3,
          myLastVisitedAt: '2026-09-16T09:00:00Z',
        }),
      ],
    });
    await flush();

    expect(container.textContent).toContain('7 次访问');

    await click(buttonByText('进入应用'));
    expect(handlers.onRecordVisit).toHaveBeenCalledWith('PROJECT', '42');
    expect(handlers.onOpenWebPreview).toHaveBeenCalledWith(expect.objectContaining({ id: '42' }));
  });

  it('the like button issues the idempotent assignment for the project', async () => {
    const handlers = renderPortal({
      projects: [project()],
      interactions: [
        interaction({ targetKind: 'PROJECT', targetId: '42', likeCount: 1, likedByMe: true }),
      ],
    });
    await flush();

    await click(container.querySelector('button[title="取消点赞"]')!);
    expect(handlers.onToggleLike).toHaveBeenCalledWith('PROJECT', '42', false);
  });
});

describe('search and empty states', () => {
  it('narrows both lists with one query', async () => {
    renderPortal({
      projects: [project({ name: '示例项目' })],
      customApps: [customApp()],
    });
    await flush();

    const search = container.querySelector<HTMLInputElement>(
      'input[placeholder="搜索您想要使用的应用、工具或平台..."]',
    )!;

    // Grid-scoped markers: the project card is the draggable one, and the
    // hand-registered card is the only place rendering its published address as
    // a link. (Name/chip text also appears in the welcome guide, the history
    // panel and the footer hint, which intentionally keep showing the full
    // recommendation set outside the grid.)
    const gridMarkers = () =>
      `${container.querySelectorAll('[draggable="true"]').length}/${
        container.querySelectorAll('a[href="https://orders.example.com/"]').length
      }`;
    expect(gridMarkers()).toBe('1/1');

    await act(async () => {
      setFieldValue(search, '订单中心');
    });

    // The project card leaves the grid; the matching custom app card stays.
    expect(gridMarkers()).toBe('0/1');

    await act(async () => {
      setFieldValue(search, 'zzz-nothing-matches');
    });
    expect(container.textContent).toContain('未找到匹配的应用');
    expect(gridMarkers()).toBe('0/0');
  });

  it('only claims an empty portal when there is nothing at all to show', async () => {
    renderPortal({ projects: [], customApps: [] });
    await flush();
    expect(container.textContent).toContain('门户暂无已发布应用');

    renderPortal({ projects: [], customApps: [customApp()] });
    await flush();
    expect(container.textContent).not.toContain('门户暂无已发布应用');
    expect(container.textContent).toContain('订单中心控制台');
  });
});
