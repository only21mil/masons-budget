import { ConvexError, v } from "convex/values";
import {
  query,
  mutation,
  type MutationCtx,
  type QueryCtx,
} from "./_generated/server";
import { isValidAndroidReadToken } from "./androidReadToken";
import {
  authenticateDeviceForRead,
  authenticateDeviceForSelfRevoke,
  deviceCapabilityValidator,
  deviceProfileValidator,
  equalSha256Hex,
  hashDeviceToken,
  normalizeDeviceCapabilities,
  sha256Hex,
  timingSafeEqualStrings,
  validateDeviceCredentialShape,
} from "./deviceAuth";
import { familyMemberValidator } from "./schema";
import { dataFileVisibleTo } from "./tables";

declare const process: { env: Record<string, string | undefined> };

// ─────────────────────────────────────────────────────────────────────────────
// THE ESCAPE HATCH OUTRANKS THE TOKEN. Read this before changing either gate.
//
// ALLOW_TOKENLESS_{READ,SYNC}="true" admits the call even when the matching
// token IS configured. The hatch is checked first, on purpose.
//
// Why, given that it means a configured token can sit there doing nothing: the
// two designs fail in opposite directions, and only one of them is recoverable
// by someone who is not already logged in.
//
//   hatch loses  → enforcement starts the instant CONVEX_READ_TOKEN is set, so
//                  the documented "set the token, THEN ship clients" order
//                  locks out every client mid-sequence — including the
//                  TestFlight build in Victor's pocket. Failure mode:
//                  "everybody is locked out, remotely, right now."
//   hatch wins   → setting the token is inert until the hatch is removed, so
//                  the order in the runbook actually works and removing one
//                  env var is a complete, atomic rollback. Failure mode:
//                  "enforcement quietly did not happen."
//
// The second failure is the one we can see and undo. scripts/verify-read-auth.sh
// probes the live deployment and prints OPEN vs ENFORCED, so "enforcement
// quietly did not happen" is one command away from being noticed. Nothing
// detects "everyone is locked out" except the household discovering it.
//
// ⚠️ THE HAZARD THIS BUYS, NAMED OUT LOUD: while a hatch is "true" the
// corresponding token is IGNORED. A deployment can have CONVEX_READ_TOKEN set,
// look configured in `npx convex env list`, and still be serving the family's
// finances to anyone with the URL. A set token is NOT evidence of enforcement.
// The only evidence is scripts/verify-read-auth.sh reporting ENFORCED — and the
// permissive admissions logged below. Never leave a hatch on past its soak.
//
// Cutover is complete (2026-07-26). ALLOW_TOKENLESS_{READ,SYNC} must stay ABSENT
// in production. Rollback is a FUNCTION REDEPLOY of the last known-good bundle,
// never re-setting a hatch. Once pairing backfill or an Android v2 bootstrap
// exists, the pre-Wave-0 schema cannot validate. Rollback keeps the additive
// Wave 0 schema or fix-forwards. After an older rollback writer, run
// `npx convex run revisions:bumpAllDomains '{}'` before Wave 0 clients resume.
// Token rotation uses CONVEX_*_TOKEN_NEXT (dual
// acceptance), never a tokenless window. docs/convex-read-auth-cutover.md is
// authoritative; scripts/vv-deploy-preflight.mjs fails if a hatch is present.
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Log every permissive admission. Deliberately not throttled or sampled: a
 * hatch is a temporary cutover state measured in hours, and a line per call is
 * what makes "we are still open" impossible to miss in the deployment log. If
 * this is noisy, the hatch has outlived its purpose — remove it.
 *
 * Never logs a token, or whether the caller supplied one that matched.
 */
function warnPermissive(hatchVar: string, tokenVar: string, tokenSet: boolean) {
  console.warn(
    tokenSet
      ? `PERMISSIVE: ${hatchVar}=true is admitting this call and ${tokenVar} ` +
          `is set but IGNORED. This deployment is NOT enforcing auth. Remove ` +
          `${hatchVar} to flip enforcement on.`
      : `PERMISSIVE: ${hatchVar}=true is admitting this call unauthenticated ` +
          `(${tokenVar} is not configured). This deployment is NOT enforcing auth.`,
  );
}

