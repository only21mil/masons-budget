import assert from "node:assert/strict";
import test from "node:test";

import { APPROVED_CONVEX_ORIGIN, assertApprovedOrigin, runPreflight } from "../vv-deploy-preflight.mjs";

test("preflight rejects the retired Framework Desktop origin", () => {
  assert.equal(assertApprovedOrigin(APPROVED_CONVEX_ORIGIN), APPROVED_CONVEX_ORIGIN);
  assert.throws(() => assertApprovedOrigin("https://framework-desktop.tail69757d.ts.net"), /must equal/);
});

test("offline preflight checks version, env posture, read gates, and sync rejection", async () => {
  const requests = [];
  const fetchImpl = async (url, init = {}) => {
    requests.push({ url, init });
    if (url.endsWith("/version")) return new Response("unknown", { status: 200, headers: { "content-type": "text/plain" } });
    const body = JSON.parse(init.body);
    return new Response(JSON.stringify({
      status: body.path === "tables:upsertTodo" ? "error" : body.args.token === "good-read-token" ? "success" : "error",
      ...(body.path === "tables:upsertTodo" ? { errorData: { code: "SYNC_UNAUTHORIZED", message: "invalid sync token" } } : {}),
    }), {
      status: 200,
      headers: { "content-type": "application/json" },
    });
  };
  await runPreflight({
    env: { CONVEX_SELF_HOSTED_URL: APPROVED_CONVEX_ORIGIN, CONVEX_READ_TOKEN: "good-read-token" },
    fetchImpl,
    runCommand: () => ({ status: 0, stdout: "CONVEX_READ_TOKEN=x\nCONVEX_SYNC_TOKEN=y\nDEVICE_TOKEN_PEPPER=z\n", stderr: "" }),
  });
  assert.equal(requests.length, 12);
  assert.ok(requests.slice(1).every(({ init }) => init.redirect === "error"));
});

test("preflight fails closed when a hatch is present", async () => {
  await assert.rejects(runPreflight({
    env: { CONVEX_SELF_HOSTED_URL: APPROVED_CONVEX_ORIGIN, CONVEX_READ_TOKEN: "read" },
    fetchImpl: async () => new Response("unknown", { status: 200, headers: { "content-type": "text/plain" } }),
    runCommand: () => ({ status: 0, stdout: "ALLOW_TOKENLESS_READ=x\nCONVEX_READ_TOKEN=x\nCONVEX_SYNC_TOKEN=y\n", stderr: "" }),
  }), /ALLOW_TOKENLESS_READ/);
});
