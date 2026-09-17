/**
 * One registered script becomes one controlled task submission.
 *
 * Shared by the one-click project runner and the task console drawer: both
 * resolve the script's pinned version, mirror the server's kind/category checks
 * client-side to fail fast with a readable reason, and submit through the
 * matching endpoint. The server independently re-checks enablement, kind and
 * sensitivity; its refusal is returned verbatim as the reason.
 */

import { describeError } from './client';
import { api, type ExecuteInput } from './endpoints';
import type { Project } from '../types';

export interface ScriptRunAccepted {
  jobId: string;
  /** Status as returned by the acceptance response (QUEUED or a replay's current status). */
  status: string;
  scriptName: string;
  projectId: string;
  /** The exact version pinned in the submission. */
  scriptVersionId: string;
  kind: string;
}

export type ScriptRunOutcome =
  | { result: 'accepted'; accepted: ScriptRunAccepted }
  | { result: 'refused'; reason: string };

export async function submitRegisteredScript(project: Project, scriptId: string): Promise<ScriptRunOutcome> {
  const script = project.scripts.find((s) => s.id === scriptId);
  if (!script) {
    return { result: 'refused', reason: '未找到该脚本（可能已归档），请刷新后重试。' };
  }
  if (script.enabled === false) {
    return { result: 'refused', reason: `脚本「${script.name}」已禁用或已归档，无法运行。` };
  }
  if (!script.currentVersionId) {
    return { result: 'refused', reason: `脚本「${script.name}」缺少当前版本，无法提交。` };
  }
  try {
    const version = await api.projects.scriptVersion(project.id, script.id, script.currentVersionId);
    if (version.definition.kind !== 'COMMAND' && version.definition.kind !== 'SERVICE') {
      return {
        result: 'refused',
        reason: `脚本「${script.name}」类型为 ${version.definition.kind}，只能走专用受控流程（当前界面不提供）。`,
      };
    }
    if (version.definition.sensitiveCategory !== 'GENERAL') {
      return {
        result: 'refused',
        reason: `脚本「${script.name}」属于受保护类别（${version.definition.sensitiveCategory}），需走专用受控流程（当前界面不提供）。`,
      };
    }
    const input: ExecuteInput = {
      scriptId: script.id,
      scriptVersionId: version.id,
      configVersionId: null,
      parameters: {},
    };
    const accepted =
      version.definition.kind === 'SERVICE'
        ? await api.jobs.runService(project.id, input)
        : await api.jobs.runCommand(project.id, input);
    return {
      result: 'accepted',
      accepted: {
        jobId: accepted.jobId,
        status: accepted.status,
        scriptName: script.name,
        projectId: project.id,
        scriptVersionId: version.id,
        kind: version.definition.kind,
      },
    };
  } catch (error) {
    return { result: 'refused', reason: describeError(error) };
  }
}
