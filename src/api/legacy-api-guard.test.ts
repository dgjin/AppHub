/**
 * Legacy-API guard tests.
 *
 * P5-01's core promise: the browser request surface is exactly /api/v1 through
 * the same-origin Vite proxy - no frame, iframe or fetch may target the legacy
 * Express API (port 3000) or any pre-migration endpoint path. These scans are
 * source-level on purpose: they fail the moment such a call is re-introduced,
 * even if no unit test exercises that component yet.
 */

import { readFileSync, readdirSync, statSync } from 'node:fs';
import { join, relative } from 'node:path';
import { describe, expect, it } from 'vitest';

const ROOT = process.cwd();
const SRC = join(ROOT, 'src');

function walk(dir: string): string[] {
  const files: string[] = [];
  for (const entry of readdirSync(dir)) {
    const full = join(dir, entry);
    if (statSync(full).isDirectory()) {
      files.push(...walk(full));
    } else {
      files.push(full);
    }
  }
  return files;
}

/** All browser TypeScript sources, excluding the tests themselves. */
const sourceFiles = walk(SRC)
  .filter((file) => /\.(ts|tsx)$/.test(file))
  .filter((file) => !/\.test\.(ts|tsx)$/.test(file));

function read(file: string): string {
  return readFileSync(file, 'utf8');
}

function offendingLines(file: string, pattern: RegExp): string[] {
  return read(file)
    .split('\n')
    .map((line, index) => ({ line, no: index + 1 }))
    .filter(({ line }) => pattern.test(line))
    .map(({ line, no }) => `${relative(ROOT, file)}:${no}: ${line.trim()}`);
}

describe('the browser only speaks /api/v1', () => {
  it('no source file references the legacy Express dev server (port 3000)', () => {
    const offenders: string[] = [];
    for (const file of sourceFiles) {
      offenders.push(...offendingLines(file, /localhost:3000|127\.0\.0\.1:3000|:3000\b/));
    }
    const html = offendingLines(join(ROOT, 'index.html'), /localhost:3000|127\.0\.0\.1:3000|:3000\b/);
    expect([...offenders, ...html]).toEqual([]);
  });

  it('no quoted string requests a pre-migration /api path (only /api/v1 exists)', () => {
    const offenders: string[] = [];
    for (const file of sourceFiles) {
      offenders.push(...offendingLines(file, /['"`]\/api\/(?!v1(?![0-9A-Za-z]))/));
    }
    expect(offenders).toEqual([]);
  });

  it('fetch is called from exactly one module: src/api/client.ts', () => {
    const callers = sourceFiles
      .filter((file) => /(^|[^.\w])fetch\(/.test(read(file)))
      .map((file) => relative(ROOT, file));
    expect(callers).toEqual(['src/api/client.ts']);
  });

  it('client.ts builds relative /api/v1 paths only (no absolute URL escapes)', () => {
    const client = read(join(SRC, 'api', 'client.ts'));
    expect(client).toContain("export const API_BASE = '/api/v1';");
    expect(client).not.toMatch(/https?:\/\//);
  });

  it('the deleted legacy PathScannerModal stays deleted', () => {
    expect(() => statSync(join(SRC, 'components', 'PathScannerModal.tsx'))).toThrow();
  });

  it('no browser module imports the legacy express server', () => {
    const offenders: string[] = [];
    for (const file of sourceFiles) {
      offenders.push(...offendingLines(file, /from ['"]express['"]|require\(['"]express['"]\)/));
    }
    expect(offenders).toEqual([]);
  });
});

describe('the same-origin proxy is declared in vite.config.ts', () => {
  const viteConfig = read(join(ROOT, 'vite.config.ts'));

  it("proxies '/api/v1' to the local Spring backend", () => {
    expect(viteConfig).toContain("'/api/v1'");
    expect(viteConfig).toContain('http://127.0.0.1:8081');
  });

  it('keeps changeOrigin false and never proxies the legacy port', () => {
    expect(viteConfig).toContain('changeOrigin: false');
    expect(viteConfig).not.toMatch(/:3000\b/);
  });
});
