/**
 * Endpoint contract tests (src/api/endpoints.ts).
 *
 * Each task submission must carry an Idempotency-Key; aggregate edits must
 * carry the If-Match value they were read with; request bodies must contain
 * exactly the fields the frozen contract declares - no more, no less.
 */

import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ICON_MAX_BYTES, iconUploadContentType } from './endpoints';

type FetchMock = ReturnType<typeof vi.fn>;

function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function scriptedFetch(): FetchMock {
  const fn = vi.fn(async (input: RequestInfo | URL) => {
    const url = String(input);
    if (url === '/api/v1/auth/csrf') {
      return jsonResponse({ token: 'tok-1', headerName: 'X-CSRF-TOKEN' });
    }
    if (url.startsWith('/api/v1/jobs/')) {
      return jsonResponse({ jobId: '77', text: '', nextCursor: null, eof: true, truncated: false, returnedBytes: 0 });
    }
    if (url.includes('/files') && url.includes('?')) {
      return jsonResponse({ relativePath: 'x', content: '', etag: '"1"', editable: true });
    }
    if (url.startsWith('/api/v1/targets') || url.includes('/instances/') || url.endsWith('/deployments') || url.includes('/runs') || url.includes('/commands')) {
      return jsonResponse({ jobId: '9', status: 'QUEUED' }, 201);
    }
    return jsonResponse({});
  });
  vi.stubGlobal('fetch', fn);
  return fn;
}

