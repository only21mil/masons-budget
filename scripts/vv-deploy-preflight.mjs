#!/usr/bin/env node
import fs from "node:fs";
import { fileURLToPath } from "node:url";
import { spawnSync } from "node:child_process";

export const APPROVED_CONVEX_ORIGIN = "https://victors-macbook-pro.tail69757d.ts.net";

function fail(message) { throw new Error(message); }
export function assertApprovedOrigin(raw = process.env.CONVEX_SELF_HOSTED_URL) {
  if (raw !== APPROVED_CONVEX_ORIGIN) fail(`CONVEX_SELF_HOSTED_URL must equal ${APPROVED_CONVEX_ORIGIN}.`);
  return raw;
}

async function versionProbe(origin, fetchImpl) {
  const response = await fetchImpl(`${origin}/version`, { redirect: "error", signal: AbortSignal.timeout(10_000) });
  const contentType = response.headers.get("content-type") ?? "";
  const body = await response.text();
  if (!response.ok || !contentType.toLowerCase().startsWith("text/plain") || body.trim() !== "unknown") {
    fail("MBP /version probe did not return 200 text/plain unknown.");
  }
}

function envNames(run = spawnSync("npx", ["convex", "env", "list"], { encoding: "utf8" })) {
  if (run.status !== 0) fail("npx convex env list failed.");
  return new Set(String(run.stdout).split(/\r?\n/).flatMap((line) => {
    const match = /^([A-Z][A-Z0-9_]*)=/.exec(line.trim());
    return match ? [match[1]] : [];
  }));
}

function printEnvPosture(names, { allowNextTokens = false } = {}) {
  for (const name of ["ALLOW_TOKENLESS_READ", "ALLOW_TOKENLESS_SYNC", "CONVEX_READ_TOKEN_NEXT", "CONVEX_SYNC_TOKEN_NEXT"]) {
    const state = names.has(name) ? "present" : "absent";
    console.log(`${name}: ${state}`);
    if (state === "present" && !(allowNextTokens && name.endsWith("_NEXT"))) fail(`${name} must be absent for Gate 0A preflight.`);
  }
  for (const name of ["CONVEX_READ_TOKEN", "CONVEX_SYNC_TOKEN"]) {
    console.log(`${name}: ${names.has(name) ? "present" : "absent"}`);
    if (!names.has(name)) fail(`${name} is required for Gate 0A preflight.`);
  }
  console.log(`DEVICE_TOKEN_PEPPER: ${names.has("DEVICE_TOKEN_PEPPER") ? "present" : "absent"}`);
}

async function call(origin, path, args, token, fetchImpl) {
  const body = { path, args: token === undefined ? args : { ...args, token }, format: "json" };
  const response = await fetchImpl(`${origin}/api/query`, { method: "POST", redirect: "error", headers: { "content-type": "application/json" }, body: JSON.stringify(body), signal: AbortSignal.timeout(10_000) });
  const value = await response.json().catch(() => null);
  return { response, value };
}

async function mutationCall(origin, path, args, token, fetchImpl) {
  const body = { path, args: token === undefined ? args : { ...args, token }, format: "json" };
  const response = await fetchImpl(`${origin}/api/mutation`, { method: "POST", redirect: "error", headers: { "content-type": "application/json" }, body: JSON.stringify(body), signal: AbortSignal.timeout(10_000) });
  const value = await response.json().catch(() => null);
  return { response, value };
}

/**
 * True only for a Convex function-level auth rejection: an HTTP 2xx answer
 * whose JSON body is `status: "error"` with the structured code or an
 * unauthorized message. A 5xx, a proxy page, or non-JSON never counts as a
 * rejection, because none of them proves the deployment checked the token.
 */
export function isAuthRejection({ response, value }, code) {
  if (!response.ok || value?.status !== "error") return false;
  const errorData = value.errorData;
  let structuredData = errorData;
  if (typeof structuredData === "string") {
    try { structuredData = JSON.parse(structuredData); } catch { structuredData = undefined; }
  }
  const structured =
    structuredData !== null && typeof structuredData === "object" && !Array.isArray(structuredData)
      ? structuredData.code
      : undefined;
  if (typeof structured === "string" && structured.length > 0) return structured === code;
  const legacyText = code === "SYNC_UNAUTHORIZED"
    ? "Unauthorized: invalid sync token"
    : "Unauthorized: invalid read token";
  return `${typeof errorData === "string" ? errorData : JSON.stringify(errorData ?? "")} ${value.errorMessage ?? ""}`.includes(legacyText);
}

