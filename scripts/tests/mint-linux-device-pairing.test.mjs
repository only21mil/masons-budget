import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import { lstat, mkdtemp, readFile, readlink, stat, symlink, writeFile } from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import test from "node:test";

import {
  APPROVED_CONVEX_ORIGIN,
  CANCEL_RETRY_DELAYS_MS,
  LINUX_DEVICE_CAPABILITIES,
  RESPONSE_LIMIT_BYTES,
  approvedConvexOrigin,
  main,
  mintLinuxDevicePairing,
} from "../mint-linux-device-pairing.mjs";

const repoRoot = path.resolve(import.meta.dirname, "../..");
const script = path.join(repoRoot, "scripts/mint-linux-device-pairing.mjs");

async function destination(prefix = "vv-linux-pair-") {
  const directory = await mkdtemp(path.join(os.tmpdir(), prefix));
  return path.join(directory, "pairing.json");
}

function successResponseFor(request) {
  const body = JSON.parse(request.body);
  return new Response(
    JSON.stringify({
      status: "success",
      value: {
        pairId: body.args.pairId,
        expiresAt: body.args.expiresAt,
      },
    }),
    {
      status: 200,
      headers: { "Content-Type": "application/json" },
    },
  );
}

test("dry-run generates no secret, writes no file, and needs no token", async () => {
  const output = await destination("vv-linux-pair-dry-");
  const result = spawnSync(
    process.execPath,
    [script, "--dry-run", "--profile", "victor", "--out", output],
    {
      cwd: repoRoot,
      env: {
        PATH: process.env.PATH,
        HOME: path.dirname(output),
        CONVEX_SYNC_TOKEN: "",
      },
      encoding: "utf8",
    },
  );
  assert.equal(result.status, 0);
  assert.match(result.stdout, /no request, file write, or secret generation/);
  await assert.rejects(readFile(output), /ENOENT/);
});

test("production mint requires the token in the process environment", async () => {
  const output = await destination("vv-linux-pair-env-");
  await assert.rejects(
    main(["--profile", "victor", "--out", output], {
      HOME: path.dirname(output),
      CONVEX_SYNC_TOKEN: "",
    }),
    /CONVEX_SYNC_TOKEN is required/,
  );
  await assert.rejects(readFile(output), /ENOENT/);

  const source = await readFile(script, "utf8");
  assert.doesNotMatch(source, /\.env\.local/);
});

test("help documents the approved host environment-loading pattern", () => {
  const result = spawnSync(process.execPath, [script, "--help"], {
    cwd: repoRoot,
    env: { PATH: process.env.PATH },
    encoding: "utf8",
  });
  assert.equal(result.status, 0);
  assert.match(result.stdout, /CONVEX_SYNC_TOKEN in the process environment/);
  assert.match(
    result.stdout,
    /export CONVEX_SYNC_TOKEN="\$\("\$HOME\/\.config\/sats\/read-canon\.sh" get CONVEX_SYNC_TOKEN\)"/,
  );
  assert.doesNotMatch(result.stdout, /secrets\.env/);
  assert.doesNotMatch(result.stdout, /keen-elephant/);
});

test("accepts only the exact approved HTTPS household origin", () => {
  assert.equal(
    approvedConvexOrigin(APPROVED_CONVEX_ORIGIN),
    APPROVED_CONVEX_ORIGIN,
  );
  assert.equal(
    approvedConvexOrigin(`${APPROVED_CONVEX_ORIGIN}/`),
    APPROVED_CONVEX_ORIGIN,
  );
  for (const unsafe of [
    "https://framework-desktop.tail69757d.ts.net",
    "http://keen-elephant-452.convex.cloud",
    "https://user@keen-elephant-452.convex.cloud",
    "https://victors-macbook-pro.tail69757d.ts.net:443",
    "https://victors-macbook-pro.tail69757d.ts.net:444",
    "https://victors-macbook-pro.tail69757d.ts.net/not-the-origin",
    "https://victors-macbook-pro.tail69757d.ts.net?next=evil",
    "https://victors-macbook-pro.tail69757d.ts.net#fragment",
    "https://victors-macbook-pro.tail69757d.ts.net.evil.example",
    "https://evilkeen-elephant-452.convex.cloud",
  ]) {
    assert.throws(() => approvedConvexOrigin(unsafe), /exactly|approved/);
  }
});

