import { createHash } from "node:crypto";
import { describe, expect, it } from "vitest";
import { api, freshSecret, setDeploymentEnv, testConvex, useIsolatedDeploymentEnv } from "./harness.test-utils";

useIsolatedDeploymentEnv();

const digest = (value: string) => createHash("sha256").update(`vogel-vault:mobile-pairing:v2:${value}`).digest("hex");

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
});
