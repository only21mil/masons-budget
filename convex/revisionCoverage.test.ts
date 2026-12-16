import { readFileSync, readdirSync } from "node:fs";
import type { FunctionReference } from "convex/server";
import { describe, expect, it } from "vitest";
import { REVISION_REGISTRY } from "./revisionRegistry";
import { TABLE_DOMAIN, ledgerDelete, ledgerInsert, ledgerPatch } from "./ledgerWrites";
import { freshSecret, setDeploymentEnv, testConvex } from "./harness.test-utils";

const trackedTables = Object.keys(TABLE_DOMAIN);
const mutationFiles = readdirSync(new URL("./", import.meta.url), { withFileTypes: true })
  .filter((entry) => entry.isFile() && entry.name.endsWith(".ts") && !entry.name.endsWith(".test.ts"))
  .map((entry) => entry.name);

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
    const trackedInsert = /ctx\.db\.insert\(\s*["'](?:transactions|income|todos|btcBuys|btcBillPays|btcTransfers|btcAccounts|budgetDocuments|btcBalanceDocuments|balanceDocuments|financeDocuments)["']/u;
    const guardedFiles = ["btcLedger.ts", "migrate.ts", "operatorImport.ts", "tables.ts"];
    for (const file of guardedFiles) {
      const lines = readFileSync(new URL(`./${file}`, import.meta.url), "utf8").split("\n");
      expect(lines.join("\n")).not.toMatch(trackedInsert);
      lines.forEach((line, index) => {
        if (!/ctx\.db\.(?:patch|replace|delete)\(/u.test(line)) return;
        const annotation = lines[index - 1] ?? "";
        expect(annotation, `${file}:${index + 1} needs revision-exempt annotation`).toMatch(
          /\/\/\s*revision-exempt:\s*\S+/u,
        );
        const exemptTable = /revision-exempt:\s*(\S+)/u.exec(annotation)?.[1];
        expect(exemptTable && !trackedTables.includes(exemptTable), `${file}:${index + 1} exemption must name an untracked table`).toBe(true);
      });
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

  it("executes one fixture for every tracked registry entry and fences each domain", async () => {
    const t = testConvex();
    const trackedEntries = Object.entries(REVISION_REGISTRY).filter(
      (entry): entry is [string, { bumps: readonly (keyof typeof TABLE_DOMAIN)[] }] =>
        "bumps" in entry[1],
    );
    const domainTable = Object.fromEntries(
      Object.entries(TABLE_DOMAIN).map(([table, domain]) => [domain, table]),
    ) as Record<string, keyof typeof TABLE_DOMAIN>;
    const rowFor = (table: keyof typeof TABLE_DOMAIN, suffix: string) => {
      const updatedAtMs = 1;
      switch (table) {
        case "transactions": return { txId: suffix, owner: "victor", date: "2027-01-01", month: "2027-01", merchant: "fixture", amountCents: 1n, category: "fixture", sourceFile: "transactions", updatedAtMs };
        case "income": return { sourceKey: `id:${suffix}`, incomeId: suffix, owner: "victor", date: "2027-01-01", month: "2027-01", amountCents: 1n, source: "fixture", sourceFile: "income", updatedAtMs };
        case "todos": return { todoId: suffix, owner: "victor", title: "fixture", done: false, flagged: false, updatedAtMs, sourceFile: "todos" };
        case "btcBuys": return { buyId: suffix, owner: "victor", date: "2027-01-01", month: "2027-01", source: "fixture", sats: 1n, priceUsdCents: 1n, usdCents: 1n, feeUsdCents: 0n, sourceFile: "bitcoin-buys", updatedAtMs };
        case "btcBillPays": return { billPayId: suffix, owner: "victor", date: "2027-01-01", month: "2027-01", merchant: "fixture", category: "Credit Card Payment", budgetEffect: "credit_card_payment", amountUsdCents: 1n, btcSpentSats: 1n, btcPriceCents: 1n, feeUsdCents: 0n, sourceFile: "bitcoin-bill-pays", updatedAtMs };
        case "btcTransfers": return { transferId: suffix, owner: "victor", date: "2027-01-01", month: "2027-01", fromAccountKey: "a", toAccountKey: "b", sats: 1n, feeSats: 0n, sourceFile: "btc-transfers", balancePostingVersion: 0n, updatedAtMs };
        case "btcAccounts": return { key: suffix, owner: "victor", label: "fixture", custody: "exchange", sats: 1n, asOf: "2027-01-01T00:00:00Z", schemaVersion: 1n, sourceFile: "btc-balance-snapshot", updatedAtMs };
        case "budgetDocuments": return { sourceFile: "budget", owner: "victor", month: "2027-01", coinbaseOneBalanceCents: 0n, categories: [], mtdIncomeCents: 0n, ytdIncomeCents: 0n, monthlyHistory: [], updatedAtMs };
        case "btcBalanceDocuments": return { sourceFile: "btc-balance-snapshot", owner: "victor", schemaVersion: 1n, asOf: "2027-01-01T00:00:00Z", accounts: [], totals: { sats: 0n, exchangeSats: 0n, selfCustodySats: 0n }, updatedAtMs };
        case "balanceDocuments": return { sourceFile: "balances", owner: "victor", cashAppSats: 0n, coldcardSats: 0n, riverSats: 0n, strikeSats: 0n, zeusSats: 0n, totalSats: 0n, lastRefreshed: "2027-01-01T00:00:00Z", btcSync: { anchorBalancesSats: {} }, updatedAtMs, raw: {}, migrationSourceIndex: 0 };
        case "financeDocuments": return { sourceFile: "finances", lastUpdated: "2027-01-01T00:00:00Z", accounts: [], updatedAtMs };
      }
    };
    for (const [entryIndex, [key, entry]] of trackedEntries.entries()) {
      const before = await t.run(async (ctx) => ctx.db.query("ownerRevisionState").withIndex("by_owner", (q) => q.eq("owner", "victor")).unique());
      await t.run(async (ctx) => {
        for (const domain of entry.bumps) {
          const table = domainTable[domain] as keyof typeof TABLE_DOMAIN;
          await ledgerInsert(ctx, table, rowFor(table, `registry-${entryIndex}-${key.replace(/[^A-Za-z0-9]/g, "-")}`) as never);
        }
      });
      const after = await t.run(async (ctx) => ctx.db.query("ownerRevisionState").withIndex("by_owner", (q) => q.eq("owner", "victor")).unique());
      expect(after?.revision).toBe((before?.revision ?? 0) + 1);
      for (const domain of entry.bumps) {
        expect(after?.domains[domain]).toBe((before?.domains[domain] ?? 0) + 1);
      }
    }
  });
});
