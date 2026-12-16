#!/usr/bin/env node
// Mint mobile pairing slots for a Vogel Vault build (SAT-1508).
//
// Creates N one-time pairing slots in Convex (dataFiles:createMobilePairings)
// and writes the matching app pairing URLs to a private file. The URLs embed
// the pair secret; the server stores only a domain-separated SHA-256 digest of
// the pairing proof sha256hex(pairId.secret), never the secret. The app's
// MC2MobileWritebackClient.pairFragment parses `#pair=<pairId>.<secret>` and
// sends (pairId, sha256hex(rawPair)) to claimMobilePairing.
//
// SECURITY (audit 2026-09-02, L-10): each pairing URL is a complete claim
// credential for a slot that lives at most 24 hours. They are therefore minted ON DEMAND, one
// install at a time, and delivered out of band to that install only. This
// script deliberately no longer produces the base64 payload that the build
// pipeline embedded in distributable archives via MC2_BUNDLED_PAIRING_URLS_B64
// — anyone who could extract a distributed binary could claim a slot. A
// redacted manifest (pairIds, no secrets) is written for records and support.
//
// SECURITY: never print the URLs/base64 to stdout in agent sessions — they are
// claim secrets. They are written 0600 to --out.
//
// Usage:
//   node scripts/mint-mobile-pairing-slots.mjs --build 38 [--count 8] [--hours 24] --profile <p> \
//     [--out /path/vv-build38-pairing-urls.json]

import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

import {
  APPROVED_CONVEX_ORIGIN,
  approvedConvexOrigin,
} from "./mint-linux-device-pairing.mjs";

const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const deviceProfiles = ["victor", "rachel", "mason", "maddox"];
const deviceCapabilities = [
  "todos:write",
  "transactions:write",
  "budget:write",
  "bitcoin:write",
];
export const PAIRING_REQUEST_TIMEOUT_MS = 10_000;