// SAT-1326: FAIL-CLOSED token validation. Previously an unset CONVEX_SYNC_TOKEN
// silently allowed all mutations (open). Now an unset token rejects every
// mutation unless ALLOW_TOKENLESS_SYNC === "true".
//
// Every approved caller of these mutations must send CONVEX_SYNC_TOKEN before
// ALLOW_TOKENLESS_SYNC comes off, or its writes lock out.
//
// UNAUTHENTICATED-CALLER ERROR DISCIPLINE: the client-visible rejection is
// generic and names no environment variable. The specific configuration detail
// (which variable is missing) goes to the server log only, so a prober learns
// that the door is locked, not which key unlocks it.
function validateSyncToken(token?: string) {
  const expected = process.env.CONVEX_SYNC_TOKEN;
  const next = process.env.CONVEX_SYNC_TOKEN_NEXT;
  if (process.env.ALLOW_TOKENLESS_SYNC === "true") {
    warnPermissive(
      "ALLOW_TOKENLESS_SYNC",
      "CONVEX_SYNC_TOKEN",
      Boolean(expected),
    );
    return;
  }
  if (!expected) {
    console.error(
      "AUTH-FAIL-CLOSED: CONVEX_SYNC_TOKEN is not configured; every write " +
        "is being rejected. Configure the deployment write credential — do " +
        "not set ALLOW_TOKENLESS_SYNC to recover.",
    );
    throw new ConvexError({ code: "SYNC_UNAUTHORIZED", message: "Unauthorized: write auth is not configured (fail-closed)." });
  }
  const matchesCurrent = expected !== undefined && token !== undefined
    ? timingSafeEqualStrings(token, expected) : false;
  const matchesNext = next !== undefined && token !== undefined
    ? timingSafeEqualStrings(token, next) : false;
  if (!token || (!matchesCurrent && !matchesNext)) {
    throw new ConvexError({ code: "SYNC_UNAUTHORIZED", message: "Unauthorized: invalid sync token" });
  }
}

// SAT-READ-AUTH: reads were entirely unauthenticated until 2026-07-26. Anyone
// who knew the deployment URL — which is committed in this repo and baked into
// every shipped client binary — could read the family's full financial history.
// Confirmed live against production before this change.
//
// Same shape as validateSyncToken, same hatch precedence, for the reason in the
// banner above. Same generic-error discipline: no environment variable names
// reach an unauthenticated caller.
function validateReadToken(token?: string) {
  const expected = process.env.CONVEX_READ_TOKEN;
  const next = process.env.CONVEX_READ_TOKEN_NEXT;
  if (process.env.ALLOW_TOKENLESS_READ === "true") {
    warnPermissive(
      "ALLOW_TOKENLESS_READ",
      "CONVEX_READ_TOKEN",
      Boolean(expected),
    );
    return;
  }
  if (!expected) {
    console.error(
      "AUTH-FAIL-CLOSED: CONVEX_READ_TOKEN is not configured; every read " +
        "is being rejected. Configure the deployment read credential — do " +
        "not set ALLOW_TOKENLESS_READ to recover.",
    );
    throw new ConvexError({ code: "CONFIG_MISSING", message: "read auth is not configured (fail-closed)." });
  }
  const matchesCurrent = expected !== undefined && token !== undefined
    ? timingSafeEqualStrings(token, expected)
    : false;
  const matchesNext = next !== undefined && token !== undefined
    ? timingSafeEqualStrings(token, next)
    : false;
  if (!token || (!matchesCurrent && !matchesNext)) {
    throw new ConvexError({ code: "READ_TOKEN_INVALID", message: "invalid read token" });
  }
  console.log("SHARED_TOKEN_READ", "dataFiles");
}

// Deliberately hatch-free, unlike the two gates above. Minting a mobile pairing
// hands out a long-lived device credential; there is no legacy client to keep
// alive through a cutover, so no reason to accept an unauthenticated caller.
function validateConfiguredSyncToken(token?: string) {
  const expected = process.env.CONVEX_SYNC_TOKEN;
  const next = process.env.CONVEX_SYNC_TOKEN_NEXT;
  if (!expected) {
    throw new ConvexError({
      code: "CONFIG_MISSING",
      message: "CONVEX_SYNC_TOKEN is required for mobile pairing",
    });
  }
  if (token !== undefined && (token.length < 16 || token.length > 512)) {
    throw new ConvexError({
      code: "VALIDATION_FAILED",
      message: "Malformed sync credential.",
    });
  }
  const matchesCurrent = token !== undefined ? timingSafeEqualStrings(token, expected) : false;
  const matchesNext = next !== undefined && token !== undefined ? timingSafeEqualStrings(token, next) : false;
  if (!token || (!matchesCurrent && !matchesNext)) {
    throw new ConvexError({
      code: "SYNC_UNAUTHORIZED",
      message: "Unauthorized: invalid sync token",
    });
  }
}

type PairingErrorCode =
  | "DEVICE_ID_CONFLICT"
  | "PAIRING_ID_CONFLICT"
  | "PAIRING_ALREADY_CLAIMED"
  | "PAIRING_EXPIRED"
  | "PAIRING_NOT_FOUND"
  | "PAIRING_PROOF_INVALID"
  | "PAIRING_CANCELLED"
  | "VALIDATION_FAILED";