test("trusted mint sends all four grants and writes one raw unprinted pairing code 0600", async () => {
  const output = await destination();
  const token = "test-only-random-sync-token";
  const requests = [];
  const result = await mintLinuxDevicePairing({
    convexUrl: APPROVED_CONVEX_ORIGIN,
    syncToken: token,
    name: "Test Linux",
    profile: "victor",
    hours: 24,
    output,
    now: 1_000,
    randomBytes: (size) => Buffer.alloc(size, size),
    fetchImpl: async (url, request) => {
      requests.push({ url, ...request });
      return successResponseFor(request);
    },
  });

  assert.deepEqual(result, { output });
  assert.equal(requests.length, 1);
  assert.equal(requests[0].url, `${APPROVED_CONVEX_ORIGIN}/api/mutation`);
  assert.equal(requests[0].redirect, "error");
  assert.ok(requests[0].signal instanceof AbortSignal);
  const requestBody = JSON.parse(requests[0].body);
  assert.equal(requestBody.path, "dataFiles:createMobilePairing");
  assert.equal(requestBody.args.token, token);
  assert.deepEqual(requestBody.args.capabilities, LINUX_DEVICE_CAPABILITIES);
  assert.equal(requestBody.args.profile, "victor");

  const artifactText = await readFile(output, "utf8");
  const artifact = JSON.parse(artifactText);
  assert.match(artifact.pairingCode, /^linux-[^.]+\.[A-Za-z0-9_-]+$/);
  assert.equal(artifactText.includes(token), false);
  assert.equal(artifact.convexUrl, undefined);
  assert.equal(artifact.pairId, undefined);
  assert.equal(artifact.profile, "victor");
  assert.equal((await stat(output)).mode & 0o777, 0o600);
});

test("a redirect is rejected without issuing a second request", async () => {
  const output = await destination("vv-linux-pair-redirect-");
  let requests = 0;
  await assert.rejects(
    mintLinuxDevicePairing({
      convexUrl: APPROVED_CONVEX_ORIGIN,
      syncToken: "test-token",
      name: "Test Linux",
      profile: "victor",
      hours: 24,
      output,
      fetchImpl: async (_url, request) => {
        requests += 1;
        assert.equal(request.redirect, "error");
        if (requests > 1) {
          return new Response(JSON.stringify({ status: "success", value: { cancelled: 1, alreadyClaimed: [], notFound: 0 } }), { status: 200 });
        }
        return new Response(null, {
          status: 307,
          headers: { Location: "https://attacker.example/steal" },
        });
      },
    }),
    /failed \(307\)/,
  );
  assert.equal(requests, 2, "the failed mint must be followed by a verified cancellation request");
  await assert.rejects(readFile(output), /ENOENT/);
});

test("caps lifetime at 24 hours and cancels a pairing when the request outcome is unknown", async () => {
  const output = await destination("vv-linux-pair-unknown-");
  await assert.rejects(
    mintLinuxDevicePairing({
      convexUrl: APPROVED_CONVEX_ORIGIN,
      syncToken: "test-token",
      name: "Test Linux",
      profile: "victor",
      hours: 25,
      output,
      fetchImpl: async () => successResponseFor({ body: JSON.stringify({ args: { pairId: "unused" } }) }),
    }),
    /at most 24/,
  );

  const requests = [];
  await assert.rejects(
    mintLinuxDevicePairing({
      convexUrl: APPROVED_CONVEX_ORIGIN,
      syncToken: "test-token",
      name: "Test Linux",
      profile: "victor",
      hours: 24,
      output,
      fetchImpl: async (url, request) => {
        requests.push({ url, request });
        if (requests.length === 1) throw new Error("synthetic timeout");
        return new Response(JSON.stringify({ status: "success", value: { cancelled: 1, alreadyClaimed: [], notFound: 0 } }), { status: 200 });
      },
    }),
    /request failed/,
  );
  assert.equal(requests.length, 2);
  assert.equal(JSON.parse(requests[1].request.body).path, "dataFiles:cancelMobilePairings");
  assert.equal(JSON.parse(requests[1].request.body).args.pairIds.length, 1);
});

