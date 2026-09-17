/**
 * Overlay layer contract (P5-05).
 *
 * The toast is the only feedback channel for submissions that start inside the
 * project modal (publish, rollback, health check, cleanup confirmation). While
 * it shared the modal's z-50 layer - and the modal comes later in the DOM - the
 * toast was painted underneath the overlay, so an accepted submission produced
 * no visible feedback at all (confirmed on the real stack with
 * document.elementFromPoint returning the overlay at the toast's centre).
 *
 * The guard keeps the ordering semantic: the toast layer must outrank the
 * modal overlay layer, whatever numbers are chosen.
 */

import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';

const ROOT = process.cwd();

function read(relativePath: string): string {
  return readFileSync(join(ROOT, relativePath), 'utf8');
}

function zLayer(source: string, pattern: RegExp, label: string): number {
  const match = source.match(pattern);
  if (!match) throw new Error(`${label} layer not found`);
  return Number(match[1]);
}

describe('overlay z layers', () => {
  it('the toast outranks the modal overlay', () => {
    const toastZ = zLayer(
      read('src/App.tsx'),
      /fixed top-4 right-4 z-\[(\d+)\]/,
      'toast',
    );
    const modalZ = zLayer(
      read('src/components/ProjectDetailModal.tsx'),
      /fixed inset-0 z-(\d+) bg-slate-950\/80/,
      'project modal overlay',
    );
    expect(toastZ).toBeGreaterThan(modalZ);
  });
});
