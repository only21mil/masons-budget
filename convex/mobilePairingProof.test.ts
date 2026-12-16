import { createHash } from "node:crypto";
import type { FunctionReference } from "convex/server";
import { describe, expect, it } from "vitest";
import { api, freshSecret, setDeploymentEnv, testConvex, useIsolatedDeploymentEnv } from "./harness.test-utils";

useIsolatedDeploymentEnv();

const digest = (value: string) => createHash("sha256").update(`vogel-vault:mobile-pairing:v2:${value}`).digest("hex");
const createMobilePairings = "dataFiles:createMobilePairings" as unknown as FunctionReference<"mutation", "public", Record<string, unknown>, unknown>;
const migrateMobilePairingDigests = "pairingMigration:migrateMobilePairingDigests" as unknown as FunctionReference<"mutation", "internal", Record<string, unknown>, unknown>;
const invariantNoLegacyPairingProofs = "pairingMigration:invariantNoLegacyPairingProofs" as unknown as FunctionReference<"query", "internal", Record<string, never>, number>;

describe("Wave 0 mobile pairing proof contract", () => {
  it("stores a domain-separated digest and returns the v2 profile only when requested", async () => {
    const t = testConvex();
    const token = freshSecret();
    setDeploymentEnv({ CONVEX_SYNC_TOKEN: token });
    const pairId = "vv-wave0-slot-1";
    const proof = "a".repeat(64);
    await t.mutation(api.createMobilePairing, { pairId, proofHash: proof, expiresAt: Date.now() + 60_000, profile: "mason", token });
    const stored = await t.run((ctx) => ctx.db.query("mobilePairings").withIndex("by_pair_id", (q) => q.eq("pairId", pairId)).unique());
    expect(stored?.proofDigest).toBe(digest(proof));
    expect(stored?.proofHash).toBeUndefined();
    const v2 = await t.mutation(api.claimMobilePairing, { pairId, proofHash: proof, deviceName: "Wave 0", deviceId: "wave0-device-1", deviceToken: freshSecret(), responseVersion: 2 });
    expect(Object.keys(v2).sort()).toEqual(["capabilities", "deviceId", "ok", "pairedAt", "profile"]);
  });

  it("rejects a slot beyond the 24-hour ceiling", async () => {
    const t = testConvex();
    const token = freshSecret();
    setDeploymentEnv({ CONVEX_SYNC_TOKEN: token });
    await expect(t.mutation(api.createMobilePairing, { pairId: "vv-wave0-slot-2", proofHash: "b".repeat(64), expiresAt: Date.now() + 24 * 60 * 60 * 1000 + 1000, profile: "victor", token })).rejects.toThrow(/24 hours/);
  });

  it("creates batches atomically and supports legacy dual lookup and digest backfill", async () => {
    const t = testConvex();
    const token = freshSecret();
    setDeploymentEnv({ CONVEX_SYNC_TOKEN: token });
    await expect(t.mutation(createMobilePairings, {
      slots: [{ pairId: "vv-batch-1", proofHash: "1".repeat(64) }, { pairId: "vv-batch-1", proofHash: "2".repeat(64) }],
      expiresAt: Date.now() + 60_000,
      createdBy: "test",
      profile: "victor",
      token,
    })).rejects.toThrow(/PAIRING_ID_CONFLICT/);
    expect(await t.run((ctx) => ctx.db.query("mobilePairings").collect())).toEqual([]);

    const legacyProof = "3".repeat(64);
    await t.run(async (ctx) => {
      await ctx.db.insert("mobilePairings", { pairId: "vv-legacy", proofHash: legacyProof, createdAt: 1, expiresAt: Date.now() + 300 * 24 * 60 * 60 * 1000, createdBy: "test", claimedAt: undefined, deviceId: undefined, capabilities: undefined, profile: "victor", cancelledAt: undefined });
    });
    await expect(t.mutation(api.claimMobilePairing, { pairId: "vv-legacy", proofHash: legacyProof, deviceName: "legacy", deviceId: "legacy-device", deviceToken: freshSecret() })).resolves.toMatchObject({ ok: true });
    await expect(t.mutation(api.claimMobilePairing, { pairId: "vv-legacy", proofHash: digest(legacyProof), deviceName: "replay", deviceId: "legacy-replay", deviceToken: freshSecret() })).rejects.toThrow(/PAIRING_PROOF_INVALID/);

    const unclaimedProof = "4".repeat(64);
    await t.run(async (ctx) => {
      await ctx.db.insert("mobilePairings", { pairId: "vv-backfill", proofHash: unclaimedProof, createdAt: 1, expiresAt: Date.now() + 300 * 24 * 60 * 60 * 1000, createdBy: "test", claimedAt: undefined, deviceId: undefined, capabilities: undefined, profile: "victor", cancelledAt: undefined });
    });
    await expect(t.mutation(migrateMobilePairingDigests, {})).resolves.toMatchObject({ migrated: 2 });
    const migrated = await t.run((ctx) => ctx.db.query("mobilePairings").withIndex("by_pair_id", (q) => q.eq("pairId", "vv-backfill")).unique());
    expect(migrated?.proofHash).toBeUndefined();
    expect(migrated?.proofDigest).toBe(digest(unclaimedProof));
    expect(migrated!.expiresAt).toBeLessThanOrEqual(Date.now() + 24 * 60 * 60 * 1000);
    await expect(t.query(invariantNoLegacyPairingProofs, {})).resolves.toBe(0);
  });

  it("verifies a retried cancellation after the first response was lost", async () => {
    const t = testConvex();
    const token = freshSecret();
    setDeploymentEnv({ CONVEX_SYNC_TOKEN: token });
    const cancel = "dataFiles:cancelMobilePairings" as unknown as FunctionReference<
      "mutation",
      "public",
      { pairIds: string[]; token: string },
      { cancelled: number; alreadyCancelled: number; alreadyClaimed: string[]; notFound: number }
    >;
    const expiresAt = Date.now() + 60_000;
    await t.mutation(api.createMobilePairing, { pairId: "vv-wave0-cancel", proofHash: "c".repeat(64), expiresAt, profile: "victor", token });
    await t.mutation(api.createMobilePairing, { pairId: "vv-wave0-claimed", proofHash: "d".repeat(64), expiresAt, profile: "victor", token });
    await t.mutation(api.claimMobilePairing, { pairId: "vv-wave0-claimed", proofHash: "d".repeat(64), deviceName: "Wave 0", deviceId: "wave0-claimed-device", deviceToken: freshSecret() });

    // Attempt 1 lands on the server; its response is lost in transit.
    await expect(t.mutation(cancel, { pairIds: ["vv-wave0-cancel"], token })).resolves.toEqual({
      cancelled: 1, alreadyCancelled: 0, alreadyClaimed: [], notFound: 0,
    });
    const cancelled = await t.run((ctx) => ctx.db.query("mobilePairings").withIndex("by_pair_id", (q) => q.eq("pairId", "vv-wave0-cancel")).unique());
    // The retry accounts for the same slot without writing again.
    await expect(t.mutation(cancel, { pairIds: ["vv-wave0-cancel", "vv-wave0-claimed", "vv-wave0-missing"], token })).resolves.toEqual({
      cancelled: 0, alreadyCancelled: 1, alreadyClaimed: ["vv-wave0-claimed"], notFound: 1,
    });
    expect(await t.run((ctx) => ctx.db.query("mobilePairings").withIndex("by_pair_id", (q) => q.eq("pairId", "vv-wave0-cancel")).unique())).toEqual(cancelled);
    await expect(t.mutation(api.claimMobilePairing, { pairId: "vv-wave0-cancel", proofHash: "c".repeat(64), deviceName: "Wave 0", deviceId: "wave0-cancel-device", deviceToken: freshSecret() })).rejects.toThrow();
  });
});
