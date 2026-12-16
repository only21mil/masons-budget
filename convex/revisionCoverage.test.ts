import { readFileSync, readdirSync } from "node:fs";
import { convexTest } from "convex-test";
import type { FunctionReference } from "convex/server";
import { describe, expect, it } from "vitest";
import { REVISION_REGISTRY } from "./revisionRegistry";
import { REVISION_DOMAINS, type RevisionDomain } from "./revisions";
import { TABLE_DOMAIN, ledgerDelete, ledgerInsert, ledgerPatch, type TrackedTable } from "./ledgerWrites";
import { freshSecret, pairMobileDevice, setDeploymentEnv, testConvex, useIsolatedDeploymentEnv } from "./harness.test-utils";
import { OPERATOR_IMPORT_SCHEMA } from "./operatorImportValidation";
import schema from "./schema";

useIsolatedDeploymentEnv();

const trackedTables = Object.keys(TABLE_DOMAIN) as TrackedTable[];

// Every Convex source module: `_generated/` is a directory (skipped by isFile),
// and test files, the shared test harness, and the generated-server stub are
// not deployed functions.
const sourceFiles = readdirSync(new URL("./", import.meta.url), { withFileTypes: true })
  .filter((entry) => entry.isFile() && entry.name.endsWith(".ts"))
  .map((entry) => entry.name)
  .filter((name) => !/\.test(?:-utils|-stub)?\.ts$/u.test(name));
// Every module that may write the database, except the choke point itself.
const mutationFiles = sourceFiles.filter((name) => name !== "ledgerWrites.ts");
const readSource = (file: string) => readFileSync(new URL(`./${file}`, import.meta.url), "utf8");

