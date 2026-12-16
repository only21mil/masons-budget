import assert from "node:assert/strict";
import { spawn, spawnSync } from "node:child_process";
import { once } from "node:events";
import { access, mkdtemp, readFile, readdir, rm, stat, symlink, writeFile } from "node:fs/promises";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import test from "node:test";

const repoRoot = path.resolve(import.meta.dirname, "../..");
const script = path.join(repoRoot, "scripts/mint-mobile-pairing-slots.mjs");

test("dry-run validates inputs without a token, request, or file write", async () => {
  const directory = await mkdtemp(path.join(os.tmpdir(), "vv-mobile-pair-dry-"));
  const output = path.join(directory, "pairing-urls.json");
  const b64Output = path.join(directory, "pairing-urls.b64");
  const manifestOutput = path.join(directory, "pairing-urls-slots.json");

  try {
    const result = spawnSync(
      process.execPath,
      [
        script,
        "--dry-run",
        "--build",
        "999",
        "--count",
        "2",
        "--hours",
        "1",
        "--profile",
        "victor",
        "--out",
        output,
      ],
      {
        cwd: repoRoot,
        env: {
          PATH: process.env.PATH,
          HOME: directory,
          CONVEX_SYNC_TOKEN: "",
        },
        encoding: "utf8",
      },
    );

    assert.equal(result.status, 0, result.stderr);
    assert.equal(result.stderr, "");
    assert.match(
      result.stdout,
      /no Convex mutation will be sent and no files will be written/,
    );
    assert.match(result.stdout, /build=999/);
    assert.match(result.stdout, /count=2/);
    assert.match(result.stdout, /hours=1/);
    assert.match(result.stdout, /profile=victor/);
    await assert.rejects(access(output), /ENOENT/);
    await assert.rejects(access(b64Output), /ENOENT/);
    await assert.rejects(access(manifestOutput), /ENOENT/);
  } finally {
    await rm(directory, { recursive: true, force: true });
  }
});

