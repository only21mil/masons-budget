import { ConvexError, v } from "convex/values";
import { internalMutation, internalQuery } from "./_generated/server";
import { familyMemberValidator, revisionDomainsValidator } from "./schema";

export const REVISION_DOMAINS = [
  "transactions", "income", "todos", "btcBuys", "btcBillPays",
  "btcTransfers", "btcAccounts", "budget", "btcBalance", "balances", "finance",
] as const;
export type RevisionDomain = (typeof REVISION_DOMAINS)[number];
export const CAP_TRIPWIRE = 1850;

const emptyDomains = () => ({
  transactions: 0, income: 0, todos: 0, btcBuys: 0, btcBillPays: 0,
  btcTransfers: 0, btcAccounts: 0, budget: 0, btcBalance: 0, balances: 0, finance: 0,
});

export const backfillOwnerRevisionState = internalMutation({
  args: {},
  returns: v.object({ owners: v.float64(), inserted: v.float64() }),
  handler: async (ctx) => {
    let inserted = 0;
    for (const owner of ["victor", "rachel", "mason", "maddox"] as const) {
      const existing = await ctx.db.query("ownerRevisionState")
        .withIndex("by_owner", (q) => q.eq("owner", owner)).unique();
      if (!existing) {
        await ctx.db.insert("ownerRevisionState", {
          owner, revision: 1, domains: {
            transactions: 1, income: 1, todos: 1, btcBuys: 1, btcBillPays: 1,
            btcTransfers: 1, btcAccounts: 1, budget: 1, btcBalance: 1, balances: 1, finance: 1,
          }, updatedAtMs: Date.now(),
        });
        inserted += 1;
      }
    }
    return { owners: 4, inserted };
  },
});

export const invariantOwnerRevisionDocs = internalQuery({
  args: {},
  returns: v.object({ owners: v.float64(), missing: v.array(familyMemberValidator) }),
  handler: async (ctx) => {
    const missing = [] as Array<"victor" | "rachel" | "mason" | "maddox">;
    for (const owner of ["victor", "rachel", "mason", "maddox"] as const) {
      if (!(await ctx.db.query("ownerRevisionState").withIndex("by_owner", (q) => q.eq("owner", owner)).unique())) missing.push(owner);
    }
    return { owners: 4 - missing.length, missing };
  },
});

export const capTripwire = internalQuery({
  args: {},
  returns: v.object({
    threshold: v.literal(1850),
    tables: v.array(v.object({
      table: v.union(v.literal("transactions"), v.literal("income"), v.literal("todos"), v.literal("btcBuys"), v.literal("btcBillPays"), v.literal("btcTransfers"), v.literal("btcAccounts")),
      countAtLeast: v.float64(), tripped: v.boolean(),
    })), anyTripped: v.boolean(),
  }),
  handler: async (ctx) => {
    const names = ["transactions", "income", "todos", "btcBuys", "btcBillPays", "btcTransfers", "btcAccounts"] as const;
    const tables = [];
    for (const table of names) {
      const countAtLeast = (await ctx.db.query(table).take(CAP_TRIPWIRE + 1)).length;
      tables.push({ table, countAtLeast, tripped: countAtLeast >= CAP_TRIPWIRE });
    }
    return { threshold: 1850 as const, tables, anyTripped: tables.some((table) => table.tripped) };
  },
});