/** Last fetch call as [url, init]. */
function lastCall(fetchMock: FetchMock): { url: string; init: RequestInit; headers: Record<string, string>; body: unknown } {
  const [url, init] = fetchMock.mock.calls.at(-1) as [string, RequestInit];
  return {
    url,
    init,
    headers: (init.headers ?? {}) as Record<string, string>,
    body: init.body === undefined ? undefined : JSON.parse(String(init.body)),
  };
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('deployments', () => {
  it('submit sends exactly {targetId, version, configVersionId} with If-Match and an idempotency key', async () => {
    const fetchMock = scriptedFetch();

    await api.deployments.submit('42', { targetId: '9', version: 'v1.2.3', configVersionId: '5' }, '"7"');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/deployments');
    expect(call.init.method).toBe('POST');
    expect(call.headers['If-Match']).toBe('"7"');
    expect(call.headers['Idempotency-Key']).toBeTruthy();
    expect(call.body).toEqual({ targetId: '9', version: 'v1.2.3', configVersionId: '5' });
  });

  it('list carries targetId and paging as a GET on the same history path', async () => {
    const fetchMock = scriptedFetch();

    await api.deployments.list('42', { targetId: '9', page: 0, size: 20 });

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/deployments?targetId=9&page=0&size=20');
    expect(call.init.method).toBe('GET');
    expect(call.body).toBeUndefined();
  });

  it('list without a query reads the first page without inventing parameters', async () => {
    const fetchMock = scriptedFetch();

    await api.deployments.list('42');

    expect(lastCall(fetchMock).url).toBe('/api/v1/projects/42/deployments');
  });
});

describe('targets', () => {
  it('rollback sends {releaseId} with the target If-Match and an idempotency key', async () => {
    const fetchMock = scriptedFetch();

    await api.targets.rollback('9', '123', '"4"');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/targets/9/rollbacks');
    expect(call.init.method).toBe('POST');
    expect(call.headers['If-Match']).toBe('"4"');
    expect(call.headers['Idempotency-Key']).toBeTruthy();
    expect(call.body).toEqual({ releaseId: '123' });
  });

  it('healthCheck is a bodyless POST with an idempotency key', async () => {
    const fetchMock = scriptedFetch();

    await api.targets.healthCheck('9');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/targets/9/health-checks');
    expect(call.init.method).toBe('POST');
    expect(call.headers['Idempotency-Key']).toBeTruthy();
    expect(call.body).toBeUndefined();
  });
});

describe('instances', () => {
  it('stop is a bodyless POST that names exactly one instance with an idempotency key', async () => {
    const fetchMock = scriptedFetch();

    await api.instances.stop('321');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/instances/321/stop');
    expect(call.init.method).toBe('POST');
    expect(call.headers['Idempotency-Key']).toBeTruthy();
    expect(call.body).toBeUndefined();
  });
});

describe('cleanup plans', () => {
  it('createPlan posts the whitelist targets without a version', async () => {
    const fetchMock = scriptedFetch();

    await api.cleanup.createPlan('42', ['node_modules', 'dist']);

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/cleanup-plans');
    expect(call.body).toEqual({ targets: ['node_modules', 'dist'] });
  });

  it('confirm posts the frozen planId + version with an idempotency key', async () => {
    const fetchMock = scriptedFetch();

    await api.cleanup.confirm('42', '7', '2');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/cleanups');
    expect(call.headers['Idempotency-Key']).toBeTruthy();
    expect(call.body).toEqual({ planId: '7', version: '2' });
  });
});

describe('files', () => {
  it('read passes relativePath as a query parameter', async () => {
    const fetchMock = scriptedFetch();

    await api.files.read('42', '.env.local');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/files?relativePath=.env.local');
    expect(call.init.method).toBe('GET');
  });

  it('write sends {relativePath, content} with the file If-Match', async () => {
    const fetchMock = scriptedFetch();

    await api.files.write('42', '.env.local', 'A=1', '"5"');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/files');
    expect(call.init.method).toBe('PUT');
    expect(call.headers['If-Match']).toBe('"5"');
    expect(call.body).toEqual({ relativePath: '.env.local', content: 'A=1' });
  });
});

describe('jobs', () => {
  it('runService posts to /runs with an idempotency key', async () => {
    const fetchMock = scriptedFetch();

    await api.jobs.runService('42', { scriptId: '3', parameters: {} });

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/runs');
    expect(call.headers['Idempotency-Key']).toBeTruthy();
    expect(call.body).toEqual({ scriptId: '3', parameters: {} });
  });

  it('runCommand posts to /commands with an idempotency key', async () => {
    const fetchMock = scriptedFetch();

    await api.jobs.runCommand('42', { scriptId: '4', scriptVersionId: '11', configVersionId: '5', parameters: { mode: 'x' } });

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/commands');
    expect(call.headers['Idempotency-Key']).toBeTruthy();
    expect(call.body).toEqual({ scriptId: '4', scriptVersionId: '11', configVersionId: '5', parameters: { mode: 'x' } });
  });

  it('logs omits the cursor parameter on the first read', async () => {
    const fetchMock = scriptedFetch();

    await api.jobs.logs('77');

    expect(lastCall(fetchMock).url).toBe('/api/v1/jobs/77/logs');
  });

  it('logs passes the cursor for continuation reads', async () => {
    const fetchMock = scriptedFetch();

    await api.jobs.logs('77', 'abc');

    expect(lastCall(fetchMock).url).toBe('/api/v1/jobs/77/logs?cursor=abc');
  });

  it('list passes only the declared query parameters', async () => {
    const fetchMock = scriptedFetch();

    await api.jobs.list({ projectId: '42', status: 'UNKNOWN', sort: 'id', direction: 'desc', page: 1, size: 20 });

    expect(lastCall(fetchMock).url).toBe(
      '/api/v1/jobs?projectId=42&status=UNKNOWN&sort=id&direction=desc&page=1&size=20',
    );
  });

  it('list without a query stays a bare GET on /jobs', async () => {
    const fetchMock = scriptedFetch();

    await api.jobs.list();

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/jobs');
    expect(call.init.method).toBe('GET');
  });

  it('get reads one exact task by id', async () => {
    const fetchMock = scriptedFetch();

    await api.jobs.get('77');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/jobs/77');
    expect(call.init.method).toBe('GET');
  });
});

describe('projects', () => {
  it('auth.me is a GET on /auth/me', async () => {
    const fetchMock = scriptedFetch();

    await api.auth.me();

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/auth/me');
    expect(call.init.method).toBe('GET');
  });

  it('setFavorite sends {favorite: true}', async () => {
    const fetchMock = scriptedFetch();

    await api.projects.setFavorite('42', true);

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/favorite');
    expect(call.init.method).toBe('PUT');
    expect(call.body).toEqual({ favorite: true });
  });

  it('setTags sends {tags} with the project If-Match', async () => {
    const fetchMock = scriptedFetch();

    await api.projects.setTags('42', ['ai', '核心'], '"6"');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/tags');
    expect(call.headers['If-Match']).toBe('"6"');
    expect(call.body).toEqual({ tags: ['ai', '核心'] });
  });

  it('savePortal sends the portal input with the portal If-Match', async () => {
    const fetchMock = scriptedFetch();

    await api.projects.savePortal(
      '42',
      {
        title: '门户名',
        description: null,
        category: 'frontend',
        iconType: null,
        externalUrl: 'http://localhost:5173',
        docUrl: null,
        published: true,
        badge: null,
        version: 3,
      },
      '"3"',
    );

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/portal');
    expect(call.init.method).toBe('PUT');
    expect(call.headers['If-Match']).toBe('"3"');
    expect((call.body as Record<string, unknown>).version).toBe(3);
  });

  it('archive is a POST with If-Match and no body', async () => {
    const fetchMock = scriptedFetch();

    await api.projects.archive('42', '"2"');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/archive');
    expect(call.init.method).toBe('POST');
    expect(call.headers['If-Match']).toBe('"2"');
    expect(call.body).toBeUndefined();
  });
});

describe('members', () => {
  it('members is a GET on /projects/{id}/members', async () => {
    const fetchMock = scriptedFetch();

    await api.projects.members('42');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/members');
    expect(call.init.method).toBe('GET');
  });

  it('setMember sends exactly {userId, projectRole, capabilities} with the project If-Match', async () => {
    const fetchMock = scriptedFetch();

    await api.projects.setMember(
      '42',
      { userId: '7', projectRole: 'OPERATOR', capabilities: ['SECRET_USE'] },
      '"11"',
    );

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/members');
    expect(call.init.method).toBe('PUT');
    expect(call.headers['If-Match']).toBe('"11"');
    expect(call.body).toEqual({ userId: '7', projectRole: 'OPERATOR', capabilities: ['SECRET_USE'] });
  });
});

describe('config versions', () => {
  it('list carries the required relativePath query parameter', async () => {
    const fetchMock = scriptedFetch();

    await api.projects.configVersions('42', '.env', 0, 100);

    expect(lastCall(fetchMock).url).toBe(
      '/api/v1/projects/42/config-versions?relativePath=.env&page=0&size=100',
    );
  });

  it('get reads one exact immutable version by id', async () => {
    const fetchMock = scriptedFetch();

    await api.projects.configVersion('42', '31');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/config-versions/31');
    expect(call.init.method).toBe('GET');
  });

  it('create posts exactly the CAS body and never a mask', async () => {
    const fetchMock = scriptedFetch();

    await api.projects.createConfigVersion('42', {
      relativePath: '.env',
      baseVersion: 3,
      fields: { APP_PORT: { op: 'set', value: 9090 } },
      secrets: { DB_PASSWORD: { op: 'keep' }, API_TOKEN: { op: 'delete' } },
    });

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/config-versions');
    expect(call.init.method).toBe('POST');
    expect(call.body).toEqual({
      relativePath: '.env',
      baseVersion: 3,
      fields: { APP_PORT: { op: 'set', value: 9090 } },
      secrets: { DB_PASSWORD: { op: 'keep' }, API_TOKEN: { op: 'delete' } },
    });
    expect(JSON.stringify(call.body)).not.toContain('****');
    expect(JSON.stringify(call.body)).not.toContain('•');
  });

  it('secrets list is a paged GET that only returns metadata', async () => {
    const fetchMock = scriptedFetch();

    await api.projects.secrets('42', 0, 100);

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/projects/42/secrets?page=0&size=100');
    expect(call.init.method).toBe('GET');
    expect(call.body).toBeUndefined();
  });
});

describe('roots', () => {
  it('list is a paged GET on /roots', async () => {
    const fetchMock = scriptedFetch();

    await api.roots.list();

    expect(lastCall(fetchMock).url).toBe('/api/v1/roots?page=0&size=50');
  });

  it('create sends exactly {name, path}', async () => {
    const fetchMock = scriptedFetch();

    await api.roots.create({ name: '工作区', path: '/Users/you/workspace' });

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/roots');
    expect(call.init.method).toBe('POST');
    expect(call.body).toEqual({ name: '工作区', path: '/Users/you/workspace' });
  });

  it('scan is a bodyless POST with an idempotency key', async () => {
    const fetchMock = scriptedFetch();

    await api.roots.scan('3');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/roots/3/scans');
    expect(call.init.method).toBe('POST');
    expect(call.headers['Idempotency-Key']).toBeTruthy();
    expect(call.body).toBeUndefined();
  });
});

describe('ai explanations', () => {
  it('explain sends exactly {projectId, prompt} - the frozen body has no jobId required and no version headers', async () => {
    const fetchMock = scriptedFetch();

    await api.ai.explain('42', '这个项目为什么启动失败？');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/ai/explanations');
    expect(call.init.method).toBe('POST');
    expect(call.body).toEqual({ projectId: '42', prompt: '这个项目为什么启动失败？' });
    // The contract declares neither an idempotency key nor a concurrency precondition.
    expect(call.headers['Idempotency-Key']).toBeUndefined();
    expect(call.headers['If-Match']).toBeUndefined();
  });

  it('explain attaches jobId only when one is provided', async () => {
    const fetchMock = scriptedFetch();

    await api.ai.explain('42', '这条日志为什么失败？', '77');

    const call = lastCall(fetchMock);
    expect(call.body).toEqual({ projectId: '42', prompt: '这条日志为什么失败？', jobId: '77' });
  });
});

describe('portal custom apps', () => {
  it('list pages the shared registry and omits an absent category', async () => {
    const fetchMock = scriptedFetch();

    await api.portal.customApps.list(undefined, 0, 100);
    expect(lastCall(fetchMock).url).toBe('/api/v1/portal/custom-apps?page=0&size=100');

    await api.portal.customApps.list('Ops', 0, 100);
    expect(lastCall(fetchMock).url).toBe('/api/v1/portal/custom-apps?category=Ops&page=0&size=100');
  });

  it('create posts exactly the registry body - no version, no icon endpoint fields', async () => {
    const fetchMock = scriptedFetch();

    await api.portal.customApps.create({
      name: '订单中心控制台',
      description: '面向运营的订单查询与处理入口。',
      url: 'https://orders.example.com/',
      category: 'Ops',
      iconType: 'URL',
      iconUrl: 'https://cdn.example.com/orders.png',
    });

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/portal/custom-apps');
    expect(call.init.method).toBe('POST');
    expect(call.body).toEqual({
      name: '订单中心控制台',
      description: '面向运营的订单查询与处理入口。',
      url: 'https://orders.example.com/',
      category: 'Ops',
      iconType: 'URL',
      iconUrl: 'https://cdn.example.com/orders.png',
    });
  });

  it('create never declares UPLOAD - the contract only produces it through the icon endpoint', async () => {
    const fetchMock = scriptedFetch();

    await api.portal.customApps.create({
      name: '数据看板',
      description: '只描述元数据，图标字节由上传端点负责。',
      url: 'https://dash.example.com/',
    });

    const call = lastCall(fetchMock);
    const body = call.body as Record<string, unknown>;
    expect('iconType' in body).toBe(false);
    expect('iconUrl' in body).toBe(false);
    expect(JSON.stringify(body)).not.toContain('UPLOAD');
  });

  it('update carries the read version in the body and as the strong If-Match header', async () => {
    const fetchMock = scriptedFetch();

    await api.portal.customApps.update(
      '9',
      { name: 'n', description: 'd', url: 'https://x.example.com/', category: 'Ops', iconType: 'URL', iconUrl: 'https://cdn.example.com/i.png' },
      3,
      '"3"',
    );

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/portal/custom-apps/9');
    expect(call.init.method).toBe('PUT');
    expect(call.headers['If-Match']).toBe('"3"');
    expect(call.body).toEqual({
      name: 'n',
      description: 'd',
      url: 'https://x.example.com/',
      category: 'Ops',
      iconType: 'URL',
      iconUrl: 'https://cdn.example.com/i.png',
      version: 3,
    });
  });

  it('update that keeps the current icon sends no icon fields at all (an omitted iconType preserves state)', async () => {
    const fetchMock = scriptedFetch();

    await api.portal.customApps.update(
      '9',
      { name: 'n', description: 'd', url: 'https://x.example.com/' },
      3,
      '"3"',
    );

    const body = lastCall(fetchMock).body as Record<string, unknown>;
    expect(body).toEqual({ name: 'n', description: 'd', url: 'https://x.example.com/', version: 3 });
    expect('iconType' in body).toBe(false);
    expect('iconUrl' in body).toBe(false);
  });

  it('remove is a physical DELETE whose only precondition is the read If-Match', async () => {
    const fetchMock = scriptedFetch();

    await api.portal.customApps.remove('9', '"4"');

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/portal/custom-apps/9');
    expect(call.init.method).toBe('DELETE');
    expect(call.headers['If-Match']).toBe('"4"');
    expect(call.body).toBeUndefined();
  });

  it('uploadIcon sends raw bytes under the declared media type with the fresh If-Match', async () => {
    const fetchMock = scriptedFetch();
    const bytes = new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]);

    await api.portal.customApps.uploadIcon('9', new Blob([bytes], { type: 'image/png' }), 'image/png', '"5"');

    const [url, init] = fetchMock.mock.calls.at(-1) as [string, RequestInit];
    expect(url).toBe('/api/v1/portal/custom-apps/9/icon');
    expect(init.method).toBe('PUT');
    const headers = init.headers as Record<string, string>;
    expect(headers['Content-Type']).toBe('image/png');
    expect(headers['If-Match']).toBe('"5"');
    // The body is raw image bytes, never a JSON envelope.
    expect(init.body).toBeInstanceOf(Blob);
    expect((init.body as Blob).size).toBe(bytes.length);
  });

  it('iconPath pins the version query so a replaced icon is re-read (responses are no-store)', () => {
    expect(api.portal.customApps.iconPath('9', 6)).toBe('/api/v1/portal/custom-apps/9/icon?v=6');
  });
});