describe("owner revision coverage", () => {
  it("has one registry entry for every exported mutation", () => {
    const missing: string[] = [];
    for (const file of sourceFiles) {
      const source = readSource(file);
      const moduleName = file.slice(0, -3);
      for (const match of source.matchAll(/export const (\w+) = (?:internalMutation|mutation)\(/g)) {
        const key = `${moduleName}:${match[1]}`;
        if (!(key in REVISION_REGISTRY)) missing.push(key);
      }
    }
    expect(missing).toEqual([]);
    expect(mutationFiles).toEqual(expect.arrayContaining(["tables.ts", "btcLedger.ts", "operatorImport.ts", "migrate.ts", "dataFiles.ts"]));
  });

  it("keeps tracked inserts behind the choke point in every Convex module", () => {
    const trackedInsert = new RegExp(String.raw`ctx\.db\.insert\(\s*["'](?:${trackedTables.join("|")})["']`, "u");
    // A non-literal table argument could smuggle a tracked insert past the
    // literal check, so it is refused everywhere outside ledgerWrites.ts.
    const dynamicInsert = /ctx\.db\.insert\(\s*(?!["'])/u;
    const offenders: string[] = [];
    for (const file of mutationFiles) {
      readSource(file).split("\n").forEach((line, index) => {
        if (trackedInsert.test(line) || dynamicInsert.test(line)) offenders.push(`${file}:${index + 1}`);
      });
    }
    expect(offenders).toEqual([]);
  });

  it("annotates every direct patch, replace, or delete outside the choke point in every Convex module", () => {
    // Modules that write only device, pairing, bootstrap, cache, or legacy data-file tables carry
    // no per-line annotations. Each is audited here: the direct-write count is
    // pinned (a new write fails this test until re-audited) and the module must
    // never name a tracked table, so none of its writes can touch one.
    const untrackedOnlyModules: Record<string, number> = {
      "dataFiles.ts": 7, "deviceAdmin.ts": 2, "deviceAuth.ts": 3, "marketQuotes.ts": 4, "pairingMigration.ts": 1,
    };
    const trackedLiteral = new RegExp(String.raw`["'](?:${trackedTables.join("|")})["']`, "u");
    const directWrite = /ctx\.db\.(?:patch|replace|delete)\(/u;
    for (const file of mutationFiles) {
      const lines = readSource(file).split("\n");
      const auditedCount = untrackedOnlyModules[file];
      if (auditedCount !== undefined) {
        expect(lines.filter((line) => directWrite.test(line)).length, `${file} direct-write count changed; re-audit as untracked-only`).toBe(auditedCount);
        expect(lines.filter((line) => trackedLiteral.test(line)), `${file} must not name a tracked table`).toEqual([]);
        continue;
      }
      lines.forEach((line, index) => {
        if (!directWrite.test(line)) return;
        const annotation = lines[index - 1] ?? "";
        expect(annotation, `${file}:${index + 1} needs revision-exempt annotation`).toMatch(
          /\/\/\s*revision-exempt:\s*\S+/u,
        );
        const exemptTable = /revision-exempt:\s*(\S+)/u.exec(annotation)?.[1];
        expect(exemptTable && !trackedTables.includes(exemptTable as TrackedTable), `${file}:${index + 1} exemption must name an untracked table`).toBe(true);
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
});

// ── Layer 3: every tracked registry entry runs as a real mutation ──

type Owner = "victor" | "rachel" | "mason" | "maddox";
const OWNERS: readonly Owner[] = ["victor", "rachel", "mason", "maddox"];
type Harness = ReturnType<typeof fixtureConvex>;
type Device = { deviceId: string; deviceToken: string };
type World = { t: Harness; token: string; device: Device };
type Fixture = {
  /** Distinguishes several variants of one registry entry. */
  label?: string;
  /** Seeds the reconcile-ready (not yet posting-activated) Bitcoin ledger. */
  unactivatedLedger?: boolean;
  setup?: (world: World) => Promise<unknown>;
  act: (world: World, setup: unknown) => Promise<unknown>;
};

const fixtureModules: Record<string, () => Promise<unknown>> = {
  "./_generated/server.ts": () => import("./generatedServer.test-stub"),
  "./btcLedger.ts": () => import("./btcLedger"),
  "./dataFiles.ts": () => import("./dataFiles"),
  "./dateValidation.ts": () => import("./dateValidation"),
  "./deviceAuth.ts": () => import("./deviceAuth"),
  "./ledgerWrites.ts": () => import("./ledgerWrites"),
  "./migrate.ts": () => import("./migrate"),
  "./operatorImport.ts": () => import("./operatorImport"),
  "./operatorImportValidation.ts": () => import("./operatorImportValidation"),
  "./revisions.ts": () => import("./revisions"),
  "./tables.ts": () => import("./tables"),
  "./todoNormalize.ts": () => import("./todoNormalize"),
};

function fixtureConvex() {
  return convexTest(schema, fixtureModules);
}

type AnyArgs = Record<string, unknown>;
const publicMutation = (path: string) =>
  path as unknown as FunctionReference<"mutation", "public", AnyArgs, Record<string, unknown>>;
const internalMutationRef = (path: string) =>
  path as unknown as FunctionReference<"mutation", "internal", AnyArgs, Record<string, unknown>>;
const internalQueryRef = (path: string) =>
  path as unknown as FunctionReference<"query", "internal", AnyArgs, Record<string, unknown>>;

const TODAY = new Date().toISOString().slice(0, 10);
const CURRENT_MONTH = TODAY.slice(0, 7);
const AS_OF = "2026-07-30T00:00:00.000Z";
const ACCOUNTS = [
  { key: "river", label: "River", custody: "exchange" as const, sats: 2_000_000n },
  { key: "coldcard", label: "Coldcard", custody: "self_custody" as const, sats: 1_000_000n },
];

async function seedWorld(t: Harness, activated: boolean) {
  await t.run(async (ctx) => {
    await ctx.db.insert("budgetDocuments", {
      sourceFile: "budget", owner: "victor", month: CURRENT_MONTH, coinbaseOneBalanceCents: 0n,
      categories: [
        { name: "Food", budgetCents: 40_000n },
        { name: "Bills", budgetCents: 100_000n },
        { name: "Fun", budgetCents: 20_000n },
        { name: "Groceries", budgetCents: 30_000n },
      ],
      mtdIncomeCents: 0n, ytdIncomeCents: 0n, monthlyHistory: [], updatedAtMs: 10,
    });
    await ctx.db.insert("budgetDocuments", {
      sourceFile: "mason-budget", owner: "mason", month: CURRENT_MONTH, coinbaseOneBalanceCents: 0n,
      categories: [{ name: "Spending", budgetCents: 10_000n }],
      mtdIncomeCents: 0n, ytdIncomeCents: 0n, monthlyHistory: [], updatedAtMs: 10,
    });
    await ctx.db.insert("btcBalanceDocuments", {
      sourceFile: "btc-balance-snapshot", owner: "victor", schemaVersion: 2n, asOf: AS_OF,
      accounts: ACCOUNTS,
      totals: { sats: 3_000_000n, exchangeSats: 2_000_000n, selfCustodySats: 1_000_000n },
      ...(activated ? { postingActivatedAtMs: 1 } : {}),
      updatedAtMs: 10,
    });
    for (const account of ACCOUNTS) {
      await ctx.db.insert("btcAccounts", {
        ...account, owner: "victor", asOf: AS_OF, schemaVersion: 2n,
        sourceFile: "btc-balance-snapshot", updatedAtMs: 10,
      });
    }
  });
}

const auth = (world: World) => ({ deviceId: world.device.deviceId, deviceToken: world.device.deviceToken });
const updatedAtOf = (result: unknown) => {
  const value = (result as { updatedAtMs?: unknown }).updatedAtMs;
  if (typeof value !== "number") throw new Error("fixture setup returned no updatedAtMs");
  return value;
};
async function rowUpdatedAt(world: World, table: TrackedTable, match: (row: Record<string, unknown>) => boolean) {
  const rows = await world.t.run(async (ctx) => ctx.db.query(table).collect());
  const row = (rows as unknown as Record<string, unknown>[]).find(match);
  if (!row || typeof row.updatedAtMs !== "number") throw new Error(`fixture row missing in ${table}`);
  return row.updatedAtMs;
}
const btcDocumentRevision = (world: World) =>
  rowUpdatedAt(world, "btcBalanceDocuments", (row) => row.sourceFile === "btc-balance-snapshot");
const budgetRevision = (world: World) =>
  rowUpdatedAt(world, "budgetDocuments", (row) => row.sourceFile === "budget");

const adminTransaction = {
  id: "l3-admin-tx", date: TODAY, merchant: "Fixture", amountCents: 100n, kind: "spend",
  category: "Food", owner: "victor", card: "river", amountSats: 50n, bitcoinAccountKey: "river",
};
const deviceTransaction = {
  id: "l3-device-tx", owner: "victor", date: TODAY, merchant: "Fixture", amountCents: 100n,
  kind: "spend", category: "Food", card: "river", amountSats: 50n, bitcoinAccountKey: "river",
};
const todo = { id: "l3-todo", owner: "victor", title: "Fixture todo", done: false, flagged: false };
const buy = { id: "l3-buy", owner: "victor", date: TODAY, source: "river", sats: 100n, priceUsdCents: 100_000_000n, usdCents: 100n };
const billPay = {
  id: "l3-bill-pay", owner: "victor", date: TODAY, merchant: "Utility", category: "Bills",
  budgetEffect: "budget_category", amountUsdCents: 100n, btcSpentSats: 1_250n,
  btcPriceCents: 10_000_000n, platform: "river_bitcoin_bill_pay", feeUsdCents: 25n,
};
const transfer = { id: "l3-transfer", owner: "victor", date: TODAY, fromAccountKey: "river", toAccountKey: "coldcard", sats: 5n, feeSats: 1n };
const watchAccount = { key: "l3-watch", owner: "victor", label: "Watch only", custody: "self_custody", sats: 0n, asOf: AS_OF };
const income = { id: "l3-income", owner: "victor", date: TODAY, amountCents: 100n, source: "Payroll" };

const device = (world: World, path: string, args: AnyArgs) =>
  world.t.mutation(publicMutation(`tables:${path}`), { ...auth(world), ...args });
const admin = (world: World, path: string, args: AnyArgs) =>
  world.t.mutation(publicMutation(`tables:${path}`), { ...args, token: world.token });

const upsertDeviceTodo = (world: World) =>
  device(world, "upsertTodoFromDevice", { activeProfile: "victor", owner: "victor", sourceFile: "todos", operation: "create", todo });
const upsertDeviceBuy = (world: World) =>
  device(world, "upsertBtcBuyFromDevice", { owner: "victor", sourceFile: "bitcoin-buys", buy });
const upsertDeviceBillPay = (world: World) =>
  device(world, "upsertBtcBillPayFromDevice", { owner: "victor", sourceFile: "bitcoin-bill-pays", billPay });
const upsertDeviceTransfer = (world: World) =>
  device(world, "upsertBtcTransferFromDevice", { owner: "victor", sourceFile: "btc-transfers", transfer });
const upsertDeviceAccount = async (world: World) =>
  device(world, "upsertBtcAccountFromDevice", {
    owner: "victor", sourceFile: "btc-balance-snapshot",
    baseUpdatedAtMs: await btcDocumentRevision(world), account: watchAccount,
  });

function operatorManifest() {
  return {
    schema: OPERATOR_IMPORT_SCHEMA,
    batch_id: "l3-operator-batch",
    ops: [{
      kind: "transaction", op_id: "l3-op", record_id: "l3-record", source_locator: "l3-locator",
      owner: "victor", source_file: "transactions", date: TODAY, merchant: "Operator fixture",
      amount_cents: "8200", transaction_kind: "spend", category: "Groceries", card: "Card",
    }],
    duplicate_attestations: [],
  };
}

function migrateFixture(file: string, data: unknown): Fixture {
  return {
    label: file,
    setup: async (world) => {
      await world.t.run(async (ctx) => {
        await ctx.db.insert("dataFiles", { name: file, data, version: 1, updatedAt: 1 });
      });
      return world.t.mutation(internalMutationRef("migrate:migrateFile"), { file });
    },
    act: (world, setup) => world.t.mutation(internalMutationRef("migrate:migrateFile"), {
      file, apply: true,
      expectedPlanFingerprint: (setup as { frozenPlanFingerprint: string }).frozenPlanFingerprint,
    }),
  };
}

const FIXTURES: Record<string, Fixture | readonly Fixture[]> = {
  "tables:upsertTransaction": {
    act: (world) => admin(world, "upsertTransaction", { transaction: adminTransaction }),
  },
  "tables:deleteTransaction": {
    setup: (world) => admin(world, "upsertTransaction", { transaction: adminTransaction }),
    act: async (world) => admin(world, "deleteTransaction", {
      txId: adminTransaction.id, owner: "victor",
      baseUpdatedAtMs: await rowUpdatedAt(world, "transactions", (row) => row.txId === adminTransaction.id),
    }),
  },
  "tables:upsertTodo": {
    act: (world) => admin(world, "upsertTodo", { todo }),
  },
  "tables:deleteTodo": {
    setup: (world) => admin(world, "upsertTodo", { todo }),
    act: (world) => admin(world, "deleteTodo", { todoId: todo.id }),
  },
  "tables:upsertBtcBuy": {
    act: (world) => admin(world, "upsertBtcBuy", {
      buy,
      linkedIncome: { id: buy.id, owner: "victor", date: TODAY, amountCents: buy.usdCents, source: "Payroll", sourceFile: "income" },
    }),
  },
  "tables:upsertBtcBillPay": {
    act: (world) => admin(world, "upsertBtcBillPay", { billPay }),
  },
  "tables:upsertBtcTransfer": {
    act: (world) => admin(world, "upsertBtcTransfer", { transfer, sourceFile: "btc-transfers" }),
  },
  "tables:deleteBtcTransfer": {
    setup: (world) => admin(world, "upsertBtcTransfer", { transfer, sourceFile: "btc-transfers" }),
    act: async (world) => admin(world, "deleteBtcTransfer", {
      transferId: transfer.id, owner: "victor",
      baseUpdatedAtMs: await rowUpdatedAt(world, "btcTransfers", (row) => row.transferId === transfer.id),
    }),
  },
  "tables:upsertBtcAccount": {
    act: async (world) => admin(world, "upsertBtcAccount", {
      account: watchAccount, sourceFile: "btc-balance-snapshot", baseUpdatedAtMs: await btcDocumentRevision(world),
    }),
  },
  "tables:upsertBudgetCategory": {
    act: (world) => admin(world, "upsertBudgetCategory", {
      viewer: "victor", month: CURRENT_MONTH, category: { name: "Travel", budgetCents: 5_000n },
    }),
  },
  "tables:upsertIncomeFromDevice": {
    act: (world) => device(world, "upsertIncomeFromDevice", { owner: "victor", sourceFile: "income", income }),
  },
  "tables:deleteIncomeFromDevice": {
    setup: (world) => device(world, "upsertIncomeFromDevice", { owner: "victor", sourceFile: "income", income }),
    act: (world, setup) => device(world, "deleteIncomeFromDevice", {
      owner: "victor", sourceFile: "income", entityId: income.id, baseUpdatedAtMs: updatedAtOf(setup),
    }),
  },
  "tables:upsertTransactionFromDevice": {
    act: (world) => device(world, "upsertTransactionFromDevice", { owner: "victor", sourceFile: "transactions", transaction: deviceTransaction }),
  },
  "tables:deleteTransactionFromDevice": {
    setup: (world) => device(world, "upsertTransactionFromDevice", { owner: "victor", sourceFile: "transactions", transaction: deviceTransaction }),
    act: (world, setup) => device(world, "deleteTransactionFromDevice", {
      owner: "victor", sourceFile: "transactions", entityId: deviceTransaction.id, baseUpdatedAtMs: updatedAtOf(setup),
    }),
  },
  "tables:upsertTodoFromDevice": {
    act: (world) => upsertDeviceTodo(world),
  },
  "tables:restoreTodoFromDevice": {
    setup: async (world) => {
      const created = await upsertDeviceTodo(world);
      await device(world, "deleteTodoFromDevice", {
        activeProfile: "victor", owner: "victor", sourceFile: "todos", entityId: todo.id, baseUpdatedAtMs: updatedAtOf(created),
      });
      return created;
    },
    act: (world, setup) => device(world, "restoreTodoFromDevice", {
      activeProfile: "victor", owner: "victor", sourceFile: "todos", entityId: todo.id, baseUpdatedAtMs: updatedAtOf(setup),
    }),
  },
  "tables:deleteTodoFromDevice": {
    setup: (world) => upsertDeviceTodo(world),
    act: (world, setup) => device(world, "deleteTodoFromDevice", {
      activeProfile: "victor", owner: "victor", sourceFile: "todos", entityId: todo.id, baseUpdatedAtMs: updatedAtOf(setup),
    }),
  },
  "tables:upsertBudgetCategoryFromDevice": {
    act: async (world) => device(world, "upsertBudgetCategoryFromDevice", {
      owner: "victor", sourceFile: "budget", month: CURRENT_MONTH,
      baseUpdatedAtMs: await budgetRevision(world), category: { name: "Travel", budgetCents: 5_000n },
    }),
  },
  "tables:deleteBudgetCategoryFromDevice": {
    act: async (world) => device(world, "deleteBudgetCategoryFromDevice", {
      owner: "victor", sourceFile: "budget", month: CURRENT_MONTH, entityId: "fun", baseUpdatedAtMs: await budgetRevision(world),
    }),
  },
  "tables:copyBudgetPlanForwardFromDevice": {
    act: async (world) => device(world, "copyBudgetPlanForwardFromDevice", {
      owner: "victor", sourceFile: "budget", baseUpdatedAtMs: await budgetRevision(world),
    }),
  },
  "tables:upsertBtcBuyFromDevice": {
    act: (world) => upsertDeviceBuy(world),
  },
  "tables:deleteBtcBuyFromDevice": {
    setup: (world) => upsertDeviceBuy(world),
    act: (world, setup) => device(world, "deleteBtcBuyFromDevice", {
      owner: "victor", sourceFile: "bitcoin-buys", entityId: buy.id, baseUpdatedAtMs: updatedAtOf(setup),
    }),
  },
  "tables:upsertBtcBillPayFromDevice": {
    act: (world) => upsertDeviceBillPay(world),
  },
  "tables:deleteBtcBillPayFromDevice": {
    setup: (world) => upsertDeviceBillPay(world),
    act: (world, setup) => device(world, "deleteBtcBillPayFromDevice", {
      owner: "victor", sourceFile: "bitcoin-bill-pays", entityId: billPay.id, baseUpdatedAtMs: updatedAtOf(setup),
    }),
  },
  "tables:upsertBtcTransferFromDevice": {
    act: (world) => upsertDeviceTransfer(world),
  },
  "tables:deleteBtcTransferFromDevice": {
    setup: (world) => upsertDeviceTransfer(world),
    act: (world, setup) => device(world, "deleteBtcTransferFromDevice", {
      owner: "victor", sourceFile: "btc-transfers", entityId: transfer.id, baseUpdatedAtMs: updatedAtOf(setup),
    }),
  },
  "tables:upsertBtcAccountFromDevice": {
    act: (world) => upsertDeviceAccount(world),
  },
  "tables:deleteBtcAccountFromDevice": {
    setup: (world) => upsertDeviceAccount(world),
    act: async (world) => device(world, "deleteBtcAccountFromDevice", {
      owner: "victor", sourceFile: "btc-balance-snapshot", entityId: watchAccount.key,
      baseUpdatedAtMs: await btcDocumentRevision(world),
    }),
  },
  "btcLedger:reconcileBtcAccounts": {
    unactivatedLedger: true,
    act: async (world) => world.t.mutation(internalMutationRef("btcLedger:reconcileBtcAccounts"), {
      owner: "victor", expectedUpdatedAtMs: await btcDocumentRevision(world), asOf: AS_OF,
      accounts: ACCOUNTS.map((account) => ({ ...account, sats: account.sats + 10n })),
    }),
  },
  "operatorImport:applyBatch": {
    setup: (world) => world.t.query(internalQueryRef("operatorImport:preflightBatch"), { manifest: operatorManifest() }),
    act: (world, setup) => {
      const plan = setup as { plan_fingerprint: string; state_fingerprint: string };
      return world.t.mutation(internalMutationRef("operatorImport:applyBatch"), {
        manifest: operatorManifest(),
        expected_plan_fingerprint: plan.plan_fingerprint,
        expected_state_fingerprint: plan.state_fingerprint,
      });
    },
  },
  // Two variants: the finance document spans adult and child owners, and the
  // balances document is the only writer of the `balances` domain.
  "migrate:migrateFile": [
    migrateFixture("finances", {
      lastUpdated: "2026-07-18T12:00:00Z",
      mason_401k: { owner: "mason", provider: "Mason provider", total: 10.05, holdings: [] },
    }),
    migrateFixture("balances", {
      cashapp: 0, coldcard: 0.1, river: 0.2, strike: 0, zeus: 0, total: 0.3,
      lastRefreshed: "2026-07-26T23:59:59Z",
      btc_sync: { anchor_balances: { cashapp: 0, coldcard: 0.1, river: 0.2, strike: 0, zeus: 0, total: 0.3 } },
    }),
  ],
};

type Snapshot = Map<string, { table: TrackedTable; row: Record<string, unknown> }>;
type RevisionState = Record<Owner, { revision: number; domains: Record<RevisionDomain, number> }>;

const stable = (value: unknown) =>
  JSON.stringify(value, (_key, item: unknown) => (typeof item === "bigint" ? `${item}n` : item));

async function snapshotTracked(t: Harness): Promise<Snapshot> {
  const snapshot: Snapshot = new Map();
  for (const table of trackedTables) {
    const rows = await t.run(async (ctx) => ctx.db.query(table).collect());
    for (const row of rows as unknown as Record<string, unknown>[]) {
      snapshot.set(`${table}:${String(row._id)}`, { table, row });
    }
  }
  return snapshot;
}

async function revisionState(t: Harness): Promise<RevisionState> {
  const rows = await t.run(async (ctx) => ctx.db.query("ownerRevisionState").collect());
  const state = {} as RevisionState;
  for (const owner of OWNERS) {
    const row = rows.find((candidate) => candidate.owner === owner);
    if (!row) throw new Error(`missing ownerRevisionState for ${owner}`);
    state[owner] = { revision: row.revision, domains: { ...row.domains } };
  }
  return state;
}

/** Owners a row belongs to, mirroring the choke point's ownership rule. */
function rowOwners(table: TrackedTable, row: Record<string, unknown>): Owner[] {
  const isOwner = (value: unknown): value is Owner => OWNERS.includes(value as Owner);
  if (table === "financeDocuments") {
    const owners = new Set<Owner>(["victor"]);
    const accounts = Array.isArray(row.accounts) ? (row.accounts as Record<string, unknown>[]) : [];
    for (const account of accounts) if (isOwner(account.owner)) owners.add(account.owner);
    return [...owners];
  }
  return isOwner(row.owner) ? [row.owner] : [];
}

function changedPairs(before: Snapshot, after: Snapshot): Map<Owner, Set<RevisionDomain>> {
  const changed = new Map<Owner, Set<RevisionDomain>>();
  const mark = (table: TrackedTable, row: Record<string, unknown>) => {
    for (const owner of rowOwners(table, row)) {
      const domains = changed.get(owner) ?? new Set<RevisionDomain>();
      domains.add(TABLE_DOMAIN[table]);
      changed.set(owner, domains);
    }
  };
  for (const key of new Set([...before.keys(), ...after.keys()])) {
    const previous = before.get(key);
    const next = after.get(key);
    if (previous && next && stable(previous.row) === stable(next.row)) continue;
    if (previous) mark(previous.table, previous.row);
    if (next) mark(next.table, next.row);
  }
  return changed;
}

describe("owner revision coverage by real mutation execution", () => {
  const trackedEntries = Object.entries(REVISION_REGISTRY).filter(
    (entry): entry is [string, { bumps: readonly RevisionDomain[] }] => "bumps" in entry[1],
  );
  const cases = trackedEntries.flatMap(([key, entry]) => {
    const fixtures = FIXTURES[key];
    const list: readonly Fixture[] = fixtures === undefined ? [] : Array.isArray(fixtures) ? fixtures : [fixtures as Fixture];
    return list.map((fixture) => ({
      name: fixture.label === undefined ? key : `${key} (${fixture.label})`, key, bumps: entry.bumps, fixture,
    }));
  });
  const exercised = new Set<RevisionDomain>();

  it("has an executable fixture for every tracked registry entry and no stale fixtures", () => {
    expect(Object.keys(FIXTURES).sort()).toEqual(trackedEntries.map(([key]) => key).sort());
    expect(new Set(cases.map(({ key }) => key)).size).toBe(trackedEntries.length);
  });

  it.each(cases)("$name bumps exactly the owners and domains whose rows changed", async ({ name, bumps, fixture }) => {
    const t = fixtureConvex();
    const token = freshSecret();
    setDeploymentEnv({ CONVEX_SYNC_TOKEN: token });
    await seedWorld(t, fixture.unactivatedLedger !== true);
    await t.mutation(internalMutationRef("revisions:backfillOwnerRevisionState"), {});
    const paired = await pairMobileDevice(t, token, "l3-device", [
      "todos:write", "transactions:write", "budget:write", "bitcoin:write",
    ], "victor");
    const world: World = { t, token, device: paired };
    const setupResult = fixture.setup ? await fixture.setup(world) : undefined;

    const rowsBefore = await snapshotTracked(t);
    const revisionsBefore = await revisionState(t);
    await fixture.act(world, setupResult);
    const rowsAfter = await snapshotTracked(t);
    const revisionsAfter = await revisionState(t);

    const changed = changedPairs(rowsBefore, rowsAfter);
    expect(changed.size, `${name} fixture changed no tracked rows`).toBeGreaterThan(0);
    for (const owner of OWNERS) {
      const domains = changed.get(owner);
      if (!domains) {
        expect(revisionsAfter[owner], `${name}: untouched ${owner} must not move`).toEqual(revisionsBefore[owner]);
        continue;
      }
      for (const domain of domains) {
        expect(bumps, `${name} changed ${owner}/${domain} outside its registry entry`).toContain(domain);
        exercised.add(domain);
      }
      expect(revisionsAfter[owner].revision, `${name}: ${owner} revision`).toBe(revisionsBefore[owner].revision + 1);
      for (const domain of REVISION_DOMAINS) {
        const expected = revisionsBefore[owner].domains[domain] + (domains.has(domain) ? 1 : 0);
        expect(revisionsAfter[owner].domains[domain], `${name}: ${owner}/${domain}`).toBe(expected);
      }
    }
  });

  // Runs after the fixtures above (vitest executes a file's tests in order).
  it("exercises every revision domain through at least one real mutation", () => {
    expect([...exercised].sort()).toEqual([...REVISION_DOMAINS].sort());
  });
});