test("oversized, malformed, and wrong-schema responses write no artifact", async () => {
  const cases = [
    {
      name: "oversized",
      response: new Response("x".repeat(RESPONSE_LIMIT_BYTES + 1), {
        status: 200,
      }),
      error: /size limit/,
    },
    {
      name: "malformed",
      response: new Response("{definitely-not-json", { status: 200 }),
      error: /valid JSON/,
    },
    {
      name: "wrong-schema",
      response: new Response(JSON.stringify({ status: "success", value: {} }), {
        status: 200,
      }),
      error: /expected schema/,
    },
  ];

  for (const fixture of cases) {
    const output = await destination(`vv-linux-pair-${fixture.name}-`);
    let calls = 0;
    await assert.rejects(
      mintLinuxDevicePairing({
        convexUrl: APPROVED_CONVEX_ORIGIN,
        syncToken: "test-token",
        name: "Test Linux",
        profile: "victor",
        hours: 24,
        output,
        fetchImpl: async () => {
          calls += 1;
          if (calls === 1) return fixture.response;
          return new Response(JSON.stringify({ status: "success", value: { cancelled: 1, alreadyClaimed: [], notFound: 0 } }), { status: 200 });
        },
      }),
      fixture.error,
    );
    await assert.rejects(readFile(output), /ENOENT/);
  }
});

test("an unusable destination parent fails preflight before any slot is minted", async () => {
  const directory = await mkdtemp(path.join(os.tmpdir(), "vv-linux-pair-output-failure-"));
  const parentFile = path.join(directory, "parent-file");
  await writeFile(parentFile, "not-a-directory\n");
  const output = path.join(parentFile, "pairing.json");
  let requests = 0;
  await assert.rejects(
    mintLinuxDevicePairing({
      convexUrl: APPROVED_CONVEX_ORIGIN,
      syncToken: "test-token",
      name: "Test Linux",
      profile: "victor",
      hours: 24,
      output,
      fetchImpl: async () => {
        requests += 1;
        throw new Error("no request may be sent");
      },
    }),
    /ENOTDIR|not a directory/,
  );
  assert.equal(requests, 0);
  await assert.rejects(readFile(output), /ENOENT|ENOTDIR/);
});

test("output setup failure after minting cancels the server slot and leaves no partial secret", async () => {
  const output = await destination("vv-linux-pair-mkdir-failure-");
  const requests = [];
  const fileSystem = {
    ...fs,
    mkdirSync() {
      throw Object.assign(new Error("EACCES: synthetic mkdir failure"), { code: "EACCES" });
    },
  };
  await assert.rejects(
    mintLinuxDevicePairing({
      convexUrl: APPROVED_CONVEX_ORIGIN,
      syncToken: "test-token",
      name: "Test Linux",
      profile: "victor",
      hours: 24,
      output,
      fileSystem,
      fetchImpl: async (url, request) => {
        requests.push({ url, request });
        if (requests.length === 1) return successResponseFor(request);
        return new Response(JSON.stringify({ status: "success", value: { cancelled: 1, alreadyCancelled: 0, alreadyClaimed: [], notFound: 0 } }), { status: 200 });
      },
    }),
    /EACCES/,
  );
  assert.equal(requests.length, 2);
  assert.equal(JSON.parse(requests[1].request.body).path, "dataFiles:cancelMobilePairings");
  await assert.rejects(readFile(output), /ENOENT/);
});

const cancelledResponse = (value = { cancelled: 1, alreadyCancelled: 0, alreadyClaimed: [], notFound: 0 }) =>
  new Response(JSON.stringify({ status: "success", value }), { status: 200 });

function mintArgs(output, fetchImpl, extra = {}) {
  return {
    convexUrl: APPROVED_CONVEX_ORIGIN,
    syncToken: "test-token",
    name: "Test Linux",
    profile: "victor",
    hours: 24,
    output,
    fetchImpl,
    ...extra,
  };
}

test("a dangling symlink at the destination stops the run before any slot is minted", async () => {
  const output = await destination("vv-linux-pair-dangling-");
  const target = path.join(path.dirname(output), "missing-target.json");
  await symlink(target, output);
  let requests = 0;
  await assert.rejects(
    mintLinuxDevicePairing(mintArgs(output, async () => {
      requests += 1;
      throw new Error("no request may be sent");
    })),
    /Refusing to overwrite/,
  );
  assert.equal(requests, 0);
  assert.equal((await lstat(output)).isSymbolicLink(), true);
  assert.equal(await readlink(output), target);
  await assert.rejects(readFile(target), /ENOENT/);
});