function parseEnvFile(file) {
  const out = {};
  if (!fs.existsSync(file)) return out;
  for (const line of fs.readFileSync(file, "utf8").split("\n")) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith("#")) continue;
    const m = trimmed.match(/^([A-Z0-9_]+)=(.*)$/);
    if (!m) continue;
    out[m[1]] = m[2]
      .replace(/\s+#.*$/, "")
      .replace(/^["']|["']$/g, "")
      .trim();
  }
  return out;
}

const args = process.argv.slice(2);
function argValue(name, fallback) {
  const i = args.indexOf(name);
  return i >= 0 && args[i + 1] != null ? args[i + 1] : fallback;
}

function usage() {
  console.log(`Usage:
  node scripts/mint-mobile-pairing-slots.mjs --build <n> [options]

Options:
  --build <n>   Build number used in pairId naming. Required.
  --count <n>   Number of one-time URLs to mint. Default: 8.
  --hours <n>   Expiration window in hours (1-24). Default: 24.
  --profile <p> Required credential-bound task profile.
  --capabilities <list|none> Comma-separated grants. Default: todos:write.
  --out <path>  Private output JSON path. Default: ~/.openclaw/private/vogel-vault-pairing/vv-build<n>-pairing-urls.json
  --dry-run     Validate arguments and show destination paths without minting or writing files.

Requires CONVEX_SYNC_TOKEN in .env.local or env.
CONVEX_URL defaults to ${APPROVED_CONVEX_ORIGIN}.
Writes the private pairing URL JSON (0600) and a redacted slot manifest (0600,
pairIds only) — pairing URLs are per-install claim secrets and are NEVER
embedded in distributable archives.
`);
}

if (args.includes("--help") || args.includes("-h")) {
  usage();
  process.exit(0);
}

const build = argValue("--build", null);
if (!build) {
  console.error("ERROR: --build <n> is required (used in pairId naming).");
  process.exit(2);
}
if (!/^\d+$/.test(build)) {
  console.error("ERROR: --build must be a positive integer build number.");
  process.exit(2);
}
const count = Number(argValue("--count", "8"));
if (args.includes("--days")) {
  console.error("ERROR: --days was removed; pairing slots live at most 24 hours (--hours).");
  process.exit(2);
}
const hours = Number(argValue("--hours", "24"));
const profile = argValue("--profile", null);
const capabilitiesArg = argValue("--capabilities", "todos:write");
const dryRun = args.includes("--dry-run");
if (!Number.isInteger(count) || count < 1 || count > 50) {
  console.error("ERROR: --count must be an integer from 1 to 50.");
  process.exit(2);
}
if (!Number.isInteger(hours) || hours < 1 || hours > 24) {
  console.error("ERROR: --hours must be an integer from 1 to 24.");
  process.exit(2);
}
if (profile === null || !deviceProfiles.includes(profile)) {
  console.error(`ERROR: --profile must be one of: ${deviceProfiles.join(", ")}.`);
  process.exit(2);
}
let capabilities;
if (capabilitiesArg === "none") {
  capabilities = [];
} else {
  capabilities = capabilitiesArg.split(",").map((capability) => capability.trim());
  if (
    capabilities.length === 0 ||
    capabilities.some((capability) => !deviceCapabilities.includes(capability)) ||
    new Set(capabilities).size !== capabilities.length
  ) {
    console.error(
      `ERROR: --capabilities must be none or a comma list of: ${deviceCapabilities.join(", ")}.`,
    );
    process.exit(2);
  }
}
const outFile = argValue(
  "--out",
  path.join(
    process.env.HOME || "~",
    ".openclaw",
    "private",
    "vogel-vault-pairing",
    `vv-build${build}-pairing-urls.json`,
  ),
);
if (!outFile.endsWith(".json")) {
  console.error("ERROR: --out must end in .json so the redacted manifest gets its own path.");
  process.exit(2);
}
// Redacted manifest: identifies the slots for records and support without
// carrying any claim secret. Kept out of any distributable archive by policy.
const manifestFile = outFile.replace(/\.json$/, "-slots.json");

const env = { ...parseEnvFile(path.join(repoRoot, ".env.local")), ...process.env };
let convexUrl;
try {
  convexUrl = approvedConvexOrigin(env.CONVEX_URL || APPROVED_CONVEX_ORIGIN);
} catch (error) {
  console.error(`ERROR: ${error.message}`);
  process.exit(2);
}
const syncToken = env.CONVEX_SYNC_TOKEN || "";
if (!dryRun && !syncToken) {
  console.error("ERROR: CONVEX_SYNC_TOKEN required (.env.local or env).");
  process.exit(2);
}

if (dryRun) {
  console.log("DRY RUN: no Convex mutation will be sent and no files will be written.");
  console.log(`convexUrl=${convexUrl}`);
  console.log(`build=${build}`);
  console.log(`count=${count}`);
  console.log(`hours=${hours}`);
  console.log(`profile=${profile}`);
  console.log(`capabilities=${capabilities.length === 0 ? "none" : capabilities.join(",")}`);
  console.log(`out=${outFile}`);
  console.log(`redacted-manifest=${manifestFile}`);
  process.exit(0);
}

// lstat, not existsSync: a dangling symlink must also stop the run before any
// slot is minted, or the exclusive write below fails after minting.
const pathTaken = (file) => fs.lstatSync(file, { throwIfNoEntry: false }) !== undefined;
if (pathTaken(outFile) || pathTaken(manifestFile)) {
  console.error("ERROR: Refusing to overwrite an existing pairing output file.");
  process.exit(2);
}

function b64url(bytes) {
  return Buffer.from(bytes)
    .toString("base64")
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/, "");
}

async function convexMutation(fnPath, fnArgs) {
  const resp = await fetch(`${convexUrl}/api/mutation`, {
    method: "POST",
    redirect: "error",
    signal: AbortSignal.timeout(PAIRING_REQUEST_TIMEOUT_MS),
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ path: fnPath, args: fnArgs, format: "json" }),
  });
  if (!resp.ok) {
    throw new Error(`${fnPath} failed with HTTP ${resp.status}`);
  }
  let body;
  try {
    body = await resp.json();
  } catch {
    // No response snippet: the body may echo request arguments.
    throw new Error(`${fnPath} returned invalid JSON (HTTP ${resp.status})`);
  }
  if (body?.status !== "success") {
    // Never interpolate server-authored errorMessage text; Convex validation
    // errors can echo request arguments such as the token or a proof hash.
    const code =
      typeof body?.errorData?.code === "string" && /^[A-Z0-9_]{1,64}$/.test(body.errorData.code)
        ? body.errorData.code
        : null;
    throw new Error(`${fnPath} failed${code ? ` (${code})` : ` (HTTP ${resp.status})`}`);
  }
  return body.value;
}

