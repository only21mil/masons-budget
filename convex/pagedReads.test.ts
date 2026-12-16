import type { FunctionReference } from "convex/server";
import { describe, expect, it } from "vitest";
import { freshSecret, setDeploymentEnv, testConvex, useIsolatedDeploymentEnv } from "./harness.test-utils";

useIsolatedDeploymentEnv();
type Page = { rows: Array<Record<string, unknown>>; isDone: boolean; nextCursor: string | null; domainRevision: number };
const page = "tables:listTransactionsPage" as unknown as FunctionReference<"query", "public", { viewer: "victor" | "mason" | "maddox"; owner: "victor" | "mason" | "maddox"; cursor: string | null; pageSize: number; token: string }, { rows: Array<Record<string, unknown>>; isDone: boolean; nextCursor: string | null; domainRevision: number }>;
const fixture = JSON.parse(readFileSync(new URL("../shared/domain/fixtures/over-cap-ledger.json", import.meta.url), "utf8")) as {
  transactions: Array<{ txId: string; owner: "victor" | "mason" | "maddox"; date: string; amountCents: string; category: string }>;
};

describe("cursor-paged reads", () => {
  it("returns a bounded page and a revision fence", async () => {
    const t = testConvex();
    const token = freshSecret();
    setDeploymentEnv({ CONVEX_READ_TOKEN: token });
    await t.run(async (ctx) => {
      for (let i = 0; i < 3; i += 1) await ctx.db.insert("transactions", { txId: `page-${i}`, owner: "victor", date: "2027-01-01", month: "2027-01", merchant: "Synthetic", amountCents: 100n, category: "Groceries", sourceFile: "transactions", updatedAtMs: i });
      await ctx.db.insert("ownerRevisionState", { owner: "victor", revision: 1, domains: { transactions: 7, income: 0, todos: 0, btcBuys: 0, btcBillPays: 0, btcTransfers: 0, btcAccounts: 0, budget: 0, btcBalance: 0, balances: 0, finance: 0 }, updatedAtMs: 1 });
    });
    const result = await t.query(page, { viewer: "victor", owner: "victor", cursor: null, pageSize: 2, token });
    expect(result.rows).toHaveLength(2);
    expect(result.domainRevision).toBe(7);
    expect(result.isDone).toBe(false);
    await expect(t.query(page, { viewer: "victor", owner: "victor", cursor: null, pageSize: 0, token })).rejects.toThrow(/PAGE_SIZE_INVALID/);
  });

  it("drains every page and returns null only on the final page", async () => {
    const t = testConvex();
    const token = freshSecret();
    setDeploymentEnv({ CONVEX_READ_TOKEN: token });
    await t.run(async (ctx) => {
      for (let i = 0; i < 5; i += 1) {
        await ctx.db.insert("transactions", {
          txId: `drain-${i}`, owner: "victor", date: `2027-01-0${i + 1}`,
          month: "2027-01", merchant: "Synthetic", amountCents: 100n,
          category: "Groceries", sourceFile: "transactions", updatedAtMs: i,
        });
      }
    });
    let cursor: string | null = null;
    let pages = 0;
    while (true) {
      const result: Page = await t.query(page, { viewer: "victor", owner: "victor", cursor, pageSize: 2, token });
      pages += 1;
      if (result.isDone) {
        expect(result.nextCursor).toBeNull();
        break;
      }
      expect(result.nextCursor).toEqual(expect.any(String));
      cursor = result.nextCursor;
    }
    expect(pages).toBe(3);
  });

  it("assembles every multi-owner over-cap fixture row and preserves sums", async () => {
    const t = testConvex();
    const token = freshSecret();
    setDeploymentEnv({ CONVEX_READ_TOKEN: token });
    await t.run(async (ctx) => {
      for (const row of fixture.transactions) {
        await ctx.db.insert("transactions", {
          txId: row.txId,
          owner: row.owner,
          date: row.date,
          month: row.date.slice(0, 7),
          merchant: "over-cap",
          amountCents: BigInt(row.amountCents),
          category: row.category,
          sourceFile: row.owner === "victor" ? "transactions" : `${row.owner}-transactions`,
          updatedAtMs: 1,
        });
      }
    });
    const pageForOwner = async (owner: "victor" | "mason" | "maddox") => {
      let cursor: string | null = null;
      const rows: Array<{ amountCents: bigint }> = [];
      while (true) {
        const result: Page = await t.query(page, { viewer: owner, owner, cursor, pageSize: 500, token });
        rows.push(...result.rows as Array<{ amountCents: bigint }>);
        if (result.isDone) return rows;
        cursor = result.nextCursor;
      }
    };
    for (const owner of ["victor", "mason", "maddox"] as const) {
      const expected = fixture.transactions.filter((row) => row.owner === owner);
      const rows = await pageForOwner(owner);
      assert.equal(rows.length, expected.length, owner);
      assert.equal(rows.reduce((sum, row) => sum + row.amountCents, 0n), expected.reduce((sum, row) => sum + BigInt(row.amountCents), 0n), owner);
    }
  });
});
import { readFileSync } from "node:fs";
import assert from "node:assert/strict";
