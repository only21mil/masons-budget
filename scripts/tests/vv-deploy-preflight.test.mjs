import assert from "node:assert/strict";
import { mkdtemp, rm, symlink } from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";

import { APPROVED_CONVEX_ORIGIN, assertApprovedOrigin, isAuthRejection, runPreflight } from "../vv-deploy-preflight.mjs";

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
    const accepted = body.path !== "tables:upsertTodo" && body.args.token === "good-read-token";
    return new Response(JSON.stringify({
      status: accepted ? "success" : "error",
      ...(accepted ? { value: {} } : {
        errorData: body.path === "tables:upsertTodo"
          ? { code: "SYNC_UNAUTHORIZED", message: "invalid sync token" }
          : { code: "READ_TOKEN_INVALID", message: "invalid read token" },
      }),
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

const json = (payload, status = 200) => new Response(JSON.stringify(payload), {
  status,
  headers: { "content-type": "application/json" },
});

async function probeResult(response) {
  return { response, value: await response.json().catch(() => null) };
}

test("only an HTTP-ok structured auth error counts as a rejection", async () => {
  const readReject = { status: "error", errorData: { code: "READ_TOKEN_INVALID" }, errorMessage: "" };
  assert.equal(isAuthRejection(await probeResult(json(readReject)), "READ_TOKEN_INVALID"), true);
  assert.equal(isAuthRejection(await probeResult(json({ status: "error", errorData: JSON.stringify({ code: "READ_TOKEN_INVALID", message: "invalid read token" }) })), "READ_TOKEN_INVALID"), true);
  assert.equal(isAuthRejection(await probeResult(json({ status: "error", errorMessage: "Unauthorized read" })), "READ_TOKEN_INVALID"), false);
  assert.equal(isAuthRejection(await probeResult(json({ status: "error", errorData: { code: "SYNC_UNAUTHORIZED" } })), "SYNC_UNAUTHORIZED"), true);
  for (const [label, response] of [
    ["HTTP 500 with an auth-shaped body", json(readReject, 500)],
    ["HTTP 502 proxy page", new Response("<html>Bad gateway</html>", { status: 502 })],
    ["non-JSON 200", new Response("unauthorized", { status: 200 })],
    ["non-auth function error", json({ status: "error", errorData: { code: "VALIDATION_FAILED" }, errorMessage: "bad args" })],
    ["success", json({ status: "success", value: [] })],
  ]) {
    assert.equal(isAuthRejection(await probeResult(response), "READ_TOKEN_INVALID"), false, label);
  }
});

function preflightWith(rejection) {
  return runPreflight({
    env: { CONVEX_SELF_HOSTED_URL: APPROVED_CONVEX_ORIGIN, CONVEX_READ_TOKEN: "good-read-token" },
    runCommand: () => ({ status: 0, stdout: "CONVEX_READ_TOKEN=x\nCONVEX_SYNC_TOKEN=y\n", stderr: "" }),
    fetchImpl: async (url, init = {}) => {
      if (url.endsWith("/version")) return new Response("unknown", { status: 200, headers: { "content-type": "text/plain" } });
      const body = JSON.parse(init.body);
      if (body.path === "tables:upsertTodo") return json({ status: "error", errorData: { code: "SYNC_UNAUTHORIZED" } });
      if (body.args.token === "good-read-token") return json({ status: "success", value: {} });
      return rejection();
    },
  });
}

test("read probes fail closed on HTTP 500 or non-JSON instead of counting them as rejected", async () => {
  await assert.rejects(
    preflightWith(() => json({ status: "error", errorData: { code: "READ_TOKEN_INVALID" } }, 500)),
    /dataFiles:list auth probe did not match/,
  );
  await assert.rejects(
    preflightWith(() => new Response("upstream timeout", { status: 200 })),
    /dataFiles:list auth probe did not match/,
  );
  await assert.rejects(
    preflightWith(() => json({ status: "error", errorData: { code: "VALIDATION_FAILED" } })),
    /dataFiles:list auth probe did not match/,
  );
});

test("sync probe fails closed on HTTP 500 even with a SYNC_UNAUTHORIZED body", async () => {
  await assert.rejects(runPreflight({
    env: { CONVEX_SELF_HOSTED_URL: APPROVED_CONVEX_ORIGIN, CONVEX_READ_TOKEN: "good-read-token" },
    runCommand: () => ({ status: 0, stdout: "CONVEX_READ_TOKEN=x\nCONVEX_SYNC_TOKEN=y\n", stderr: "" }),
    fetchImpl: async (url, init = {}) => {
      if (url.endsWith("/version")) return new Response("unknown", { status: 200, headers: { "content-type": "text/plain" } });
      const body = JSON.parse(init.body);
      if (body.path === "tables:upsertTodo") return json({ status: "error", errorData: { code: "SYNC_UNAUTHORIZED" } }, 500);
      if (body.args.token === "good-read-token") return json({ status: "success", value: {} });
      return json({ status: "error", errorData: { code: "READ_TOKEN_INVALID" } });
    },
  }), /sync-auth probe did not reject/);
});

test("default probe uses owner revisions, with an explicit pre-Wave-0 fallback", async () => {
  const calls = [];
  const fetchImpl = async (url, init = {}) => {
    if (url.endsWith("/version")) return new Response("unknown", { status: 200, headers: { "content-type": "text/plain" } });
    const body = JSON.parse(init.body);
    calls.push(body.path);
    if (body.path === "tables:upsertTodo") return json({ status: "error", errorData: { code: "SYNC_UNAUTHORIZED" } });
    return body.args.token === "good-read-token"
      ? json({ status: "success", value: {} })
      : json({ status: "error", errorData: { code: "READ_TOKEN_INVALID" } });
  };
  const options = {
    env: { CONVEX_SELF_HOSTED_URL: APPROVED_CONVEX_ORIGIN, CONVEX_READ_TOKEN: "good-read-token" },
    fetchImpl,
    runCommand: () => ({ status: 0, stdout: "CONVEX_READ_TOKEN=x\nCONVEX_SYNC_TOKEN=y\nCONVEX_READ_TOKEN_NEXT=x2\n", stderr: "" }),
  };
  await assert.rejects(runPreflight(options), /CONVEX_READ_TOKEN_NEXT/);
  await runPreflight({ ...options, allowNextTokens: true });
  assert.equal(calls.includes("tables:getOwnerRevisions"), true);
  calls.length = 0;
  await runPreflight({ ...options, preWave0: true, allowNextTokens: true });
  assert.equal(calls.includes("tables:listTodos"), true);
});

test("structured CONFIG_MISSING fails the preflight", async () => {
  await assert.rejects(runPreflight({
    env: { CONVEX_SELF_HOSTED_URL: APPROVED_CONVEX_ORIGIN, CONVEX_READ_TOKEN: "good-read-token" },
    runCommand: () => ({ status: 0, stdout: "CONVEX_READ_TOKEN=x\nCONVEX_SYNC_TOKEN=y\n", stderr: "" }),
    fetchImpl: async (url) => url.endsWith("/version")
      ? new Response("unknown", { status: 200, headers: { "content-type": "text/plain" } })
      : json({ status: "error", errorData: { code: "CONFIG_MISSING" } }),
  }), /CONFIG_MISSING/);
});

test("structured non-auth codes stay non-auth even when their message says unauthorized", async () => {
  for (const errorData of [
    { code: "VALIDATION_FAILED", message: "Unauthorized: invalid read token" },
    JSON.stringify({ code: "VALIDATION_FAILED", message: "Unauthorized: invalid read token" }),
  ]) {
    await assert.rejects(preflightWith(() => json({ status: "error", errorData })), /auth probe did not match/);
  }
});

test("the CLI rejects a misspelled pre-Wave-0 flag", () => {
  const result = spawnSync(process.execPath, [
    path.resolve(import.meta.dirname, "../vv-deploy-preflight.mjs"),
    "--prewave0",
  ], { encoding: "utf8", env: { ...process.env } });
  assert.equal(result.status, 2);
  assert.match(result.stderr, /unknown flag --prewave0/);
});

test("a symlinked entrypoint does not silently skip execution", async (t) => {
  const root = await mkdtemp(path.join(os.tmpdir(), "vv-preflight-link-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const link = path.join(root, "preflight.mjs");
  await symlink(path.resolve(import.meta.dirname, "../vv-deploy-preflight.mjs"), link);
  const result = spawnSync(process.execPath, [link], { encoding: "utf8", env: { ...process.env } });
  assert.notEqual(result.status, 0);
  assert.match(result.stderr, /FAIL:/);
});
