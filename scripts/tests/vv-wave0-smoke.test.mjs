import assert from "node:assert/strict";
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

test("offline smoke runs only real read probes and emits no row content", async () => {
  const requests = [];
  const checks = await runSmoke({
    origin: APPROVED_CONVEX_ORIGIN,
    readToken: "synthetic-read-token",
    fetchImpl: fakeFetch(requests),
  });
  assert.deepEqual(checks, ["A1", "A2", "A3"]);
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
  assert.deepEqual(checks, ["A1", "A2", "A3", "A16"]);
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
