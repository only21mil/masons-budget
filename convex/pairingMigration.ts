import { v } from "convex/values";
import { internalMutation, internalQuery } from "./_generated/server";
import { sha256Hex } from "./deviceAuth";

const DOMAIN = "vogel-vault:mobile-pairing:v2:";
const MAX_TTL = 24 * 60 * 60 * 1000;

export const migrateMobilePairingDigests = internalMutation({
  args: { batchSize: v.optional(v.float64()) },
  returns: v.object({ migrated: v.float64(), remainingLegacy: v.float64() }),
  handler: async (ctx, { batchSize }) => {
    const limit = batchSize === undefined ? 100 : Math.max(1, Math.min(1000, Math.floor(batchSize)));
    const legacy = (await ctx.db.query("mobilePairings").collect())
      .filter((row) => row.proofHash !== undefined)
      .slice(0, limit);
    const now = Date.now();
    for (const row of legacy) {
      const proofHash = row.proofHash;
      if (proofHash === undefined) continue;
      await ctx.db.patch(row._id, {
        proofDigest: row.proofDigest ?? await sha256Hex(DOMAIN + proofHash),
        proofHash: undefined,
        expiresAt: row.claimedAt === undefined ? Math.min(row.expiresAt, now + MAX_TTL) : row.expiresAt,
      });
    }
    const remainingLegacy = (await ctx.db.query("mobilePairings").collect())
      .filter((row) => row.proofHash !== undefined).length;
    return { migrated: legacy.length, remainingLegacy };
  },
});

export const invariantNoLegacyPairingProofs = internalQuery({
  args: {},
  returns: v.float64(),
  handler: async (ctx) => (await ctx.db.query("mobilePairings").collect()).filter((row) => row.proofHash !== undefined).length,
});