function pairingFailure(code: PairingErrorCode, message: string): never {
  throw new ConvexError({ code, message });
}

function validatePairingInput(
  pairId: string,
  proofHash: string,
  createdBy?: string,
) {
  if (!/^[A-Za-z0-9_-]{1,128}$/.test(pairId)) {
    pairingFailure("VALIDATION_FAILED", "pairId is malformed");
  }
  if (!/^[0-9a-f]{64}$/.test(proofHash)) {
    pairingFailure("VALIDATION_FAILED", "proofHash must be lowercase sha256");
  }
  if (createdBy !== undefined && (!createdBy.trim() || createdBy.length > 80)) {
    pairingFailure(
      "VALIDATION_FAILED",
      "createdBy must contain 1-80 characters",
    );
  }
}

const ANDROID_READ_BOOTSTRAP_MAX_TTL_MS = 30 * 60 * 1000;
const ANDROID_READ_BOOTSTRAP_PAIR_ID = /^android-read-[A-Za-z0-9_-]{16,64}$/;
// A canonical, unpadded Base64URL encoding of exactly 32 bytes is 43 characters.
// The final character has two zero padding bits, so only these 16 values are valid.
const ANDROID_READ_BOOTSTRAP_PROOF = /^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$/;
const SHA256_HEX = /^[0-9a-f]{64}$/;
const ANDROID_WRITE_CAPABILITIES = [
  "todos:write", "transactions:write", "budget:write", "bitcoin:write",
] as const;
const PAIRING_DIGEST_DOMAIN = "vogel-vault:mobile-pairing:v2:";
export const MOBILE_PAIRING_MAX_TTL_MS = 24 * 60 * 60 * 1000;

async function pairingProofDigest(proofHash: string): Promise<string> {
  return sha256Hex(PAIRING_DIGEST_DOMAIN + proofHash);
}

type AndroidReadBootstrapErrorCode =
  | "ANDROID_READ_BOOTSTRAP_NOT_FOUND"
  | "ANDROID_READ_BOOTSTRAP_EXPIRED"
  | "ANDROID_READ_BOOTSTRAP_ALREADY_CLAIMED"
  | "ANDROID_READ_BOOTSTRAP_PROOF_INVALID"
  | "ANDROID_BOOTSTRAP_CONTRACT_MISMATCH"
  | "ANDROID_BOOTSTRAP_CLIENT_UPGRADE_REQUIRED"
  | "CONFIG_MISSING"
  | "DEVICE_ID_CONFLICT"
  | "DEVICE_UNAUTHORIZED"
  | "SYNC_UNAUTHORIZED"
  | "PAIRING_ID_CONFLICT"
  | "VALIDATION_FAILED";

function androidReadBootstrapFailure(
  code: AndroidReadBootstrapErrorCode,
): never {
  throw new ConvexError({
    code,
    message: "Android read bootstrap request was rejected.",
  });
}

function validateAndroidReadBootstrapPairId(pairId: string) {
  if (!ANDROID_READ_BOOTSTRAP_PAIR_ID.test(pairId)) {
    androidReadBootstrapFailure("VALIDATION_FAILED");
  }
}

function validateAndroidReadBootstrapProofHash(proofHash: string) {
  if (!SHA256_HEX.test(proofHash)) {
    androidReadBootstrapFailure("VALIDATION_FAILED");
  }
}

function validateAndroidReadBootstrapProof(proof: string) {
  if (!ANDROID_READ_BOOTSTRAP_PROOF.test(proof)) {
    androidReadBootstrapFailure("VALIDATION_FAILED");
  }
}

function validateAndroidReadBootstrapCapabilities(
  capabilities?: readonly string[],
  allowEmpty = false,
) {
  if (
    capabilities !== undefined &&
    ((!allowEmpty && capabilities.length === 0) ||
      new Set(capabilities).size !== capabilities.length ||
      capabilities.some((capability) =>
        !ANDROID_WRITE_CAPABILITIES.some((allowed) => allowed === capability)))
  ) {
    androidReadBootstrapFailure("VALIDATION_FAILED");
  }
}

function validateAndroidReadBootstrapSyncToken(token?: string) {
  const expected = process.env.CONVEX_SYNC_TOKEN;
  const next = process.env.CONVEX_SYNC_TOKEN_NEXT;
  if (!expected || !expected.trim()) {
    androidReadBootstrapFailure("CONFIG_MISSING");
  }
  if (
    token !== undefined &&
    (token.length < 16 || token.length > 512 || !token.trim())
  ) {
    androidReadBootstrapFailure("VALIDATION_FAILED");
  }
  const matchesCurrent = token !== undefined ? timingSafeEqualStrings(token, expected) : false;
  const matchesNext = next !== undefined && token !== undefined ? timingSafeEqualStrings(token, next) : false;
  if (!token || (!matchesCurrent && !matchesNext)) {
    androidReadBootstrapFailure("SYNC_UNAUTHORIZED");
  }
}