test("defaults new iPhone slots to todos:write and allows explicit none", async () => {
  const directory = await mkdtemp(path.join(os.tmpdir(), "vv-mobile-pair-cap-"));
  const requests = [];
  const server = http.createServer((request, response) => {
    let body = "";
    request.on("data", (chunk) => (body += chunk));
    request.on("end", () => {
      requests.push(JSON.parse(body));
      response.writeHead(200, { "Content-Type": "application/json" });
      const payload = JSON.parse(body);
      response.end(JSON.stringify({ status: "success", value: {
        pairIds: payload.args.slots?.map((slot) => slot.pairId) ?? [],
        expiresAt: payload.args.expiresAt,
      } }));
    });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const preload = path.join(directory, "route-fetch.mjs");
  await writeFile(preload, "const realFetch = globalThis.fetch; globalThis.fetch = (_url, init) => realFetch(process.env.VV_TEST_ROUTE, init);\n");
  async function mint(out, capabilities) {
    const child = spawn(
      process.execPath,
      ["--import", preload, script, "--build", "999", "--count", "1", "--profile", "victor", ...(capabilities ? ["--capabilities", capabilities] : []), "--out", out],
      { cwd: repoRoot, env: { PATH: process.env.PATH, HOME: directory, CONVEX_SYNC_TOKEN: "synthetic-sync-token", VV_TEST_ROUTE: `http://127.0.0.1:${server.address().port}/api/mutation` }, stdio: "ignore" },
    );
    const [status] = await once(child, "close");
    assert.equal(status, 0);
  }
  try {
    await mint(path.join(directory, "default.json"));
    await mint(path.join(directory, "none.json"), "none");
    assert.deepEqual(requests[0].args.capabilities, ["todos:write"]);
    assert.deepEqual(requests[1].args.capabilities, []);
  } finally {
    server.close();
    await rm(directory, { recursive: true, force: true });
  }
});

test("the archive-embedding b64 payload is no longer produced (L-10)", async () => {
  const source = await readFile(script, "utf8");
  assert.ok(
    !/writeFileSync\([^)]*\.b64/.test(source),
    "mint script must not write a base64 claim-secret payload",
  );
  assert.ok(
    !/MC2_BUNDLED_PAIRING_URLS_B64\s*=/.test(source),
    "mint script must not instruct feeding distributable archive manifests",
  );
  assert.match(source, /redacted slot manifest/);
});

test("refuses unapproved origins and redirects before writing any credential", async () => {
  const directory = await mkdtemp(path.join(os.tmpdir(), "vv-mobile-pair-origin-"));
  const outputDir = path.join(directory, "out");
  const syncToken = "synthetic-sync-token-for-origin-test";

  // Every child fetch is routed to this local server, which redirects the
  // credential-bearing POST. No request may leave the machine.
  const requestedPaths = [];
  const server = http.createServer((request, response) => {
    request.resume();
    requestedPaths.push(request.url);
    if (request.url === "/api/mutation") {
      response.writeHead(307, { Location: "/redirected" }).end();
      return;
    }
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({ status: "success", value: null }));
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const preload = path.join(directory, "route-fetch.mjs");
  await writeFile(
    preload,
    "const realFetch = globalThis.fetch;\n" +
      "globalThis.fetch = (_url, init) => realFetch(process.env.VV_TEST_ROUTE, init);\n",
  );

  async function mint(convexUrl) {
    const env = {
      PATH: process.env.PATH,
      HOME: directory,
      CONVEX_SYNC_TOKEN: syncToken,
      VV_TEST_ROUTE: `http://127.0.0.1:${server.address().port}/api/mutation`,
      ...(convexUrl === undefined ? {} : { CONVEX_URL: convexUrl }),
    };
    const child = spawn(
      process.execPath,
      [
        "--import",
        preload,
        script,
        "--build",
        "999",
        "--count",
        "1",
        "--profile",
        "victor",
        "--out",
        path.join(outputDir, "pairing-urls.json"),
      ],
      { cwd: repoRoot, env, stdio: ["ignore", "pipe", "pipe"] },
    );
    let output = "";
    child.stdout.on("data", (chunk) => (output += chunk));
    child.stderr.on("data", (chunk) => (output += chunk));
    const [status] = await once(child, "close");
    return { status, output };
  }

  try {
    for (const convexUrl of [
      "https://framework-desktop.tail69757d.ts.net",
      "http://victors-macbook-pro.tail69757d.ts.net",
      "https://example.invalid",
      "https://user:pass@victors-macbook-pro.tail69757d.ts.net",
      "https://victors-macbook-pro.tail69757d.ts.net/path",
    ]) {
      const result = await mint(convexUrl);
      assert.equal(result.status, 2, convexUrl);
      assert.match(result.output, /CONVEX_URL must be exactly/);
      assert.doesNotMatch(result.output, new RegExp(syncToken));
    }
    assert.deepEqual(requestedPaths, []);

    const redirected = await mint(undefined);
    assert.notEqual(redirected.status, 0);
    assert.deepEqual(requestedPaths, ["/api/mutation", "/api/mutation", "/api/mutation", "/api/mutation", "/api/mutation"]);
    await assert.rejects(readdir(outputDir), /ENOENT/);
  } finally {
    server.close();
    await rm(directory, { recursive: true, force: true });
  }
});

test("writes two distinct new private outputs and never replaces existing ones", async () => {
  const directory = await mkdtemp(path.join(os.tmpdir(), "vv-mobile-pair-out-"));

  // Every child fetch is routed to this local server; no request leaves the machine.
  let requests = 0;
  const server = http.createServer((request, response) => {
    let body = "";
    request.on("data", (chunk) => (body += chunk));
    request.on("end", () => {
      requests += 1;
      const { args } = JSON.parse(body);
      response.writeHead(200, { "Content-Type": "application/json" });
      response.end(JSON.stringify({ status: "success", value: {
        pairIds: args.slots?.map((slot) => slot.pairId) ?? [],
        expiresAt: args.expiresAt,
      } }));
    });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const preload = path.join(directory, "route-fetch.mjs");
  await writeFile(
    preload,
    "const realFetch = globalThis.fetch;\n" +
      "globalThis.fetch = (_url, init) => realFetch(process.env.VV_TEST_ROUTE, init);\n",
  );

  async function mint(out) {
    const child = spawn(
      process.execPath,
      ["--import", preload, script, "--build", "999", "--count", "1", "--profile", "victor", "--out", out],
      {
        cwd: repoRoot,
        env: {
          PATH: process.env.PATH,
          HOME: directory,
          CONVEX_SYNC_TOKEN: "synthetic-sync-token-for-output-test",
          VV_TEST_ROUTE: `http://127.0.0.1:${server.address().port}/api/mutation`,
        },
        stdio: "ignore",
      },
    );
    const [status] = await once(child, "close");
    return status;
  }

  try {
    for (const name of ["pairing-urls", "pairing-urls.JSON"]) {
      assert.equal(await mint(path.join(directory, "suffix", name)), 2, name);
    }
    await assert.rejects(readdir(path.join(directory, "suffix")), /ENOENT/);

    const existingOut = path.join(directory, "existing-out.json");
    await writeFile(existingOut, "prior\n", { mode: 0o644 });
    const existingManifestOut = path.join(directory, "existing-manifest.json");
    await writeFile(path.join(directory, "existing-manifest-slots.json"), "prior\n", { mode: 0o644 });
    const linkedOut = path.join(directory, "linked-out.json");
    await symlink(existingOut, linkedOut);
    const danglingOut = path.join(directory, "dangling-out.json");
    await symlink(path.join(directory, "missing-target.json"), danglingOut);
    for (const out of [existingOut, existingManifestOut, linkedOut, danglingOut]) {
      assert.equal(await mint(out), 2, path.basename(out));
    }
    assert.equal(await readFile(existingOut, "utf8"), "prior\n");
    assert.equal((await stat(existingOut)).mode & 0o777, 0o644);
    await assert.rejects(access(existingManifestOut), /ENOENT/);
    assert.equal(requests, 0);

    const out = path.join(directory, "fresh", "pairing-urls.json");
    assert.equal(await mint(out), 0);
    const manifest = path.join(directory, "fresh", "pairing-urls-slots.json");
    assert.equal(JSON.parse(await readFile(out, "utf8")).length, 1);
    assert.equal(JSON.parse(await readFile(manifest, "utf8")).slots.length, 1);
    assert.equal((await stat(out)).mode & 0o777, 0o600);
    assert.equal((await stat(manifest)).mode & 0o777, 0o600);
    assert.equal(requests, 1);
  } finally {
    server.close();
    await rm(directory, { recursive: true, force: true });
  }
});

test("rejects malformed batch results before writing either private output", async () => {
  const directory = await mkdtemp(path.join(os.tmpdir(), "vv-mobile-pair-schema-"));
  const requests = [];
  const server = http.createServer((request, response) => {
    let body = "";
    request.on("data", (chunk) => (body += chunk));
    request.on("end", () => {
      const payload = JSON.parse(body);
      requests.push(payload.path);
      response.writeHead(200, { "Content-Type": "application/json" });
      if (payload.path === "dataFiles:cancelMobilePairings") {
        response.end(JSON.stringify({ status: "success", value: { cancelled: 1, alreadyClaimed: [], notFound: 0 } }));
      } else {
        response.end(JSON.stringify({ status: "success", value: { pairIds: ["wrong-pair-id"], expiresAt: payload.args.expiresAt } }));
      }
    });
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const preload = path.join(directory, "route-fetch.mjs");
  await writeFile(preload, "const realFetch = globalThis.fetch; globalThis.fetch = (_url, init) => realFetch(process.env.VV_TEST_ROUTE, init);\n");
  const output = path.join(directory, "pairing-urls.json");
  try {
    const child = spawn(
      process.execPath,
      ["--import", preload, script, "--build", "999", "--count", "1", "--profile", "victor", "--out", output],
      {
        cwd: repoRoot,
        env: {
          PATH: process.env.PATH,
          HOME: directory,
          CONVEX_SYNC_TOKEN: "synthetic-sync-token",
          VV_TEST_ROUTE: `http://127.0.0.1:${server.address().port}/api/mutation`,
        },
        stdio: ["ignore", "pipe", "pipe"],
      },
    );
    const [status] = await once(child, "close");
    assert.notEqual(status, 0);
    assert.deepEqual(requests, ["dataFiles:createMobilePairings", "dataFiles:cancelMobilePairings"]);
    await assert.rejects(access(output), /ENOENT/);
    await assert.rejects(access(output.replace(/\.json$/, "-slots.json")), /ENOENT/);
  } finally {
    server.close();
    await rm(directory, { recursive: true, force: true });
  }
});
