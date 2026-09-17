/**
 * @vitest-environment jsdom
 *
 * Hand-registration form contract (src/components/CustomAppFormModal.tsx).
 *
 * These lock the browser-side rules that mirror the frozen contract:
 *
 * - an incomplete draft is refused inline before any submit call;
 * - UPLOAD is never declared in the body: the picked File travels as a second
 *   value and a mode switch away from UPLOAD drops it;
 * - edit mode preserves a stored upload when no new file is picked (the
 *   omitted iconType is the contract's keep-state semantics);
 * - a refused save keeps the draft and the failure inline; only an accepted
 *   save or delete closes the form;
 * - deletion takes a two-step confirmation.
 */

import React, { act } from 'react';
import { createRoot, type Root } from 'react-dom/client';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { CustomApp } from '../api/types';
import { CustomAppFormModal, type CustomAppFormValues } from './CustomAppFormModal';

(globalThis as unknown as { IS_REACT_ACT_ENVIRONMENT: boolean }).IS_REACT_ACT_ENVIRONMENT = true;

const flush = async () => {
  await act(async () => {});
};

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

function fieldByPlaceholder(placeholder: string): HTMLInputElement | HTMLTextAreaElement {
  const el = container.querySelector<HTMLInputElement | HTMLTextAreaElement>(
    `[placeholder="${placeholder}"]`,
  );
  if (!el) {
    throw new Error(`field "${placeholder}" not found`);
  }
  return el;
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

/**
 * Dispatches the form submit event directly: jsdom does not run the browser's
 * interactive validation, and these tests need to exercise the component's own
 * refusal rules, not the native `required` attributes.
 */
async function submitForm() {
  const form = container.querySelector('form');
  if (!form) {
    throw new Error('form not found');
  }
  await act(async () => {
    form.dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
  });
}

async function pickFile(file: File) {
  const input = container.querySelector<HTMLInputElement>('input[type="file"]');
  if (!input) {
    throw new Error('file input not found');
  }
  Object.defineProperty(input, 'files', { value: [file], configurable: true });
  await act(async () => {
    input.dispatchEvent(new Event('change', { bubbles: true }));
  });
}

const NAME = '例如: 订单中心控制台';
const DESCRIPTION = '简述该应用的用途、面向的使用者与主要内容...';
const URL_FIELD = 'https://orders.example.com/';

async function fillRequiredFields() {
  await act(async () => {
    setFieldValue(fieldByPlaceholder(NAME), '订单中心控制台');
    setFieldValue(fieldByPlaceholder(DESCRIPTION), '运营订单处理入口。');
    setFieldValue(fieldByPlaceholder(URL_FIELD), 'https://orders.example.com/');
  });
}

type SubmitFn = (values: CustomAppFormValues, iconFile: File | null) => Promise<string | null>;

function renderModal(props: {
  app?: CustomApp | null;
  onSubmit?: SubmitFn;
  onDelete?: (app: CustomApp) => Promise<string | null>;
  onClose?: () => void;
}) {
  const defaultSubmit: SubmitFn = async () => null;
  const onSubmitImpl: SubmitFn = props.onSubmit ?? defaultSubmit;
  const onSubmit = vi.fn(onSubmitImpl);
  const onClose = vi.fn(props.onClose ?? (() => {}));
  act(() => {
    root.render(
      <CustomAppFormModal
        isOpen={true}
        onClose={onClose}
        app={props.app ?? null}
        onSubmit={onSubmit}
        onDelete={props.onDelete}
      />,
    );
  });
  return { onSubmit, onClose };
}

describe('register mode', () => {
  it('defaults to AUTO, submits the trimmed draft and closes only on acceptance', async () => {
    const { onSubmit, onClose } = renderModal({ app: null });
    await flush();

    await act(async () => {
      setFieldValue(fieldByPlaceholder(NAME), '  订单中心控制台  ');
      setFieldValue(fieldByPlaceholder(DESCRIPTION), '  运营订单处理入口。  ');
      setFieldValue(fieldByPlaceholder(URL_FIELD), '  https://orders.example.com/  ');
      setFieldValue(fieldByPlaceholder('例如: Ops'), ' Ops ');
    });
    await submitForm();

    expect(onSubmit).toHaveBeenCalledTimes(1);
    expect(onSubmit.mock.calls[0][0]).toEqual({
      name: '订单中心控制台',
      description: '运营订单处理入口。',
      url: 'https://orders.example.com/',
      category: 'Ops',
      iconMode: 'AUTO',
      iconUrl: '',
    });
    expect(onSubmit.mock.calls[0][1]).toBeNull();
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('refuses an incomplete draft inline and never calls onSubmit', async () => {
    const { onSubmit } = renderModal({ app: null });
    await flush();

    await submitForm();
    expect(container.textContent).toContain('请填写应用名称。');

    await act(async () => setFieldValue(fieldByPlaceholder(NAME), '订单中心控制台'));
    await submitForm();
    expect(container.textContent).toContain('请填写应用说明。');

    await act(async () => setFieldValue(fieldByPlaceholder(DESCRIPTION), '运营订单处理入口。'));
    await submitForm();
    expect(container.textContent).toContain('请填写访问地址');

    await act(async () => setFieldValue(fieldByPlaceholder(URL_FIELD), 'https://orders.example.com/'));

    // URL icon mode without a link is refused; UPLOAD without a file is refused.
    await click(buttonByText('图标链接'));
    await submitForm();
    expect(container.textContent).toContain('必须填写图标地址');

    await click(buttonByText('上传图片'));
    await submitForm();
    expect(container.textContent).toContain('请选择要上传的图标文件');

    expect(onSubmit).not.toHaveBeenCalled();
  });

  it('URL icon mode requires the link and passes it as iconUrl', async () => {
    const { onSubmit } = renderModal({ app: null });
    await flush();
    await fillRequiredFields();

    await click(buttonByText('图标链接'));
    await act(async () => {
      setFieldValue(fieldByPlaceholder('https://cdn.example.com/icon.png'), 'https://cdn.example.com/orders.png');
    });
    await submitForm();

    expect(onSubmit).toHaveBeenCalledTimes(1);
    expect(onSubmit.mock.calls[0][0].iconMode).toBe('URL');
    expect(onSubmit.mock.calls[0][0].iconUrl).toBe('https://cdn.example.com/orders.png');
  });
});

describe('upload mode', () => {
  it('refuses a wrong file type and an oversized file inline', async () => {
    const { onSubmit } = renderModal({ app: null });
    await flush();
    await fillRequiredFields();
    await click(buttonByText('上传图片'));

    await pickFile(new File([new Uint8Array([1])], 'logo.svg'));
    expect(container.textContent).toContain('图标仅支持 PNG、JPEG、WEBP、GIF 或 ICO 文件。');

    await pickFile(new File([new Uint8Array(512 * 1024 + 1)], 'big.png'));
    expect(container.textContent).toContain('不得超过 512 KiB');

    // No accepted file exists, so UPLOAD cannot be submitted on create.
    await submitForm();
    expect(container.textContent).toContain('请选择要上传的图标文件');
    expect(onSubmit).not.toHaveBeenCalled();
  });

  it('passes the picked File as a second value and drops it when the mode switches away', async () => {
    const { onSubmit } = renderModal({ app: null });
    await flush();
    await fillRequiredFields();
    await click(buttonByText('上传图片'));

    const picked = new File([new Uint8Array([0x89, 0x50, 0x4e, 0x47])], 'icon.png');
    await pickFile(picked);
    expect(container.textContent).toContain('已选择 icon.png');

    await submitForm();
    expect(onSubmit).toHaveBeenCalledTimes(1);
    expect(onSubmit.mock.calls[0][0].iconMode).toBe('UPLOAD');
    expect(onSubmit.mock.calls[0][1]).toBe(picked);

    // Switching to AUTO makes the leftover pick irrelevant: no upload request.
    await click(buttonByText('自动图标'));
    await submitForm();
    expect(onSubmit).toHaveBeenCalledTimes(2);
    expect(onSubmit.mock.calls[1][0].iconMode).toBe('AUTO');
    expect(onSubmit.mock.calls[1][1]).toBeNull();
  });
});

describe('edit mode', () => {
  it('prefills the entry and keeps a stored upload when no new file is picked', async () => {
    const app = customApp({ iconType: 'UPLOAD', iconUrl: null });
    const { onSubmit } = renderModal({ app });
    await flush();

    // UPLOAD starts selected and states that the current bytes are kept.
    expect(container.textContent).toContain('保留当前已上传的图标');

    await submitForm();
    expect(onSubmit).toHaveBeenCalledTimes(1);
    expect(onSubmit.mock.calls[0][0].iconMode).toBe('UPLOAD');
    expect(onSubmit.mock.calls[0][1]).toBeNull();
  });

  it('an explicit switch to URL requires the link before it can be saved', async () => {
    const app = customApp({ iconType: 'UPLOAD', iconUrl: null });
    const { onSubmit } = renderModal({ app });
    await flush();

    await click(buttonByText('图标链接'));
    await submitForm();
    expect(container.textContent).toContain('必须填写图标地址');
    expect(onSubmit).not.toHaveBeenCalled();

    await act(async () => {
      setFieldValue(fieldByPlaceholder('https://cdn.example.com/icon.png'), 'https://cdn.example.com/orders.png');
    });
    await submitForm();
    expect(onSubmit.mock.calls[0][0].iconMode).toBe('URL');
    expect(onSubmit.mock.calls[0][0].iconUrl).toBe('https://cdn.example.com/orders.png');
  });

  it('a refused save keeps the draft and the failure inline; acceptance closes', async () => {
    const onSubmit = vi.fn<(values: CustomAppFormValues, file: File | null) => Promise<string | null>>();
    onSubmit.mockResolvedValueOnce('应用已被其他会话修改（If-Match 不符，412）。');
    const onClose = vi.fn();
    renderModal({ app: customApp(), onSubmit, onClose });
    await flush();

    await act(async () => {
      setFieldValue(fieldByPlaceholder(NAME), '订单中心控制台 v2');
    });
    await submitForm();

    expect(container.textContent).toContain('412');
    expect(fieldByPlaceholder(NAME)).not.toBeNull();
    expect((fieldByPlaceholder(NAME) as HTMLInputElement).value).toBe('订单中心控制台 v2');
    expect(onClose).not.toHaveBeenCalled();

    onSubmit.mockResolvedValueOnce(null);
    await submitForm();
    expect(onClose).toHaveBeenCalledTimes(1);
  });
});

describe('delete', () => {
  it('takes a two-step confirmation and closes only after an accepted delete', async () => {
    const onDelete = vi.fn<(app: CustomApp) => Promise<string | null>>(async () => null);
    const onClose = vi.fn();
    renderModal({ app: customApp(), onDelete, onClose });
    await flush();

    await click(buttonByText('删除应用'));
    expect(onDelete).not.toHaveBeenCalled();
    expect(container.textContent).toContain('确认删除');

    await click(buttonByText('确认删除'));
    expect(onDelete).toHaveBeenCalledTimes(1);
    expect(onDelete.mock.calls[0][0]).toMatchObject({ id: '9' });
    expect(onClose).toHaveBeenCalledTimes(1);
  });

  it('a refused delete keeps the form open with the failure inline', async () => {
    const onDelete = vi.fn(async () => '该条目已被其他会话修改（If-Match 不符，412）。');
    const onClose = vi.fn();
    renderModal({ app: customApp(), onDelete, onClose });
    await flush();

    await click(buttonByText('删除应用'));
    await click(buttonByText('确认删除'));

    expect(container.textContent).toContain('412');
    expect(onClose).not.toHaveBeenCalled();
  });
});
