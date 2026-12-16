import assert from "node:assert/strict";
import { mkdtemp, rm, symlink } from "node:fs/promises";
import { spawnSync } from "node:child_process";
import os from "node:os";
import path from "node:path";
import test from "node:test";

import { APPROVED_CONVEX_ORIGIN } from "../vv-deploy-preflight.mjs";
import { assertSmokeOrigin, runSmoke } from "../vv-wave0-smoke.mjs";

function response(value, status = "success") {
  return new Response(JSON.stringify({ status, value }), {
    status: 200,
    headers: { "content-type": "application/json" },
  });
}

function fakeFetch(requests) {
  return async (url, init = {}) => {
    requests.push({ url, init });
    if (url.endsWith("/version")) {
      return new Response("unknown", { status: 200, headers: { "content-type": "text/plain" } });
    }
    const body = JSON.parse(init.body);
    if (body.path === "tables:getOwnerRevisions") return response({ contractVersion: 1, viewer: "victor", owners: [{ owner: "victor", revision: 1, domains: { todos: 10 }, updatedAtMs: 1 }] });
    return response({});
  };
}

test("smoke refuses every origin except the approved MBP origin", () => {
  assert.equal(assertSmokeOrigin(APPROVED_CONVEX_ORIGIN), APPROVED_CONVEX_ORIGIN);
  assert.throws(() => assertSmokeOrigin("https://framework-desktop.tail69757d.ts.net"), /Smoke checks require/);
});

