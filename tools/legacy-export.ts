#!/usr/bin/env node
/**
 * Read-only export of whatever the still-running legacy service exposes without mutating its own state.
 *
 * The legacy Express server serves several GET routes that are NOT reads: `/api/projects` rescans the
 * filesystem and can seed sample directories, `/api/projects/activity` fabricates and stores baseline
 * history when empty, and `/api/projects/file` returns arbitrary file contents including secrets. Those
 * routes are refused here on purpose, so this tool can never be the reason the old system changes or the
 * reason a secret leaves the host. Every refusal is recorded as a gap instead of being silently ignored.
 *
 * Only GET is ever issued, only to an allowlist of side-effect-free paths, only against loopback. The tool
 * never restarts, stops or reconfigures the legacy service.
 */

import { createHash } from "node:crypto";
import { mkdir, writeFile } from "node:fs/promises";
import { dirname, join } from "node:path";

interface Endpoint {
  readonly path: string;
  readonly query?: Readonly<Record<string, string>>;
  readonly note: string;
}

/** Paths verified to read state without writing it, and without returning secret file contents. */
const READ_ONLY_ENDPOINTS: ReadonlyMap<string, string> = new Map([
  ["/api/system/info", "runtime metadata for the legacy process"],
  ["/api/deployments", "in-memory deployment records"],
  ["/api/projects/logs", "in-memory log lines for one operator-supplied project path"],
  ["/api/projects/cache-info", "directory sizes for one operator-supplied project path"],
]);

/** Paths that look like reads but change state, fabricate history or expose arbitrary files. */
const REFUSED_PATHS: ReadonlyMap<string, string> = new Map([
  ["/api/projects", "rescans the filesystem and can seed sample directories; not a read"],
  ["/api/projects/activity", "fabricates and stores baseline history when none exists"],
  ["/api/projects/file", "returns arbitrary file contents, including .env secrets"],
  ["/api/portal/health-probe", "performs outbound network probes"],
  ["/api/projects/seed", "writes sample projects"],
  ["/api/projects/run", "starts processes"],
  ["/api/projects/stop", "stops processes"],
  ["/api/projects/clean", "deletes directories"],
  ["/api/projects/favorite", "writes favorites"],
  ["/api/projects/tags", "writes tags"],
  ["/api/deployments/trigger", "triggers a deployment"],
  ["/api/deployments/rollback", "triggers a rollback"],
  ["/api/deployments/config", "writes deployment configuration"],
  ["/api/portal/config", "writes portal configuration"],
  ["/api/terminal/exec", "executes a shell command"],
  ["/api/ai/explain", "sends project content to a third party"],
]);

/** State that cannot be exported read-only, recorded so the gap is explicit rather than assumed empty. */
const KNOWN_GAPS: ReadonlyArray<{ area: string; reason: string }> = [
  { area: "project inventory", reason: "only reachable through /api/projects, which rescans and may seed" },
  { area: "favorites and tags", reason: "stored in mutable maps with no side-effect-free read route" },
  { area: "portal configuration", reason: "only readable as part of the side-effecting project scan" },
  { area: "script definitions", reason: "derived during the side-effecting project scan" },
  { area: "file contents", reason: "the only route returns arbitrary paths including .env secrets" },
];

interface Options {
  baseUrl: string;
  outputDir: string;
  endpoints: Endpoint[];
  timeoutMs: number;
  maxBytes: number;
  projectPath?: string;
}

function parseArguments(argv: string[]): Options {
  const options: Options = {
    baseUrl: "http://127.0.0.1:3000",
    outputDir: "evidence/legacy-export",
    endpoints: [],
    timeoutMs: 10_000,
    maxBytes: 4_194_304,
  };
  for (let index = 0; index < argv.length; index += 1) {
    const argument = argv[index];
    const value = argv[index + 1];
    switch (argument) {
      case "--base-url":
        options.baseUrl = require(value, argument);
        index += 1;
        break;
      case "--out":
        options.outputDir = require(value, argument);
        index += 1;
        break;
      case "--endpoint":
        options.endpoints.push(...parseEndpoint(require(value, argument)));
        index += 1;
        break;
      case "--project-path":
        options.projectPath = require(value, argument);
        index += 1;
        break;
      case "--timeout-ms":
        options.timeoutMs = Number.parseInt(require(value, argument), 10);
        index += 1;
        break;
      case "--max-bytes":
        options.maxBytes = Number.parseInt(require(value, argument), 10);
        index += 1;
        break;
      default:
        throw new Error(`Unknown argument: ${argument}`);
    }
  }
  return options;
}

function require(value: string | undefined, flag: string): string {
  if (value === undefined || value.startsWith("--")) {
    throw new Error(`${flag} requires a value`);
  }
  return value;
}

/** Query strings may only supply an operator-chosen project path, never a free-form target. */
function parseEndpoint(raw: string): Endpoint[] {
  const [path, query] = raw.split("?", 2);
  if (path === "/api/projects/logs" || path === "/api/projects/cache-info") {
    if (query === undefined) {
      return [];
    }
    const parsed = new URLSearchParams(query);
    const projectPath = parsed.get("path");
    if (projectPath === null || parsed.size !== 1) {
      throw new Error(`${path} accepts only a single path parameter`);
    }
    return [{ path, query: { path: projectPath }, note: `read-only per-project read for ${projectPath}` }];
  }
  if (query !== undefined) {
    throw new Error(`${path} does not accept query parameters`);
  }
  return [{ path, note: "read-only endpoint" }];
}