// equalSha256Hex and timingSafeEqualStrings live in deviceAuth.ts so every
// credential comparison in the deployment shares one constant-time implementation.

/**
 * How a read call authenticated.
 *
 * - shared token: the legacy household-wide CONVEX_READ_TOKEN. Deprecated for
 *   reads; kept fully functional until every client has migrated.
 * - device credential: the authoritative scope is the paired credential's
 *   server-stored profile. Row queries validate the client-asserted viewer
 *   against it; blob queries check the named file against it.
 */
type ReadAccess =
  | { viaDevice: false }
  | { viaDevice: true; profile: typeof deviceProfileValidator.type };

async function authorizeReadAccess(
  ctx: MutationCtx | QueryCtx,
  args: { token?: string; deviceId?: string; deviceToken?: string },
): Promise<ReadAccess> {
  if (args.deviceId !== undefined || args.deviceToken !== undefined) {
    if (args.deviceId === undefined || args.deviceToken === undefined) {
      throw new ConvexError({
        code: "VALIDATION_FAILED",
        message: "Malformed device credential.",
      });
    }
    const device = await authenticateDeviceForRead(
      ctx,
      args.deviceId,
      args.deviceToken,
    );
    if (device.profile === undefined) {
      throw new ConvexError({
        code: "PROFILE_BINDING_REQUIRED",
        message: "This device credential is not bound to a profile.",
      });
    }
    return { viaDevice: true, profile: device.profile };
  }
  validateReadToken(args.token);
  return { viaDevice: false };
}

// ── Queries (called by the iOS app) ──

/** Fetch a single data file by name. Returns the raw JSON data. */
export const get = query({
  args: {
    name: v.string(),
    token: v.optional(v.string()),
    deviceId: v.optional(v.string()),
    deviceToken: v.optional(v.string()),
  },
  handler: async (ctx, { name, token, deviceId, deviceToken }) => {
    const access = await authorizeReadAccess(ctx, {
      token,
      deviceId,
      deviceToken,
    });
    // A device credential reads blobs through its profile: a paired child
    // credential cannot fetch an adult blob by name. The shared-token path
    // remains household-wide — that is exactly its documented limitation.
    if (access.viaDevice && !dataFileVisibleTo(access.profile, name)) {
      throw new ConvexError({
        code: "READ_FORBIDDEN",
        message: "This file is outside the credential's profile scope.",
      });
    }
    const doc = await ctx.db
      .query("dataFiles")
      .withIndex("by_name", (q) => q.eq("name", name))
      .first();
    return doc?.data ?? null;
  },
});

/** Fetch current versions of all data files — lightweight check for changes. */
export const getVersions = query({
  args: {
    token: v.optional(v.string()),
    deviceId: v.optional(v.string()),
    deviceToken: v.optional(v.string()),
  },
  handler: async (ctx, { token, deviceId, deviceToken }) => {
    const access = await authorizeReadAccess(ctx, {
      token,
      deviceId,
      deviceToken,
    });
    const docs = await ctx.db.query("syncVersions").collect();
    const visible = access.viaDevice
      ? docs.filter((d) => dataFileVisibleTo(access.profile, d.name))
      : docs;
    return Object.fromEntries(visible.map((d) => [d.name, d.version]));
  },
});

/** List all available data file names. */
export const list = query({
  args: {
    token: v.optional(v.string()),
    deviceId: v.optional(v.string()),
    deviceToken: v.optional(v.string()),
  },
  handler: async (ctx, { token, deviceId, deviceToken }) => {
    const access = await authorizeReadAccess(ctx, {
      token,
      deviceId,
      deviceToken,
    });
    const docs = await ctx.db.query("syncVersions").collect();
    const visible = access.viaDevice
      ? docs.filter((d) => dataFileVisibleTo(access.profile, d.name))
      : docs;
    return visible.map((d) => ({
      name: d.name,
      version: d.version,
      updatedAt: d.updatedAt,
    }));
  },
});

/**
 * Mint one short-lived Android bootstrap.
 *
 * This is deliberately separate from mobilePairings. Read-only is the default;
 * an explicit supported capability grant may also create one mobileDevices
 * row at claim time. The bootstrap stores neither its raw proof nor a token.
 */
