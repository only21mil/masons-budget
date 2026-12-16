import { v } from "convex/values";
import { internalMutation, internalQuery } from "./_generated/server";
import { familyMemberValidator } from "./schema";

export const REVISION_DOMAINS = [
  "transactions", "income", "todos", "btcBuys", "btcBillPays",
  "btcTransfers", "btcAccounts", "budget", "btcBalance", "balances", "finance",
] as const;
export type RevisionDomain = (typeof REVISION_DOMAINS)[number];
export const CAP_TRIPWIRE = 1850;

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

/** Repair revision fences after a rollback whose older writers skipped bumps. */
export const bumpAllDomains = internalMutation({
  args: {},
  returns: v.object({ owners: v.float64() }),
  handler: async (ctx) => {
    for (const owner of ["victor", "rachel", "mason", "maddox"] as const) {
      const existing = await ctx.db.query("ownerRevisionState")
        .withIndex("by_owner", (q) => q.eq("owner", owner)).unique();
      if (existing) {
        // revision-exempt: ownerRevisionState
        await ctx.db.patch(existing._id, {
          revision: existing.revision + 1,
          domains: {
            transactions: existing.domains.transactions + 1,
            income: existing.domains.income + 1,
            todos: existing.domains.todos + 1,
            btcBuys: existing.domains.btcBuys + 1,
            btcBillPays: existing.domains.btcBillPays + 1,
            btcTransfers: existing.domains.btcTransfers + 1,
            btcAccounts: existing.domains.btcAccounts + 1,
            budget: existing.domains.budget + 1,
            btcBalance: existing.domains.btcBalance + 1,
            balances: existing.domains.balances + 1,
            finance: existing.domains.finance + 1,
          },
          updatedAtMs: Date.now(),
        });
      } else {
        // revision-exempt: ownerRevisionState
        await ctx.db.insert("ownerRevisionState", {
          owner,
          revision: 1,
          domains: {
            transactions: 1, income: 1, todos: 1, btcBuys: 1, btcBillPays: 1,
            btcTransfers: 1, btcAccounts: 1, budget: 1, btcBalance: 1, balances: 1, finance: 1,
          },
          updatedAtMs: Date.now(),
        });
      }
    }
    return { owners: 4 };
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