test("a mid-write failure removes the partial secret file and cancels the slot", async () => {
  for (const code of ["ENOSPC", "EIO"]) {
    const output = await destination(`vv-linux-pair-${code.toLowerCase()}-`);
    const requests = [];
    let partialBytes = 0;
    const fileSystem = {
      ...fs,
      writeSync(fd, buffer, offset, length) {
        // Land a real partial secret on disk, then fail the next chunk.
        if (partialBytes === 0) {
          partialBytes = fs.writeSync(fd, buffer, offset, Math.min(length, 16));
          return partialBytes;
        }
        throw Object.assign(new Error(`${code}: synthetic write failure`), { code });
      },
    };
    await assert.rejects(
      mintLinuxDevicePairing(mintArgs(output, async (url, request) => {
        requests.push(JSON.parse(request.body).path);
        return requests.length === 1 ? successResponseFor(request) : cancelledResponse();
      }, { fileSystem })),
      new RegExp(code),
    );
    assert.equal(partialBytes, 16, "the fault must strike after part of the secret was written");
    assert.deepEqual(requests, ["dataFiles:createMobilePairing", "dataFiles:cancelMobilePairings"]);
    await assert.rejects(lstat(output), /ENOENT/);
  }
});

test("a close failure after a failed write keeps the write error and still cleans up", async () => {
  const output = await destination("vv-linux-pair-close-");
  const fileSystem = {
    ...fs,
    writeSync() {
      throw Object.assign(new Error("EIO: synthetic write failure"), { code: "EIO" });
    },
    closeSync(fd) {
      fs.closeSync(fd);
      throw Object.assign(new Error("EBADF: synthetic close failure"), { code: "EBADF" });
    },
  };
  let calls = 0;
  await assert.rejects(
    mintLinuxDevicePairing(mintArgs(output, async (url, request) => {
      calls += 1;
      return calls === 1 ? successResponseFor(request) : cancelledResponse();
    }, { fileSystem })),
    /EIO: synthetic write failure/,
  );
  await assert.rejects(lstat(output), /ENOENT/);
});

test("a destination raced in after preflight is refused and never removed", async () => {
  const output = await destination("vv-linux-pair-race-");
  const target = path.join(path.dirname(output), "elsewhere.json");
  const fileSystem = {
    ...fs,
    openSync(file, flags, mode) {
      fs.symlinkSync(target, file);
      return fs.openSync(file, flags, mode);
    },
  };
  let calls = 0;
  await assert.rejects(
    mintLinuxDevicePairing(mintArgs(output, async (url, request) => {
      calls += 1;
      return calls === 1 ? successResponseFor(request) : cancelledResponse();
    }, { fileSystem })),
    /EEXIST/,
  );
  assert.equal(calls, 2, "the minted slot must still be cancelled");
  assert.equal(await readlink(output), target, "a file this run did not create is left alone");
  await assert.rejects(readFile(target), /ENOENT/);
});

test("a retried cancellation verifies a slot the lost first attempt already cancelled", async () => {
  const output = await destination("vv-linux-pair-lost-cancel-");
  const requests = [];
  await assert.rejects(
    mintLinuxDevicePairing(mintArgs(output, async (url, request) => {
      const body = JSON.parse(request.body);
      requests.push(body.path);
      if (requests.length === 1) return new Response("unavailable", { status: 503 });
      // Attempt 1 cancelled the slot on the server, but its response was lost.
      if (requests.length === 2) throw new Error("synthetic connection reset");
      return cancelledResponse({ cancelled: 0, alreadyCancelled: 1, alreadyClaimed: [], notFound: 0 });
    })),
    /failed \(503\)/,
  );
  // Verified on the second attempt: no third cancellation request was needed.
  assert.deepEqual(requests, [
    "dataFiles:createMobilePairing",
    "dataFiles:cancelMobilePairings",
    "dataFiles:cancelMobilePairings",
  ]);
  assert.ok(CANCEL_RETRY_DELAYS_MS.length > 2);
  await assert.rejects(readFile(output), /ENOENT/);
});

test("an unaccounted cancellation response is retried until the attempts run out", async () => {
  const output = await destination("vv-linux-pair-unverified-cancel-");
  const requests = [];
  await assert.rejects(
    mintLinuxDevicePairing(mintArgs(output, async (url, request) => {
      requests.push(JSON.parse(request.body).path);
      if (requests.length === 1) return new Response("unavailable", { status: 503 });
      return cancelledResponse({ cancelled: 0, alreadyCancelled: 0, alreadyClaimed: [], notFound: 0 });
    })),
    /failed \(503\)/,
  );
  assert.equal(requests.length, 1 + CANCEL_RETRY_DELAYS_MS.length);
});