function requireLoopback(baseUrl: string): URL {
  const url = new URL(baseUrl);
  const loopback = url.hostname === "127.0.0.1" || url.hostname === "localhost" || url.hostname === "::1";
  if (url.protocol !== "http:" || !loopback) {
    throw new Error("Refusing a non-loopback or non-HTTP base URL; this tool only reads a local legacy service");
  }
  if (url.username !== "" || url.password !== "" || url.search !== "" || url.hash !== "") {
    throw new Error("Base URL must not carry credentials, a query or a fragment");
  }
  return url;
}

function refuseUnsafePath(path: string): void {
  for (const [refused, reason] of REFUSED_PATHS) {
    if (path === refused) {
      throw new Error(`Refusing ${path}: ${reason}`);
    }
  }
  if (!READ_ONLY_ENDPOINTS.has(path)) {
    throw new Error(`Refusing ${path}: not on the read-only allowlist`);
  }
}

async function exportEndpoint(base: URL, endpoint: Endpoint, options: Options) {
  refuseUnsafePath(endpoint.path);
  const target = new URL(endpoint.path, base);
  if (endpoint.query !== undefined) {
    for (const [name, value] of Object.entries(endpoint.query)) {
      target.searchParams.set(name, value);
    }
  }
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), options.timeoutMs);
  try {
    const response = await fetch(target, { method: "GET", redirect: "manual", signal: controller.signal });
    const raw = Buffer.from(await response.arrayBuffer());
    const truncated = raw.byteLength > options.maxBytes;
    const body = truncated ? raw.subarray(0, options.maxBytes) : raw;
    const text = body.toString("utf8");
    let parsed: unknown;
    try {
      parsed = JSON.parse(text);
    } catch {
      parsed = undefined;
    }
    return {
      record: {
        path: endpoint.path,
        url: target.toString(),
        note: endpoint.note,
        status: response.status,
        contentType: response.headers.get("content-type"),
        bytes: raw.byteLength,
        sha256: createHash("sha256").update(raw).digest("hex"),
        truncated,
        topLevelKeys: parsed !== undefined && parsed !== null && typeof parsed === "object" && !Array.isArray(parsed)
          ? Object.keys(parsed as Record<string, unknown>).sort()
          : [],
        itemCount: Array.isArray(parsed) ? parsed.length : null,
      },
      payload: parsed === undefined ? text : parsed,
    };
  } finally {
    clearTimeout(timer);
  }
}

async function main(): Promise<number> {
  let options: Options;
  try {
    options = parseArguments(process.argv.slice(2));
    const base = requireLoopback(options.baseUrl);
    const requested: Endpoint[] = [...options.endpoints];
    if (options.projectPath !== undefined) {
      requested.push({ path: "/api/projects/logs", query: { path: options.projectPath }, note: "logs" });
      requested.push({ path: "/api/projects/cache-info", query: { path: options.projectPath }, note: "cache" });
    }
    // Without explicit endpoints the tool exports only what needs no project enumeration.
    const endpoints = requested.length > 0
      ? requested
      : [{ path: "/api/system/info", note: READ_ONLY_ENDPOINTS.get("/api/system/info")! },
         { path: "/api/deployments", note: READ_ONLY_ENDPOINTS.get("/api/deployments")! }];

    const records = [];
    const payloads: Record<string, unknown> = {};
    for (const endpoint of endpoints) {
      const result = await exportEndpoint(base, endpoint, options);
      records.push(result.record);
      payloads[endpoint.path] = result.payload;
    }
    const manifest = {
      exportedAt: new Date().toISOString(),
      baseUrl: options.baseUrl,
      tool: "tools/legacy-export.ts",
      readOnly: true,
      methodsUsed: ["GET"],
      endpoints: records,
      refusedPaths: [...REFUSED_PATHS].map(([path, reason]) => ({ path, reason })),
      gaps: KNOWN_GAPS,
      sourceDigest: createHash("sha256").update(JSON.stringify(records)).digest("hex"),
    };
    const payloadFile = join(options.outputDir, "legacy-export.json");
    const manifestFile = join(options.outputDir, "legacy-export-manifest.json");
    await mkdir(dirname(payloadFile), { recursive: true });
    await writeFile(payloadFile, `${JSON.stringify({ manifest, payloads }, null, 2)}\n`);
    await writeFile(manifestFile, `${JSON.stringify(manifest, null, 2)}\n`);
    process.stdout.write(`${JSON.stringify({ status: "exported", endpoints: records.length, gaps: KNOWN_GAPS.length, output: payloadFile })}\n`);
    return 0;
  } catch (failure) {
    process.stderr.write(`legacy export refused: ${failure instanceof Error ? failure.message : "unknown failure"}\n`);
    return 1;
  }
}

main().then((code) => { process.exitCode = code; });
