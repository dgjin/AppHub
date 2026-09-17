/**
 * Draft-protection wiring guards (P5-04).
 *
 * The render-level tests in draft-protection.test.tsx prove the behavior on
 * the happy paths a test can drive. These source scans are the wider tripwire:
 * they fail the moment the *shape* of a regression returns - a handler that
 * clears its draft before knowing the outcome, a loader that applies a
 * response without checking the newest-claim token, or a saved editor that
 * closes on a refusal. Source-level on purpose: they catch the pattern even
 * in branches no unit test exercises.
 */

import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { describe, expect, it } from 'vitest';

const ROOT = process.cwd();

function read(relativePath: string): string {
  return readFileSync(join(ROOT, relativePath), 'utf8');
}

function count(source: string, pattern: RegExp): number {
  return source.match(new RegExp(pattern, 'g'))?.length ?? 0;
}

describe('App poll: only the newest round may apply', () => {
  const app = read('src/App.tsx');

  it('the list poll claims a token and drops superseded results', () => {
    expect(app).toContain('const fetchGuardRef = useRef(createLatestGuard());');
    expect(count(app, /fetchGuardRef\.current\.isCurrent\(token\)/)).toBeGreaterThanOrEqual(3);
  });

  it('a concurrent-edit refusal of the tags save refreshes the baseline (draft kept)', () => {
    expect(app).toMatch(/if \(isWriteConflict\(error\)\) \{/);
    expect(app).toMatch(/isWriteConflict\(error\)[\s\S]{0,80}await fetchData\(\);/);
  });

  it('deploy/rollback/portal handlers return the refusal text for inline display', () => {
    expect(app).toMatch(/const failure = describeError\(error\);\s*\n\s*showToast\(failure, 'error'\);\s*\n\s*return failure;/);
    expect(count(app, /return failure;/)).toBeGreaterThanOrEqual(4);
  });

  it('the portal-config editor is reachable and reloadable (no dead UI)', () => {
    expect(app).toContain('onConfigurePortal={(proj) => setPortalConfigProject(proj)}');
    expect(app).toContain('onReload={handleReloadPortalConfig}');
    expect(app).toMatch(/const handleReloadPortalConfig = async/);
  });
});

describe('ProjectDetailModal: guarded loaders, protected drafts', () => {
  const modal = read('src/components/ProjectDetailModal.tsx');

  it('every overlapping loader claims a token and applies only while current', () => {
    // instances, README, file, deploy data, members, recent jobs, deployments
    expect(count(modal, /const token = guard\.next\(\);/)).toBe(7);
    expect(count(modal, /if \(!guard\.isCurrent\(token\)\) return;/)).toBeGreaterThanOrEqual(14);
    expect(count(modal, /if \(guard\.isCurrent\(token\)\) (setIsLoadingFile|setIsLoadingConfigs|setIsLoadingMembers)\(false\);/)).toBe(3);
  });

  it('the project switch drops every in-flight response', () => {
    expect(modal).toMatch(/instancesGuardRef\.current\.next\(\);[\s\S]{0,400}?membersGuardRef\.current\.next\(\);/);
  });

  it('the tags editor reconciles server truth through reconcileDraft', () => {
    expect(modal).toContain('const sync = reconcileDraft({');
    expect(modal).toContain('previousServer: tagsServerJoinedRef.current');
    expect(modal).toMatch(/\}, \[tagsJoined, isEditingTags, projectId\]\);/);
  });

  it('the tags save closes the editor only after acceptance', () => {
    expect(modal).toMatch(/const failure = await onSaveTags\(project, newTags\);/);
    // Old bug shape: close first, ask the server later.
    expect(modal).not.toMatch(/onSaveTags\(project, newTags\);\s*\n\s*setIsEditingTags\(false\)/);
  });

  it('deploy and rollback keep their drafts when refused', () => {
    expect(modal).toMatch(/const failure = await onSubmitDeploy\(/);
    expect(modal).toMatch(/const failure = await onRollback\(/);
    // Old bug shapes: clear the draft unconditionally after the call.
    expect(modal).not.toMatch(/await onSubmitDeploy\(project,[\s\S]{0,120};\s*\n\s*setDeployVersion\(''\);/);
    expect(modal).not.toMatch(/await onRollback\(target\.id, releaseId, target\.etag\);\s*\n\s*setRollbackInputs/);
  });

  it('the ordinary-file editor can re-pull the server version explicitly', () => {
    expect(modal).toMatch(/重新加载/);
    expect(modal).toMatch(/window\.confirm\('当前有未保存的修改/);
  });
});

describe('DeploymentManagerView: same draft contract', () => {
  const view = read('src/components/DeploymentManagerView.tsx');

  it('target reloads are token-guarded (project switch, config path, refresh)', () => {
    // targets/config versions and the deploy history each claim their own token
    expect(count(view, /const token = guard\.next\(\);/)).toBe(2);
    expect(count(view, /if \(!guard\.isCurrent\(token\)\) return;/)).toBeGreaterThanOrEqual(6);
    expect(count(view, /if \(guard\.isCurrent\(token\)\) setIsLoadingConfigs\(false\);/)).toBe(1);
  });

  it('submit keeps the version label when refused and clears it on acceptance', () => {
    expect(view).toMatch(/const failure = await onSubmitDeploy\(selectedProject,/);
    expect(view).toMatch(/const failure = await onRollback\(target\.id, releaseId, target\.etag\);/);
    expect(view).not.toMatch(/await onSubmitDeploy\(selectedProject,[\s\S]{0,200};\s*\n\s*setDeployVersion\(''\);/);
    expect(view).not.toMatch(/await onRollback\(target\.id, releaseId, target\.etag\);\s*\n\s*setRollbackInputs/);
  });

  it('a config-path reload alone no longer wipes the draft', () => {
    expect(view).toMatch(/if \(projectChanged\) \{\s*\n\s*setDeployVersion\(''\);/);
  });
});

describe('PortalConfigModal: a refused save stays open', () => {
  const portal = read('src/components/PortalConfigModal.tsx');

  it('closes only on acceptance and shows the failure inline', () => {
    expect(portal).toMatch(/const failure = await onSaveConfig\(project, updatedConf\);/);
    expect(portal).toMatch(/if \(failure\) \{[\s\S]{0,120}?setSaveError\(failure\);/);
    // Old bug shape: close regardless of the outcome.
    expect(portal).not.toMatch(/await onSaveConfig\(project, updatedConf\);\s*\n\s*onClose\(\);/);
  });

  it('offers an explicit server reload after a stale write', () => {
    expect(portal).toMatch(/const reloadFromServer = async/);
    expect(portal).toMatch(/重新加载服务端版本/);
  });
});