export const createAndroidReadBootstrap = mutation({
  args: {
    pairId: v.string(),
    proofHash: v.string(),
    expiresAt: v.float64(),
    capabilities: v.optional(v.array(deviceCapabilityValidator)),
    profile: v.optional(deviceProfileValidator),
    contract: v.optional(v.literal(2)),
    token: v.optional(v.string()),
  },
  returns: v.object({
    pairId: v.string(),
    expiresAt: v.float64(),
  }),
  handler: async (
    ctx,
    { pairId, proofHash, expiresAt, capabilities, profile, contract, token },
  ) => {
    validateAndroidReadBootstrapSyncToken(token);
    validateAndroidReadBootstrapPairId(pairId);
    validateAndroidReadBootstrapProofHash(proofHash);
    validateAndroidReadBootstrapCapabilities(capabilities, contract === 2);
    const grantsDeviceWrite = (capabilities?.length ?? 0) > 0;
    if (contract === 2) {
      if (capabilities === undefined || profile === undefined) {
        androidReadBootstrapFailure("VALIDATION_FAILED");
      }
    } else if (grantsDeviceWrite !== (profile !== undefined)) {
      androidReadBootstrapFailure("VALIDATION_FAILED");
    }

    const now = Date.now();
    if (
      !Number.isFinite(expiresAt) ||
      expiresAt <= now ||
      expiresAt > now + ANDROID_READ_BOOTSTRAP_MAX_TTL_MS
    ) {
      androidReadBootstrapFailure("VALIDATION_FAILED");
    }

    const existing = await ctx.db
      .query("androidReadBootstraps")
      .withIndex("by_pair_id", (q) => q.eq("pairId", pairId))
      .unique();
    if (existing) {
      androidReadBootstrapFailure("PAIRING_ID_CONFLICT");
    }

    await ctx.db.insert("androidReadBootstraps", {
      pairId,
      proofHash,
      createdAt: now,
      expiresAt,
      claimedAt: undefined,
      capabilities,
      profile,
      contract,
    });
    return { pairId, expiresAt };
  },
});

/**
 * Redeem a raw 256-bit Android proof for the deployment's current read token.
 *
 * A device-write bootstrap must also present a client-generated device credential.
 * Its raw token is hashed before storage. Device creation and claim state share
 * one Convex transaction, so any failure leaves both sides unchanged.
 */
export const claimAndroidReadBootstrap = mutation({
  args: {
    pairId: v.string(),
    proof: v.string(),
    deviceId: v.optional(v.string()),
    deviceToken: v.optional(v.string()),
    clientContract: v.optional(v.literal(2)),
  },
  returns: v.union(
    v.object({
      ok: v.literal(true),
      readToken: v.string(),
      pairedAt: v.float64(),
      capabilities: v.array(deviceCapabilityValidator),
    }),
    v.object({
      ok: v.literal(true),
      readToken: v.string(),
      pairedAt: v.float64(),
      deviceId: v.string(),
      capabilities: v.array(deviceCapabilityValidator),
      profile: deviceProfileValidator,
    }),
    v.object({
      ok: v.literal(true),
      pairedAt: v.float64(),
      deviceId: v.string(),
      capabilities: v.array(deviceCapabilityValidator),
      profile: deviceProfileValidator,
    }),
  ),
  handler: async (ctx, { pairId, proof, deviceId, deviceToken, clientContract }) => {
    validateAndroidReadBootstrapPairId(pairId);
    validateAndroidReadBootstrapProof(proof);
    if ((deviceId === undefined) !== (deviceToken === undefined)) {
      androidReadBootstrapFailure("VALIDATION_FAILED");
    }

    const bootstrap = await ctx.db
      .query("androidReadBootstraps")
      .withIndex("by_pair_id", (q) => q.eq("pairId", pairId))
      .unique();
    if (!bootstrap) {
      androidReadBootstrapFailure("ANDROID_READ_BOOTSTRAP_NOT_FOUND");
    }

    // Verify possession of the raw proof BEFORE disclosing claim state or
    // expiry. ALREADY_CLAIMED / EXPIRED reported ahead of the proof check turn
    // this mutation into a state oracle for anyone who learns a pairId.
    const suppliedProofHash = await sha256Hex(proof);
    if (!equalSha256Hex(bootstrap.proofHash, suppliedProofHash)) {
      androidReadBootstrapFailure("ANDROID_READ_BOOTSTRAP_PROOF_INVALID");
    }

    const now = Date.now();
    if (bootstrap.claimedAt !== undefined) {
      androidReadBootstrapFailure("ANDROID_READ_BOOTSTRAP_ALREADY_CLAIMED");
    }
    if (bootstrap.expiresAt <= now) {
      androidReadBootstrapFailure("ANDROID_READ_BOOTSTRAP_EXPIRED");
    }

    if (bootstrap.contract === 2 && clientContract !== 2) {
      androidReadBootstrapFailure("ANDROID_BOOTSTRAP_CLIENT_UPGRADE_REQUIRED");
    }
    if (bootstrap.contract !== 2 && clientContract === 2) {
      androidReadBootstrapFailure("ANDROID_BOOTSTRAP_CONTRACT_MISMATCH");
    }

    validateAndroidReadBootstrapCapabilities(bootstrap.capabilities, bootstrap.contract === 2);
    const capabilities = bootstrap.capabilities ?? [];
    const grantsDeviceWrite = capabilities.length > 0 || bootstrap.contract === 2;
    if (grantsDeviceWrite) {
      if (deviceId === undefined || deviceToken === undefined) {
        androidReadBootstrapFailure("VALIDATION_FAILED");
      }
      validateDeviceCredentialShape(deviceId, deviceToken);

      const readToken = process.env.CONVEX_READ_TOKEN;
      if (bootstrap.contract !== 2 && !isValidAndroidReadToken(readToken)) {
        androidReadBootstrapFailure("CONFIG_MISSING");
      }

      const storedTokenHash = await hashDeviceToken(deviceToken);
      if (bootstrap.profile === undefined) {
        androidReadBootstrapFailure("VALIDATION_FAILED");
      }
      const existingDevice = await ctx.db
        .query("mobileDevices")
        .withIndex("by_device_id", (q) => q.eq("deviceId", deviceId))
        .unique();
      if (existingDevice) {
        androidReadBootstrapFailure("DEVICE_ID_CONFLICT");
      }

      await ctx.db.insert("mobileDevices", {
        deviceId,
        name: "Vogel Vault Android",
        tokenHash: storedTokenHash.hash,
        pairedAt: now,
        lastSeenAt: now,
        revokedAt: undefined,
        pairId,
        capabilities,
        profile: bootstrap.profile,
      });

      await ctx.db.patch(bootstrap._id, { claimedAt: now });
      return {
        ok: true as const,
        ...(bootstrap.contract === 2 ? {} : { readToken: readToken as string }),
        pairedAt: now,
        deviceId,
        capabilities,
        profile: bootstrap.profile,
      };
    }
    if (deviceId !== undefined || deviceToken !== undefined) {
      androidReadBootstrapFailure("VALIDATION_FAILED");
    }

    const readToken = process.env.CONVEX_READ_TOKEN;
    if (!isValidAndroidReadToken(readToken)) {
      androidReadBootstrapFailure("CONFIG_MISSING");
    }
    await ctx.db.patch(bootstrap._id, { claimedAt: now });
    return { ok: true as const, readToken, pairedAt: now, capabilities: [] };
  },
});