async function cancelPairings(pairIds) {
  let lastError;
  for (const delay of [0, 1000, 2000, 4000]) {
    if (delay) await new Promise((resolve) => setTimeout(resolve, delay));
    try {
      const result = await convexMutation("dataFiles:cancelMobilePairings", { pairIds, token: syncToken });
      // Every requested slot must land in exactly one bucket; anything else is
      // an unverified cancellation, so throw and let the retry loop run again.
      const isCount = (n) => Number.isInteger(n) && n >= 0;
      const buckets = result !== null && typeof result === "object"
        ? [result.cancelled, result.alreadyCancelled ?? 0, Array.isArray(result.alreadyClaimed) ? result.alreadyClaimed.length : NaN, result.notFound]
        : [NaN];
      if (!buckets.every(isCount) || buckets.reduce((sum, n) => sum + n, 0) !== pairIds.length) {
        throw new Error("dataFiles:cancelMobilePairings returned an unverified cancellation result.");
      }
      console.log(`cancelled=${result.cancelled} alreadyCancelled=${result.alreadyCancelled ?? 0} alreadyClaimed=${result.alreadyClaimed?.length ?? 0} notFound=${result.notFound}`);
      return result;
    } catch (error) { lastError = error; }
  }
  throw lastError instanceof Error ? lastError : new Error("Pairing orphan cleanup failed.");
}

const expiresAt = Date.now() + hours * 60 * 60 * 1000;
const urls = [];
const redactedSlots = [];
const slots = [];

for (let i = 1; i <= count; i++) {
  const pairId = `vv${build}-slot-${i}-${b64url(crypto.randomBytes(6))}`;
  const secret = b64url(crypto.randomBytes(24));
  const rawPair = `${pairId}.${secret}`;
  const proofHash = crypto.createHash("sha256").update(rawPair, "utf8").digest("hex");
  slots.push({ pairId, proofHash });
  urls.push(`${convexUrl}/#pair=${rawPair}`);
  redactedSlots.push({ pairId, expiresAt });
}

// Only files this run created are ever removed on failure. Exclusive create
// ("wx" also refuses symlinks) means a destination that appeared after
// preflight fails with EEXIST and is left untouched.
const createdOutputs = [];
function writeExclusive(file, text) {
  const contents = Buffer.from(text, "utf8");
  const fd = fs.openSync(file, "wx", 0o600);
  createdOutputs.push(file);
  let written = false;
  try {
    let offset = 0;
    while (offset < contents.length) {
      offset += fs.writeSync(fd, contents, offset, contents.length - offset);
    }
    fs.fchmodSync(fd, 0o600);
    written = true;
  } finally {
    try {
      fs.closeSync(fd);
    } catch (closeError) {
      // A close failure after a write failure must not mask the write failure.
      if (written) throw closeError;
    }
  }
}

try {
  const result = await convexMutation("dataFiles:createMobilePairings", {
    slots,
    expiresAt,
    createdBy: `SAT-1508 build${build}`,
    capabilities,
    profile,
    token: syncToken,
  });
  const expectedPairIds = slots.map((slot) => slot.pairId);
  if (
    !result ||
    !Array.isArray(result.pairIds) ||
    result.pairIds.length !== expectedPairIds.length ||
    result.pairIds.some((pairId) => typeof pairId !== "string" || pairId.length === 0) ||
    result.pairIds.some((pairId, index) => pairId !== expectedPairIds[index]) ||
    !Number.isFinite(result.expiresAt) ||
    result.expiresAt <= 0 ||
    result.expiresAt !== expiresAt
  ) {
    throw new Error("dataFiles:createMobilePairings returned an invalid pairing result.");
  }
  fs.mkdirSync(path.dirname(outFile), { recursive: true, mode: 0o700 });
  writeExclusive(outFile, JSON.stringify(urls, null, 2) + "\n");
  writeExclusive(manifestFile, JSON.stringify({ build, profile, mintedAt: new Date().toISOString(), expiresAt, note: "Redacted pairing slot manifest — no claim secrets. Distributable.", slots: redactedSlots }, null, 2) + "\n");
} catch {
  // Contract 1 §1.6: print only the cancellation summary (from cancelPairings),
  // never the failure message, then exit 1.
  try { await cancelPairings(slots.map((slot) => slot.pairId)); } catch { /* summary unavailable; print nothing else */ }
  for (const output of createdOutputs) {
    try { fs.unlinkSync(output); } catch { /* best effort */ }
  }
  process.exit(1);
}

console.log(`wrote ${urls.length} pairing URLs -> ${outFile}`);
console.log(`wrote redacted slot manifest -> ${manifestFile}`);
console.log(
  "Deliver each URL to its install out of band (per device). Do NOT embed " +
    "pairing URLs in distributable archives or build payloads.",
);
