import { describe, expect, it } from "vitest";
import type { FunctionReference } from "convex/server";
import { setDeploymentEnv, testConvex, useIsolatedDeploymentEnv } from "./harness.test-utils";

useIsolatedDeploymentEnv();

describe("revision repair", () => {
  it("bumps every domain for every owner in one transaction", async () => {
    const t = testConvex();
    setDeploymentEnv({});
    await t.run(async (ctx) => {
      await ctx.db.insert("ownerRevisionState", {
        owner: "victor",
        revision: 7,
        domains: { transactions: 2, income: 3, todos: 4, btcBuys: 5, btcBillPays: 6, btcTransfers: 7, btcAccounts: 8, budget: 9, btcBalance: 10, balances: 11, finance: 12 },
        updatedAtMs: 1,
      });
    });
    await t.mutation("revisions:bumpAllDomains" as unknown as FunctionReference<"mutation", "internal", Record<string, never>, { owners: number }>, {});
    const rows = await t.run(async (ctx) => ctx.db.query("ownerRevisionState").collect());
    expect(rows).toHaveLength(4);
    const victor = rows.find((row) => row.owner === "victor");
    expect(victor?.revision).toBe(8);
    expect(victor?.domains).toEqual({ transactions: 3, income: 4, todos: 5, btcBuys: 6, btcBillPays: 7, btcTransfers: 8, btcAccounts: 9, budget: 10, btcBalance: 11, balances: 12, finance: 13 });
    for (const owner of ["rachel", "mason", "maddox"] as const) {
      const row = rows.find((candidate) => candidate.owner === owner);
      expect(row?.revision).toBe(1);
      expect(Object.values(row?.domains ?? {}).every((value) => value === 1)).toBe(true);
    }
  });
});