/** Create a one-time mobile pairing for public iPhone writeback. */
export const createMobilePairing = mutation({
  args: {
    pairId: v.string(),
    proofHash: v.string(),
    expiresAt: v.float64(),
    createdBy: v.optional(v.string()),
    capabilities: v.optional(v.array(deviceCapabilityValidator)),
    profile: v.optional(deviceProfileValidator),
    token: v.optional(v.string()),
  },
  returns: v.object({
    pairId: v.string(),
    expiresAt: v.float64(),
  }),
  handler: async (
    ctx,
    { pairId, proofHash, expiresAt, createdBy, capabilities, profile, token },
  ) => {
    validateConfiguredSyncToken(token);
    const now = Date.now();
    validatePairingInput(pairId, proofHash, createdBy);
    if (profile === undefined) {
      pairingFailure("VALIDATION_FAILED", "profile is required");
    }
    if (!Number.isFinite(expiresAt) || expiresAt <= now) {
      pairingFailure("VALIDATION_FAILED", "expiresAt must be in the future");
    }
    if (expiresAt > now + MOBILE_PAIRING_MAX_TTL_MS) {
      pairingFailure("VALIDATION_FAILED", "expiresAt must be within 24 hours");
    }

    const existing = await ctx.db
      .query("mobilePairings")
      .withIndex("by_pair_id", (q) => q.eq("pairId", pairId))
      .unique();
    if (existing) {
      pairingFailure("PAIRING_ID_CONFLICT", "Pairing id is already in use");
    }
    const record = {
      pairId,
      proofHash: undefined,
      proofDigest: await pairingProofDigest(proofHash),
      createdAt: now,
      expiresAt,
      createdBy: createdBy || "sats",
      claimedAt: undefined,
      deviceId: undefined,
      capabilities:
        capabilities === undefined
          ? undefined
          : normalizeDeviceCapabilities(capabilities),
      profile,
      cancelledAt: undefined,
    };

    await ctx.db.insert("mobilePairings", record);
    return { pairId, expiresAt };
  },
});

