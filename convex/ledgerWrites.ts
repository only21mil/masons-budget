import type { MutationCtx } from "./_generated/server";
import type { Doc, Id } from "./_generated/dataModel";
import type { WithoutSystemFields } from "convex/server";
import type { RevisionDomain } from "./revisions";

export type FamilyMember = "victor" | "rachel" | "mason" | "maddox";

export type TrackedTable =
  | "transactions"
  | "income"
  | "todos"
  | "btcBuys"
  | "btcBillPays"
  | "btcTransfers"
  | "btcAccounts"
  | "budgetDocuments"
  | "btcBalanceDocuments"
  | "balanceDocuments"
  | "financeDocuments";

export const TABLE_DOMAIN: Record<TrackedTable, RevisionDomain> = {
  transactions: "transactions",
  income: "income",
  todos: "todos",
  btcBuys: "btcBuys",
  btcBillPays: "btcBillPays",
  btcTransfers: "btcTransfers",
  btcAccounts: "btcAccounts",
  budgetDocuments: "budget",
  btcBalanceDocuments: "btcBalance",
  balanceDocuments: "balances",
  financeDocuments: "finance",
};

const allDomains = (): Record<RevisionDomain, number> => ({
  transactions: 0,
  income: 0,
  todos: 0,
  btcBuys: 0,
  btcBillPays: 0,
  btcTransfers: 0,
  btcAccounts: 0,
  budget: 0,
  btcBalance: 0,
  balances: 0,
  finance: 0,
});

const mutationTouches = new WeakMap<MutationCtx, {
  domains: Set<string>;
  owners: Set<FamilyMember>;
}>();

function familyMember(value: unknown): FamilyMember | undefined {
  return value === "victor" || value === "rachel" || value === "mason" || value === "maddox"
    ? value
    : undefined;
}

function ownersInRow(table: TrackedTable, row: unknown): FamilyMember[] {
  if (typeof row !== "object" || row === null) return [];
  const record = row as Record<string, unknown>;
  if (table === "financeDocuments") {
    const owners = new Set<FamilyMember>(["victor"]);
    const accounts = record.accounts;
    if (Array.isArray(accounts)) {
      for (const account of accounts) {
        if (typeof account === "object" && account !== null) {
          const owner = familyMember((account as Record<string, unknown>).owner);
          if (owner !== undefined) owners.add(owner);
        }
      }
    }
    return [...owners];
  }
  const owner = familyMember(record.owner);
  return owner === undefined ? [] : [owner];
}

async function bumpOwnerRevision(
  ctx: MutationCtx,
  owner: FamilyMember,
  domain: RevisionDomain,
): Promise<void> {
  const key = `${owner}:${domain}`;
  let touched = mutationTouches.get(ctx);
  if (touched === undefined) {
    touched = { domains: new Set<string>(), owners: new Set<FamilyMember>() };
    mutationTouches.set(ctx, touched);
  }
  if (touched.domains.has(key)) return;
  touched.domains.add(key);
  const bumpRevision = !touched.owners.has(owner);
  touched.owners.add(owner);

  const existing = await ctx.db
    .query("ownerRevisionState")
    .withIndex("by_owner", (q) => q.eq("owner", owner))
    .unique();
  const domains = existing?.domains ?? allDomains();
  const nextDomains = { ...domains, [domain]: domains[domain] + 1 };
  if (existing) {
    await ctx.db.patch(existing._id, {
      revision: existing.revision + (bumpRevision ? 1 : 0),
      domains: nextDomains,
      updatedAtMs: Date.now(),
    });
  } else {
    await ctx.db.insert("ownerRevisionState", {
      owner,
      revision: 1,
      domains: nextDomains,
      updatedAtMs: Date.now(),
    });
  }
}

async function bumpForRows(
  ctx: MutationCtx,
  table: TrackedTable,
  rows: readonly unknown[],
): Promise<void> {
  const owners = new Set<FamilyMember>();
  for (const row of rows) {
    for (const owner of ownersInRow(table, row)) owners.add(owner);
  }
  for (const owner of owners) await bumpOwnerRevision(ctx, owner, TABLE_DOMAIN[table]);
}

export async function ledgerInsert<T extends TrackedTable>(
  ctx: MutationCtx,
  table: T,
  row: WithoutSystemFields<Doc<T>>,
): Promise<Id<T>> {
  const id = await ctx.db.insert(table, row as never);
  await bumpForRows(ctx, table, [row]);
  return id;
}

export async function ledgerPatch<T extends TrackedTable>(
  ctx: MutationCtx,
  table: T,
  existing: Doc<T>,
  fields: Partial<WithoutSystemFields<Doc<T>>>,
): Promise<void> {
  await ctx.db.patch(existing._id, fields as never);
  const next = { ...existing, ...fields };
  await bumpForRows(ctx, table, [existing, next]);
}

export async function ledgerReplace<T extends TrackedTable>(
  ctx: MutationCtx,
  table: T,
  existing: Doc<T>,
  row: WithoutSystemFields<Doc<T>>,
): Promise<void> {
  await ctx.db.replace(existing._id, row as never);
  await bumpForRows(ctx, table, [existing, row]);
}

export async function ledgerDelete<T extends TrackedTable>(
  ctx: MutationCtx,
  table: T,
  existing: Doc<T>,
): Promise<void> {
  await ctx.db.delete(existing._id);
  await bumpForRows(ctx, table, [existing]);
}

