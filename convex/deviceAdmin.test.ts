import type { FunctionReference } from "convex/server";
import { describe, expect, it } from "vitest";
import { freshSecret, testConvex, useIsolatedDeploymentEnv } from "./harness.test-utils";

useIsolatedDeploymentEnv();

const listDevices = "deviceAdmin:listDevices" as unknown as FunctionReference<"query", "internal", Record<string, never>, Array<Record<string, unknown>>>;
const bindDeviceProfile = "deviceAdmin:bindDeviceProfile" as unknown as FunctionReference<"mutation", "internal", { deviceId: string; profile: "victor" | "rachel" | "mason" | "maddox" }, { ok: true; bound: boolean }>;
const revokeDevice = "deviceAdmin:revokeDevice" as unknown as FunctionReference<"mutation", "internal", { deviceId: string }, { ok: true; revoked: boolean }>;
const invariant = "deviceAdmin:invariantUnboundActiveDevices" as unknown as FunctionReference<"query", "internal", Record<string, never>, number>;

describe("device administration", () => {
  it("does not expose token hashes, binds once, and revokes idempotently", async () => {
    const t = testConvex();
    const tokenHash = freshSecret();
    await t.run(async (ctx) => {
      await ctx.db.insert("mobileDevices", {
        deviceId: "admin-device",
        name: "Synthetic device",
        tokenHash,
        pairedAt: 1,
        lastSeenAt: 1,
        pairId: "admin-pair",
        capabilities: [],
      });
    });

    const listed = await t.query(listDevices, {});
    expect(listed).toHaveLength(1);
    expect(listed[0]).not.toHaveProperty("tokenHash");
    await expect(t.mutation(bindDeviceProfile, { deviceId: "admin-device", profile: "mason" })).resolves.toEqual({ ok: true, bound: true });
    await expect(t.mutation(bindDeviceProfile, { deviceId: "admin-device", profile: "mason" })).resolves.toEqual({ ok: true, bound: false });
    await expect(t.mutation(bindDeviceProfile, { deviceId: "admin-device", profile: "victor" })).rejects.toThrow(/VALIDATION_FAILED/);
    await expect(t.mutation(revokeDevice, { deviceId: "admin-device" })).resolves.toEqual({ ok: true, revoked: true });
    await expect(t.mutation(revokeDevice, { deviceId: "admin-device" })).resolves.toEqual({ ok: true, revoked: false });
    await expect(t.query(invariant, {})).resolves.toBe(0);
  });
});