/** Atomically mint a bounded batch of profile-bound pairing slots. */
export const createMobilePairings = mutation({
  args: {
    slots: v.array(v.object({ pairId: v.string(), proofHash: v.string() })),
    expiresAt: v.float64(),
    createdBy: v.string(),
    capabilities: v.optional(v.array(deviceCapabilityValidator)),
    profile: deviceProfileValidator,
    token: v.string(),
  },
  returns: v.object({ pairIds: v.array(v.string()), expiresAt: v.float64() }),
  handler: async (ctx, args) => {
    validateConfiguredSyncToken(args.token);
    if (args.slots.length < 1 || args.slots.length > 50) {
      pairingFailure("VALIDATION_FAILED", "slots must contain 1-50 entries");
    }
    if (new Set(args.slots.map((slot) => slot.pairId)).size !== args.slots.length) {
      pairingFailure("PAIRING_ID_CONFLICT", "Pairing ids must be distinct");
    }
    const now = Date.now();
    if (!Number.isFinite(args.expiresAt) || args.expiresAt <= now ||
      args.expiresAt > now + MOBILE_PAIRING_MAX_TTL_MS) {
      pairingFailure("VALIDATION_FAILED", "expiresAt must be within 24 hours");
    }
    for (const slot of args.slots) validatePairingInput(slot.pairId, slot.proofHash, args.createdBy);
    for (const slot of args.slots) {
      const existing = await ctx.db.query("mobilePairings")
        .withIndex("by_pair_id", (q) => q.eq("pairId", slot.pairId)).unique();
      if (existing) pairingFailure("PAIRING_ID_CONFLICT", "Pairing id is already in use");
    }
    const capabilities = args.capabilities === undefined
      ? undefined
      : normalizeDeviceCapabilities(args.capabilities);
    for (const slot of args.slots) {
      await ctx.db.insert("mobilePairings", {
        pairId: slot.pairId,
        proofHash: undefined,
        proofDigest: await pairingProofDigest(slot.proofHash),
        createdAt: now,
        expiresAt: args.expiresAt,
        createdBy: args.createdBy,
        claimedAt: undefined,
        deviceId: undefined,
        capabilities,
        profile: args.profile,
        cancelledAt: undefined,
      });
    }
    return { pairIds: args.slots.map((slot) => slot.pairId), expiresAt: args.expiresAt };
  },
});

/**
 * Idempotently expire unclaimed slots after a failed mint/file write.
 *
 * Every requested id lands in exactly one bucket. `alreadyCancelled` counts
 * unclaimed slots an earlier call already cancelled, so a retry after a lost
 * response can verify the slot is dead instead of seeing it unaccounted for.
 */
export const cancelMobilePairings = mutation({
  args: { pairIds: v.array(v.string()), token: v.string() },
  returns: v.object({
    cancelled: v.float64(),
    alreadyCancelled: v.float64(),
    alreadyClaimed: v.array(v.string()),
    notFound: v.float64(),
  }),
  handler: async (ctx, args) => {
    validateConfiguredSyncToken(args.token);
    if (args.pairIds.length < 1 || args.pairIds.length > 50) {
      pairingFailure("VALIDATION_FAILED", "pairIds must contain 1-50 entries");
    }
    const now = Date.now();
    let cancelled = 0;
    let alreadyCancelled = 0;
    let notFound = 0;
    const alreadyClaimed: string[] = [];
    for (const pairId of args.pairIds) {
      const pairing = await ctx.db.query("mobilePairings")
        .withIndex("by_pair_id", (q) => q.eq("pairId", pairId)).unique();
      if (!pairing) {
        notFound += 1;
      } else if (pairing.claimedAt !== undefined) {
        alreadyClaimed.push(pairId);
      } else if (pairing.cancelledAt === undefined) {
        await ctx.db.patch(pairing._id, { expiresAt: now, cancelledAt: now });
        cancelled += 1;
      } else {
        alreadyCancelled += 1;
      }
    }
    return { cancelled, alreadyCancelled, alreadyClaimed, notFound };
  },
});

