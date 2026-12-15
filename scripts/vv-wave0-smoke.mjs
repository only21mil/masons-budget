#!/usr/bin/env node

import { APPROVED_CONVEX_ORIGIN } from "./vv-deploy-preflight.mjs";

export const SMOKE_REQUEST_TIMEOUT_MS = 10_000;

export function assertSmokeOrigin(origin) {
  if (origin !== APPROVED_CONVEX_ORIGIN) {
    throw new Error(`Smoke checks require ${APPROVED_CONVEX_ORIGIN}.`);
  }
  return origin;
}

async function request(origin, kind, path, args, fetchImpl) {
  const response = await fetchImpl(`${origin}/api/${kind}`, {
    method: "POST",
    redirect: "error",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ path, args, format: "json" }),
    signal: AbortSignal.timeout(SMOKE_REQUEST_TIMEOUT_MS),
  });
  const payload = await response.json().catch(() => null);
  return { response, payload };
}

function requireSuccess(result, label) {
  if (!result.response.ok || result.payload?.status !== "success") {
    throw new Error(`${label} returned an unexpected status.`);
  }
  return result.payload.value;
}

async function read(origin, path, args, readToken, fetchImpl) {
  return requireSuccess(
    await request(origin, "query", path, { ...args, token: readToken }, fetchImpl),
    path,
  );
}

async function runSyntheticTodoLifecycle({ origin, device, fetchImpl, now }) {
  if (!device?.deviceId || !device.deviceToken || !device.readToken) {
    throw new Error("A16 requires an explicit smoke-adult device credential.");
  }
  const todoId = `wave0-smoke-${now}`;
  const auth = {
    deviceId: device.deviceId,
    deviceToken: device.deviceToken,
    activeProfile: "victor",
    owner: "victor",
    sourceFile: "todos",
  };
  const created = requireSuccess(
    await request(origin, "mutation", "tables:upsertTodoFromDevice", {
      ...auth,
      operation: "create",
      todo: { id: todoId, owner: "victor", title: "Wave 0 smoke — safe to ignore", done: false, flagged: false },
    }, fetchImpl),
    "A16 create",
  );
  const revisions = await read(origin, "tables:getOwnerRevisions", { viewer: "victor" }, device.readToken, fetchImpl);
  const todosRevision = revisions?.todos ?? revisions?.revisions?.todos;
  if (typeof todosRevision !== "number") throw new Error("A16 did not return the todos revision.");
  requireSuccess(
    await request(origin, "mutation", "tables:deleteTodoFromDevice", {
      ...auth,
      entityId: created.entityId ?? todoId,
      baseUpdatedAtMs: todosRevision,
    }, fetchImpl),
    "A16 delete",
  );
}

export async function runSmoke({
  origin = process.env.CONVEX_SELF_HOSTED_URL,
  readToken = process.env.CONVEX_READ_TOKEN,
  fetchImpl = fetch,
  adultDevice,
  allowSyntheticWrite = false,
  now = Date.now(),
} = {}) {
  assertSmokeOrigin(origin);
  if (!readToken) throw new Error("CONVEX_READ_TOKEN is required for smoke probes.");
  const version = await fetchImpl(`${origin}/version`, { redirect: "error", signal: AbortSignal.timeout(SMOKE_REQUEST_TIMEOUT_MS) });
  if (!version.ok || !(version.headers.get("content-type") ?? "").toLowerCase().startsWith("text/plain")) {
    throw new Error("A1 failed: MBP version endpoint.");
  }
  const checks = [];
  await read(origin, "dataFiles:list", {}, readToken, fetchImpl); checks.push("A1");
  await read(origin, "tables:getOwnerRevisions", { viewer: "victor" }, readToken, fetchImpl); checks.push("A2");
  await read(origin, "marketQuotes:getSnapshot", {}, readToken, fetchImpl); checks.push("A3");
  if (allowSyntheticWrite) {
    await runSyntheticTodoLifecycle({ origin, device: adultDevice, fetchImpl, now });
    checks.push("A16");
  }
  console.log(`Wave 0 Gate 0A smoke PASS ${checks.join(" ")}`);
  return checks;
}

if (import.meta.url === `file://${process.argv[1]}`) {
  runSmoke().catch((error) => {
    console.error(`FAIL: ${error instanceof Error ? error.message : "smoke failed"}`);
    process.exitCode = 1;
  });
}
