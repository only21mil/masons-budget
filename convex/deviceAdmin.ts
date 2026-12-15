import { ConvexError, v } from "convex/values";
import { internalMutation, internalQuery } from "./_generated/server";
import { deviceCapabilityValidator, deviceProfileValidator, normalizeDeviceCapabilities } from "./deviceAuth";

export const listDevices = internalQuery({
  args: {},
  returns: v.array(v.object({
    deviceId: v.string(), name: v.string(), pairId: v.string(), pairedAt: v.float64(),
    lastSeenAt: v.float64(), revokedAt: v.optional(v.float64()),
    profile: v.optional(deviceProfileValidator), capabilities: v.array(deviceCapabilityValidator),
  })),
  handler: async (ctx) => (await ctx.db.query("mobileDevices").collect()).map((device) => ({
    deviceId: device.deviceId, name: device.name, pairId: device.pairId,
    pairedAt: device.pairedAt, lastSeenAt: device.lastSeenAt, revokedAt: device.revokedAt,
    profile: device.profile, capabilities: normalizeDeviceCapabilities(device.capabilities),
  })),
});

export const bindDeviceProfile = internalMutation({
  args: { deviceId: v.string(), profile: deviceProfileValidator },
  returns: v.object({ ok: v.literal(true), bound: v.boolean() }),
  handler: async (ctx, { deviceId, profile }) => {
    const device = await ctx.db.query("mobileDevices").withIndex("by_device_id", (q) => q.eq("deviceId", deviceId)).unique();
    if (!device) throw new ConvexError({ code: "DEVICE_NOT_FOUND", message: "Device not found" });
    if (device.profile !== undefined && device.profile !== profile) throw new ConvexError({ code: "VALIDATION_FAILED", message: "Device is already bound to another profile" });
    if (device.profile === profile) return { ok: true as const, bound: false };
    await ctx.db.patch(device._id, { profile });
    return { ok: true as const, bound: true };
  },
});

export const revokeDevice = internalMutation({
  args: { deviceId: v.string() },
  returns: v.object({ ok: v.literal(true), revoked: v.boolean() }),
  handler: async (ctx, { deviceId }) => {
    const device = await ctx.db.query("mobileDevices").withIndex("by_device_id", (q) => q.eq("deviceId", deviceId)).unique();
    if (!device || device.revokedAt !== undefined) return { ok: true as const, revoked: false };
    await ctx.db.patch(device._id, { revokedAt: Date.now() });
    return { ok: true as const, revoked: true };
  },
});

export const invariantUnboundActiveDevices = internalQuery({
  args: {}, returns: v.float64(),
  handler: async (ctx) => (await ctx.db.query("mobileDevices").collect()).filter((device) => device.revokedAt === undefined && device.profile === undefined).length,
});

