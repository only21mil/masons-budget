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
    if (body.path === "tables:getOwnerRevisions") return response({ todos: 10 });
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
      if (body.path === "tables:getOwnerRevisions") return response({ todos: 11 });
      if (body.path === "tables:upsertTodoFromDevice") return response({ entityId: "wave0-smoke-123", outcome: "inserted" });
      if (body.path === "tables:deleteTodoFromDevice") return response({ entityId: "wave0-smoke-123", removed: true });
      return response({});
    },
  });
  assert.deepEqual(checks, ["A1", "A2", "A3", "A16"]);
  const paths = requests.filter(({ url }) => url.includes("/api/")).map(({ init }) => JSON.parse(init.body).path);
  assert.deepEqual(paths, ["dataFiles:list", "tables:getOwnerRevisions", "marketQuotes:getSnapshot", "tables:upsertTodoFromDevice", "tables:getOwnerRevisions", "tables:deleteTodoFromDevice"]);
});

test("smoke fails closed when credentials are missing", async () => {
  await assert.rejects(runSmoke({ origin: APPROVED_CONVEX_ORIGIN, fetchImpl: fakeFetch([]) }), /CONVEX_READ_TOKEN/);
  await assert.rejects(runSmoke({ origin: APPROVED_CONVEX_ORIGIN, readToken: "x", allowSyntheticWrite: true, fetchImpl: fakeFetch([]) }), /A16 requires/);
});
