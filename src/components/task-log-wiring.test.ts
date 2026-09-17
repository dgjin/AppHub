/**
 * Task-log wiring guard (P5-05).
 *
 * The deployment history promises that a job opened in the log tab carries the
 * traceId that "可用于关联审计条目" (it links the run to its audit record). The
 * log tab must therefore render the selected job's stored state through the
 * shared JobStatusPanel - the component that owns the UNKNOWN/RUNNER_TYPE_UNSUPPORTED
 * explanation and the traceId line - instead of showing the log text alone.
 *
 * Source-level on purpose: the regression shape (panel dropped, only log text
 * kept) would leave the audit correlation silently missing even though every
 * endpoint still answers.
 */

import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';

const modal = readFileSync(join(process.cwd(), 'src/components/ProjectDetailModal.tsx'), 'utf8');

describe('ProjectDetailModal: the log tab renders the selected job through the shared panel', () => {
  it('imports JobStatusPanel from the shared module', () => {
    expect(modal).toMatch(/import \{[^}]*JobStatusPanel[^}]*\} from '\.\/JobStatusPanel';/);
  });

  it('renders the panel for the selected job (pinned or instance-linked)', () => {
    expect(modal).toMatch(/\{selectedJobId && <JobStatusPanel jobId=\{selectedJobId\} \/>\}/);
  });

  it('keeps the read order: task panel first, raw log output block after it', () => {
    const panelAt = modal.indexOf('<JobStatusPanel jobId={selectedJobId} />');
    const logBlockAt = modal.indexOf('该任务暂未产生日志输出。');
    expect(panelAt).toBeGreaterThan(-1);
    expect(logBlockAt).toBeGreaterThan(panelAt);
  });
});