describe('portal visits, likes and interactions', () => {
  it('interactions is a plain GET on the caller-scoped aggregate path', async () => {
    const fetchMock = scriptedFetch();

    await api.portal.interactions();

    const call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/portal/interactions');
    expect(call.init.method).toBe('GET');
    expect(call.body).toBeUndefined();
    expect(call.headers['If-Match']).toBeUndefined();
  });

  it('visit rows are bodyless POSTs on the matching target-kind path, without an idempotency key', async () => {
    const fetchMock = scriptedFetch();

    await api.portal.recordProjectVisit('42');
    let call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/portal/visits/projects/42');
    expect(call.init.method).toBe('POST');
    expect(call.body).toBeUndefined();
    expect(call.headers['Idempotency-Key']).toBeUndefined();

    await api.portal.recordCustomAppVisit('9');
    call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/portal/visits/custom-apps/9');
    expect(call.init.method).toBe('POST');
    expect(call.body).toBeUndefined();
  });

  it('likes are idempotent PUTs carrying exactly {liked} and no version precondition', async () => {
    const fetchMock = scriptedFetch();

    await api.portal.setProjectLike('42', true);
    let call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/portal/likes/projects/42');
    expect(call.init.method).toBe('PUT');
    expect(call.body).toEqual({ liked: true });
    expect(call.headers['If-Match']).toBeUndefined();

    await api.portal.setCustomAppLike('9', false);
    call = lastCall(fetchMock);
    expect(call.url).toBe('/api/v1/portal/likes/custom-apps/9');
    expect(call.init.method).toBe('PUT');
    expect(call.body).toEqual({ liked: false });
  });
});

describe('icon upload content types', () => {
  it('maps the five contract extensions and rejects everything else', () => {
    expect(iconUploadContentType(new File([], 'icon.png'))).toBe('image/png');
    expect(iconUploadContentType(new File([], 'icon.JPG'))).toBe('image/jpeg');
    expect(iconUploadContentType(new File([], 'icon.jpeg'))).toBe('image/jpeg');
    expect(iconUploadContentType(new File([], 'icon.gif'))).toBe('image/gif');
    expect(iconUploadContentType(new File([], 'icon.webp'))).toBe('image/webp');
    expect(iconUploadContentType(new File([], 'icon.ico'))).toBe('image/x-icon');
    // SVG and non-image files never reach the icon endpoint.
    expect(iconUploadContentType(new File([], 'icon.svg'))).toBeNull();
    expect(iconUploadContentType(new File([], 'notes.txt'))).toBeNull();
    expect(iconUploadContentType(new File([], 'no-extension'))).toBeNull();
  });

  it('ICON_MAX_BYTES matches the contract 512 KiB bound', () => {
    expect(ICON_MAX_BYTES).toBe(512 * 1024);
  });
});