test("a symlinked smoke entrypoint does not silently skip execution", async (t) => {
  const root = await mkdtemp(path.join(os.tmpdir(), "vv-smoke-link-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const link = path.join(root, "smoke.mjs");
  await symlink(path.resolve(import.meta.dirname, "../vv-wave0-smoke.mjs"), link);
  const result = spawnSync(process.execPath, [link], { encoding: "utf8", env: { ...process.env } });
  assert.notEqual(result.status, 0);
  assert.match(result.stderr, /FAIL:/);
});

test("offline smoke runs only real read probes and emits no row content", async () => {
  const requests = [];
  const checks = await runSmoke({
    origin: APPROVED_CONVEX_ORIGIN,
    readToken: "synthetic-read-token",
    fetchImpl: fakeFetch(requests),
  });
  assert.deepEqual(checks, ["A1", "dataFiles:list", "tables:getOwnerRevisions", "marketQuotes:getSnapshot"]);
  assert.equal(requests.length, 4);
  assert.ok(requests.every(({ init }) => init.redirect === "error" || init.body === undefined));
  assert.ok(requests.filter(({ url }) => url.includes("/api/query")).every(({ init }) => !String(init.body).includes("synthetic-row")));
});

test("A16 is opt-in and performs a synthetic create then immediate delete", async () => {
  const requests = [];
  const checks = await runSmoke({
    origin: APPROVED_CONVEX_ORIGIN,
    readToken: "synthetic-read-token",
    adultDevice: { deviceId: "smoke-device", deviceToken: "synthetic-device-token", readToken: "synthetic-read-token" },
    allowSyntheticWrite: true,
    now: 123,
    fetchImpl: async (url, init = {}) => {
      requests.push({ url, init });
      if (url.endsWith("/version")) return new Response("unknown", { status: 200, headers: { "content-type": "text/plain" } });
      const body = JSON.parse(init.body);
      if (body.path === "tables:getOwnerRevisions") {
        const revisionCalls = requests.filter(({ init }) => init?.body && JSON.parse(init.body).path === "tables:getOwnerRevisions").length;
        const revision = revisionCalls === 2 ? 10 : revisionCalls === 3 ? 11 : revisionCalls >= 4 ? 12 : 10;
        return response({ contractVersion: 1, viewer: "victor", owners: [{ owner: "victor", revision, domains: { todos: revision }, updatedAtMs: revision }] });
      }
      if (body.path === "tables:upsertTodoFromDevice") return response({ ok: true, entityId: "wave0-smoke-123", outcome: "inserted", updatedAtMs: 1234 });
      if (body.path === "tables:deleteTodoFromDevice") return response({ entityId: "wave0-smoke-123", removed: true });
      return response({});
    },
  });
  assert.deepEqual(checks, ["A1", "dataFiles:list", "tables:getOwnerRevisions", "marketQuotes:getSnapshot", "A16"]);
  const paths = requests.filter(({ url }) => url.includes("/api/")).map(({ init }) => JSON.parse(init.body).path);
  assert.deepEqual(paths, ["dataFiles:list", "tables:getOwnerRevisions", "marketQuotes:getSnapshot", "tables:getOwnerRevisions", "tables:upsertTodoFromDevice", "tables:getOwnerRevisions", "tables:deleteTodoFromDevice", "tables:getOwnerRevisions"]);
  const deleteBody = JSON.parse(requests.find(({ init }) => init?.body && JSON.parse(init.body).path === "tables:deleteTodoFromDevice").init.body);
  assert.equal(deleteBody.args.baseUpdatedAtMs, 1234);
});

test("A16 cleanup still runs when post-create verification fails", async () => {
  const requests = [];
  await assert.rejects(runSmoke({
    origin: APPROVED_CONVEX_ORIGIN,
    readToken: "synthetic-read-token",
    adultDevice: { deviceId: "smoke-device", deviceToken: "synthetic-device-token", readToken: "synthetic-read-token" },
    allowSyntheticWrite: true,
    now: 456,
    fetchImpl: async (url, init = {}) => {
      requests.push({ url, init });
      if (url.endsWith("/version")) return new Response("unknown", { status: 200, headers: { "content-type": "text/plain" } });
      const body = JSON.parse(init.body);
      if (body.path === "tables:getOwnerRevisions") {
        const revisionCalls = requests.filter(({ init }) => init?.body && JSON.parse(init.body).path === "tables:getOwnerRevisions").length;
        const revision = revisionCalls <= 2 ? 10 : 12;
        return response({ contractVersion: 1, viewer: "victor", owners: [{ owner: "victor", revision: 1, domains: { todos: revision }, updatedAtMs: 1 }] });
      }
      if (body.path === "tables:upsertTodoFromDevice") return response({ ok: true, entityId: "wave0-smoke-456", outcome: "inserted", updatedAtMs: 4567 });
      if (body.path === "tables:deleteTodoFromDevice") return response({ ok: true, entityId: "wave0-smoke-456", removed: true });
      return response({});
    },
  }));
  const deleteRequest = requests.find(({ init }) => init?.body && JSON.parse(init.body).path === "tables:deleteTodoFromDevice");
  assert.ok(deleteRequest, "cleanup mutation should run after an intermediate assertion failure");
  assert.equal(JSON.parse(deleteRequest.init.body).args.baseUpdatedAtMs, 4567);
});

test("smoke fails closed when credentials are missing", async () => {
  await assert.rejects(runSmoke({ origin: APPROVED_CONVEX_ORIGIN, fetchImpl: fakeFetch([]) }), /CONVEX_READ_TOKEN/);
  await assert.rejects(runSmoke({ origin: APPROVED_CONVEX_ORIGIN, readToken: "x", allowSyntheticWrite: true, fetchImpl: fakeFetch([]) }), /A16 requires/);
});

function a16Fetch(requests, { revisions, create, remove }) {
  return async (url, init = {}) => {
    requests.push({ url, init });
    if (url.endsWith("/version")) return new Response("unknown", { status: 200, headers: { "content-type": "text/plain" } });
    const body = JSON.parse(init.body);
    if (body.path === "tables:getOwnerRevisions") {
      const calls = requests.filter(({ init: sent }) => sent?.body && JSON.parse(sent.body).path === "tables:getOwnerRevisions").length;
      const todos = revisions[Math.min(calls, revisions.length) - 1];
      return response({ contractVersion: 1, viewer: "victor", owners: [{ owner: "victor", revision: 1, domains: { todos }, updatedAtMs: 1 }] });
    }
    if (body.path === "tables:upsertTodoFromDevice") return create();
    if (body.path === "tables:deleteTodoFromDevice") return remove();
    return response({});
  };
}

const a16 = (fetchImpl, now) => runSmoke({
  origin: APPROVED_CONVEX_ORIGIN,
  readToken: "synthetic-read-token",
  adultDevice: { deviceId: "smoke-device", deviceToken: "synthetic-device-token", readToken: "synthetic-read-token" },
  allowSyntheticWrite: true,
  now,
  fetchImpl,
});
const pathsOf = (requests) => requests
  .filter(({ url }) => url.includes("/api/"))
  .map(({ init }) => JSON.parse(init.body).path);

async function capturingStderr(run) {
  const original = console.error;
  const lines = [];
  console.error = (...args) => { lines.push(args.join(" ")); };
  try {
    await run();
  } finally {
    console.error = original;
  }
  return lines;
}

test("A16 keeps the root failure when cleanup delete also fails, and skips the post-delete check", async () => {
  const requests = [];
  const stderr = await capturingStderr(() => assert.rejects(
    a16(a16Fetch(requests, {
      // Post-create revision is wrong; a post-delete read would also be wrong.
      revisions: [10, 10, 15, 99],
      create: () => response({ ok: true, entityId: "wave0-smoke-1", outcome: "inserted", updatedAtMs: 111 }),
      remove: () => new Response(JSON.stringify({ status: "error", errorMessage: "synthetic" }), { status: 500 }),
    }), 1),
    /A16 create did not advance todos revision by one \(expected 11\)/,
  ));
  assert.deepEqual(pathsOf(requests).slice(3), [
    "tables:getOwnerRevisions",
    "tables:upsertTodoFromDevice",
    "tables:getOwnerRevisions",
    "tables:deleteTodoFromDevice",
  ]);
  assert.equal(stderr.length, 1);
  assert.match(stderr[0], /A16 cleanup also failed \(A16 delete returned an unexpected status\.\); synthetic todo wave0-smoke-1/);
});

test("A16 keeps the root failure when cleanup succeeds after a failed create check", async () => {
  const requests = [];
  await assert.rejects(
    a16(a16Fetch(requests, {
      revisions: [10, 10, 15, 99],
      create: () => response({ ok: true, entityId: "wave0-smoke-2", outcome: "inserted", updatedAtMs: 222 }),
      remove: () => response({ ok: true, entityId: "wave0-smoke-2", removed: true }),
    }), 2),
    /A16 create did not advance todos revision by one \(expected 11\)/,
  );
  // Cleanup ran, and no post-delete revision assertion masked the root error.
  assert.equal(pathsOf(requests).at(-1), "tables:deleteTodoFromDevice");
});

test("A16 skips cleanup when create returns no revision and says the row needs manual cleanup", async () => {
  const requests = [];
  await assert.rejects(
    a16(a16Fetch(requests, {
      revisions: [10, 10],
      create: () => response({ ok: true, entityId: "wave0-smoke-3", outcome: "inserted" }),
      remove: () => { throw new Error("delete must not run without a revision"); },
    }), 3),
    /A16 create did not return updatedAtMs; synthetic todo wave0-smoke-3 needs manual cleanup/,
  );
  assert.equal(pathsOf(requests).includes("tables:deleteTodoFromDevice"), false);
});

test("A16 create rejection surfaces the create failure without a cleanup attempt", async () => {
  const requests = [];
  await assert.rejects(
    a16(a16Fetch(requests, {
      revisions: [10, 10],
      create: () => new Response(JSON.stringify({ status: "error", errorMessage: "synthetic" }), { status: 400 }),
      remove: () => { throw new Error("delete must not run after a rejected create"); },
    }), 4),
    /A16 create returned an unexpected status/,
  );
  assert.equal(pathsOf(requests).includes("tables:deleteTodoFromDevice"), false);
});

test("A16 reports a cleanup failure when the create half passed", async () => {
  await assert.rejects(
    a16(a16Fetch([], {
      revisions: [10, 10, 11],
      create: () => response({ ok: true, entityId: "wave0-smoke-5", outcome: "inserted", updatedAtMs: 555 }),
      remove: () => new Response(JSON.stringify({ status: "error", errorMessage: "synthetic" }), { status: 500 }),
    }), 5),
    /A16 delete returned an unexpected status/,
  );
  await assert.rejects(
    a16(a16Fetch([], {
      revisions: [10, 10, 11, 11],
      create: () => response({ ok: true, entityId: "wave0-smoke-6", outcome: "inserted", updatedAtMs: 666 }),
      remove: () => response({ ok: true, entityId: "wave0-smoke-6", removed: true }),
    }), 6),
    /A16 delete did not advance todos revision by one \(expected 12\)/,
  );
});