function isConfigMissing({ response, value }) {
  if (!response.ok || value?.status !== "error") return false;
  let data = value.errorData;
  if (typeof data === "string") {
    try { data = JSON.parse(data); } catch { data = undefined; }
  }
  const code = data !== null && typeof data === "object" && !Array.isArray(data) ? data.code : undefined;
  if (typeof code === "string" && code.length > 0) return code === "CONFIG_MISSING";
  return `${typeof value.errorData === "string" ? value.errorData : JSON.stringify(value.errorData ?? "")} ${value.errorMessage ?? ""}`.includes("is not configured");
}

async function authProbe(origin, path, args, knownGood, fetchImpl) {
  const anonymous = await call(origin, path, args, undefined, fetchImpl);
  const wrong = await call(origin, path, args, "wave0-preflight-wrong-token", fetchImpl);
  const good = await call(origin, path, args, knownGood, fetchImpl);
  if (isConfigMissing(anonymous) || isConfigMissing(wrong) || isConfigMissing(good)) {
    fail(`${path} returned CONFIG_MISSING; read auth is not configured.`);
  }
  if (
    !isAuthRejection(anonymous, "READ_TOKEN_INVALID") ||
    !isAuthRejection(wrong, "READ_TOKEN_INVALID") ||
    !good.response.ok ||
    good.value?.status !== "success"
  ) {
    fail(`${path} auth probe did not match rejected/rejected/accepted.`);
  }
}

async function syncAuthProbe(origin, fetchImpl) {
  for (const token of [undefined, "wave0-preflight-wrong-sync-token"]) {
    const result = await mutationCall(origin, "tables:upsertTodo", { todo: null }, token, fetchImpl);
    if (!isAuthRejection(result, "SYNC_UNAUTHORIZED")) {
      fail("tables:upsertTodo sync-auth probe did not reject with SYNC_UNAUTHORIZED.");
    }
  }
}

export async function runPreflight({ env = process.env, fetchImpl = fetch, runCommand, preWave0 = false, allowNextTokens = false } = {}) {
  const origin = assertApprovedOrigin(env.CONVEX_SELF_HOSTED_URL);
  await versionProbe(origin, fetchImpl);
  const names = envNames(runCommand ? runCommand() : undefined);
  printEnvPosture(names, { allowNextTokens });
  const token = env.CONVEX_READ_TOKEN;
  if (!token) fail("CONVEX_READ_TOKEN is required for live probes.");
  await authProbe(origin, "dataFiles:list", {}, token, fetchImpl);
  await authProbe(
    origin,
    preWave0 ? "tables:listTodos" : "tables:getOwnerRevisions",
    preWave0 ? { viewer: "victor", limit: 1 } : { viewer: "victor" },
    token,
    fetchImpl,
  );
  await authProbe(origin, "marketQuotes:getSnapshot", {}, token, fetchImpl);
  await syncAuthProbe(origin, fetchImpl);
  console.log("sync-auth: anonymous and wrong-token mutation probes rejected");
  console.log("MBP preflight: PASS");
}

if (process.argv[1] && fs.realpathSync(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const cliArgs = new Set(process.argv.slice(2));
  const allowed = new Set(["--pre-wave0", "--allow-next-tokens"]);
  const unknown = [...cliArgs].find((arg) => !allowed.has(arg));
  if (unknown !== undefined) {
    console.error(`FAIL: unknown flag ${unknown}`);
    process.exitCode = 2;
  } else {
    runPreflight({ preWave0: cliArgs.has("--pre-wave0"), allowNextTokens: cliArgs.has("--allow-next-tokens") }).catch((error) => { console.error(`FAIL: ${error instanceof Error ? error.message : "preflight failed"}`); process.exitCode = 1; });
  }
}
