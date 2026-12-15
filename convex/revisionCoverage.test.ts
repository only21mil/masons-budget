import { readFileSync } from "node:fs";
import type { FunctionReference } from "convex/server";
import { describe, expect, it } from "vitest";
import { REVISION_REGISTRY } from "./revisionRegistry";
import { TABLE_DOMAIN, ledgerDelete, ledgerInsert, ledgerPatch } from "./ledgerWrites";
import { freshSecret, setDeploymentEnv, testConvex } from "./harness.test-utils";

const trackedTables = Object.keys(TABLE_DOMAIN);
const mutationFiles = ["btcLedger.ts", "dataFiles.ts", "deviceAdmin.ts", "marketQuotes.ts", "migrate.ts", "operatorImport.ts", "pairingMigration.ts", "revisions.ts", "tables.ts"];

describe("owner revision coverage", () => {
  it("has one registry entry for every exported mutation", () => {
    const missing: string[] = [];
    for (const file of mutationFiles) {
      const source = readFileSync(new URL(`./${file}`, import.meta.url), "utf8");
      const moduleName = file.slice(0, -3);
      for (const match of source.matchAll(/export const (\w+) = (?:internalMutation|mutation)\(/g)) {
        const key = `${moduleName}:${match[1]}`;
        if (!(key in REVISION_REGISTRY)) missing.push(key);
      }
    }
    expect(missing).toEqual([]);
  });

  it("keeps tracked writes behind the choke point", () => {
    const directWrite = /ctx\.db\.(?:insert|patch|replace|delete)\(\s*["'](?:transactions|income|todos|btcBuys|btcBillPays|btcTransfers|btcAccounts|budgetDocuments|btcBalanceDocuments|balanceDocuments|financeDocuments)["']/u;
    for (const file of ["btcLedger.ts", "migrate.ts", "operatorImport.ts", "tables.ts"]) {
      expect(readFileSync(new URL(`./${file}`, import.meta.url), "utf8")).not.toMatch(directWrite);
    }
  });

  it("maps every tracked table to its exact domain", () => {
    expect(TABLE_DOMAIN).toEqual({
      transactions: "transactions", income: "income", todos: "todos",
      btcBuys: "btcBuys", btcBillPays: "btcBillPays", btcTransfers: "btcTransfers",
      btcAccounts: "btcAccounts", budgetDocuments: "budget", btcBalanceDocuments: "btcBalance",
      balanceDocuments: "balances", financeDocuments: "finance",
    });
  });

  it("bumps once for insert, edit, and delete while leaving a no-op replay stable", async () => {
    const t = testConvex();
    const readRevision = async () => t.run(async (ctx) => ctx.db.query("ownerRevisionState").withIndex("by_owner", (q) => q.eq("owner", "victor")).unique());
    const row = { txId: "coverage-1", owner: "victor" as const, date: "2027-01-01", month: "2027-01", merchant: "Synthetic", amountCents: 100n, category: "Test", sourceFile: "transactions", updatedAtMs: 1 };
    await t.run(async (ctx) => { await ledgerInsert(ctx, "transactions", row); });
    const inserted = await readRevision();
    expect(inserted?.revision).toBe(1);
    await t.run(async (ctx) => { const existing = await ctx.db.query("transactions").withIndex("by_source_tx_id", (q) => q.eq("sourceFile", "transactions").eq("txId", "coverage-1")).unique(); if (!existing) throw new Error("fixture missing"); await ledgerPatch(ctx, "transactions", existing, { merchant: "Edited", updatedAtMs: 2 }); });
    const edited = await readRevision();
    expect(edited?.revision).toBe(2);
    await t.run(async (ctx) => { const existing = await ctx.db.query("transactions").withIndex("by_source_tx_id", (q) => q.eq("sourceFile", "transactions").eq("txId", "coverage-1")).unique(); if (!existing) throw new Error("fixture missing"); await ledgerDelete(ctx, "transactions", existing); });
    const deleted = await readRevision();
    expect(deleted?.revision).toBe(3);
    const upsert = "tables:upsertTransaction" as unknown as FunctionReference<"mutation", "public", { transaction: { id: string; date: string; merchant: string; amountCents: bigint; category: string; owner: "victor" }; token: string }, unknown>;
    const token = freshSecret();
    setDeploymentEnv({ CONVEX_SYNC_TOKEN: token });
    const replay = { transaction: { id: "coverage-noop", date: "2027-01-01", merchant: "Synthetic", amountCents: 100n, category: "Groceries", owner: "victor" as const }, token };
    await t.mutation(upsert, replay);
    const beforeNoop = await readRevision();
    await t.mutation(upsert, replay);
    expect((await readRevision())?.revision).toBe(beforeNoop?.revision);
  });
});