/** Claim a pairing from the app. Public, but requires the one-time proof hash. */
export const claimMobilePairing = mutation({
  args: {
    pairId: v.string(),
    proofHash: v.string(),
    deviceName: v.string(),
    deviceId: v.string(),
    deviceToken: v.string(),
    responseVersion: v.optional(v.literal(2)),
  },
  returns: v.union(
    v.object({
      ok: v.literal(true),
      deviceId: v.string(),
      pairedAt: v.float64(),
      capabilities: v.array(deviceCapabilityValidator),
    }),
    v.object({
      ok: v.literal(true),
      deviceId: v.string(),
      pairedAt: v.float64(),
      capabilities: v.array(deviceCapabilityValidator),
      profile: deviceProfileValidator,
    }),
  ),
  handler: async (
    ctx,
    { pairId, proofHash, deviceName, deviceId, deviceToken, responseVersion },
  ) => {
    const now = Date.now();
    validatePairingInput(pairId, proofHash);
    validateDeviceCredentialShape(deviceId, deviceToken);
    if (!deviceName.trim() || deviceName.length > 80) {
      pairingFailure(
        "VALIDATION_FAILED",
        "deviceName must contain 1-80 characters",
      );
    }
    const pairing = await ctx.db
      .query("mobilePairings")
      .withIndex("by_pair_id", (q) => q.eq("pairId", pairId))
      .unique();

    if (!pairing) {
      pairingFailure("PAIRING_NOT_FOUND", "Pairing not found");
    }
    // The proofHash IS the claim credential, so it is compared in constant time
    // and verified BEFORE claim state or expiry are disclosed. Reporting
    // ALREADY_CLAIMED / PAIRING_EXPIRED first would let anyone holding a pairId
    // probe that slot's state without ever possessing its secret.
    const presentedDigest = await pairingProofDigest(proofHash);
    const proofMatches = pairing.proofDigest !== undefined
      ? equalSha256Hex(pairing.proofDigest, presentedDigest)
      : pairing.proofHash !== undefined && equalSha256Hex(pairing.proofHash, proofHash);
    if (!proofMatches) {
      pairingFailure("PAIRING_PROOF_INVALID", "Invalid pairing proof");
    }
    if (pairing.claimedAt !== undefined) {
      pairingFailure("PAIRING_ALREADY_CLAIMED", "Pairing already claimed");
    }
    if (pairing.cancelledAt !== undefined || pairing.expiresAt <= now) {
      pairingFailure("PAIRING_EXPIRED", "Pairing expired");
    }

    const tokenHash = await hashDeviceToken(deviceToken);
    const existingDevice = await ctx.db
      .query("mobileDevices")
      .withIndex("by_device_id", (q) => q.eq("deviceId", deviceId))
      .unique();
    if (existingDevice) {
      pairingFailure("DEVICE_ID_CONFLICT", "Device id is already paired");
    }

    const deviceRecord = {
      deviceId,
      name: deviceName.trim().slice(0, 80) || "Vogel Vault iPhone",
      tokenHash: tokenHash.hash,
      pairedAt: now,
      lastSeenAt: now,
      revokedAt: undefined,
      pairId,
      capabilities: pairing.capabilities,
      profile: pairing.profile,
    };

    await ctx.db.insert("mobileDevices", deviceRecord);

    await ctx.db.patch(pairing._id, { claimedAt: now, deviceId });
    const result = {
      ok: true as const,
      deviceId,
      pairedAt: now,
      capabilities: normalizeDeviceCapabilities(pairing.capabilities),
    };
    if (responseVersion === 2) {
      if (pairing.profile === undefined) {
        pairingFailure("VALIDATION_FAILED", "Pairing profile is unavailable");
      }
      return { ...result, profile: pairing.profile };
    }
    return result;
  },
});

/** Revoke the calling device without requiring a household sync credential. */
export const revokeMobileDevice = mutation({
  args: {
    deviceId: v.string(),
    deviceToken: v.string(),
  },
  returns: v.object({
    ok: v.literal(true),
    revoked: v.boolean(),
  }),
  handler: async (ctx, { deviceId, deviceToken }) => {
    const device = await authenticateDeviceForSelfRevoke(
      ctx,
      deviceId,
      deviceToken,
    );
    if (device.revokedAt !== undefined) {
      return { ok: true as const, revoked: false };
    }
    await ctx.db.patch(device._id, { revokedAt: Date.now() });
    return { ok: true as const, revoked: true };
  },
});

/**
 * List all todo delete tombstones (SAT-1327). Retained for compatibility
 * readers that must reject a blob todo whose updated_at predates its tombstone.
 *
 * A device credential authenticates this query but no per-profile filtering is
 * possible: tombstones carry only an id and a timestamp, never todo content.
 * That id-level residual is accepted while shipped clients converge through
 * the blob; the row layer's tombstones are owner-checked.
 */
export const listTodoTombstones = query({
  args: {
    token: v.optional(v.string()),
    deviceId: v.optional(v.string()),
    deviceToken: v.optional(v.string()),
  },
  handler: async (ctx, { token, deviceId, deviceToken }) => {
    await authorizeReadAccess(ctx, { token, deviceId, deviceToken });
    const docs = await ctx.db.query("todoTombstones").collect();
    return docs.map((d) => ({ id: d.id, deletedAt: d.deletedAt }));
  },
});

/** Delete a data file. */
export const remove = mutation({
  args: { name: v.string(), token: v.optional(v.string()) },
  handler: async (ctx, { name, token }) => {
    validateSyncToken(token);
    const doc = await ctx.db
      .query("dataFiles")
      .withIndex("by_name", (q) => q.eq("name", name))
      .first();
    if (doc) {
      await ctx.db.delete(doc._id);
    }

    const versionDoc = await ctx.db
      .query("syncVersions")
      .withIndex("by_name", (q) => q.eq("name", name))
      .first();
    if (versionDoc) {
      await ctx.db.delete(versionDoc._id);
    }
  },
});
