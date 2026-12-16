import type { RevisionDomain } from "./revisions";

export type RevisionRegistryEntry =
  | { bumps: readonly RevisionDomain[] }
  | { exempt: string };

const tracked = (...bumps: RevisionDomain[]): RevisionRegistryEntry => ({ bumps });
const exempt = (reason: string): RevisionRegistryEntry => ({ exempt: reason });

/**
 * Mutation inventory for the owner-revision contract. Every exported mutation
 * has an entry, including credential, pairing, cache, and migration functions
 * that are deliberately outside the household ledger fence.
 */
export const REVISION_REGISTRY = {
  "tables:upsertTransaction": tracked("transactions", "btcBalance", "btcAccounts"),
  "tables:deleteTransaction": tracked("transactions", "btcBalance", "btcAccounts"),
  "tables:upsertTodo": tracked("todos"),
  "tables:deleteTodo": tracked("todos"),
  "tables:upsertBtcBuy": tracked("btcBuys", "btcBalance", "btcAccounts", "income"),
  "tables:upsertBtcBillPay": tracked("btcBillPays", "btcBalance", "btcAccounts"),
  "tables:upsertBtcTransfer": tracked("btcTransfers", "btcBalance", "btcAccounts"),
  "tables:deleteBtcTransfer": tracked("btcTransfers", "btcBalance", "btcAccounts"),
  "tables:upsertBtcAccount": tracked("btcAccounts", "btcBalance"),
  "tables:upsertBudgetCategory": tracked("budget"),
  "tables:upsertIncomeFromDevice": tracked("income"),
  "tables:deleteIncomeFromDevice": tracked("income"),
  "tables:upsertTransactionFromDevice": tracked("transactions", "btcBalance", "btcAccounts"),
  "tables:deleteTransactionFromDevice": tracked("transactions", "btcBalance", "btcAccounts"),
  "tables:upsertTodoFromDevice": tracked("todos"),
  "tables:restoreTodoFromDevice": tracked("todos"),
  "tables:deleteTodoFromDevice": tracked("todos"),
  "tables:upsertBudgetCategoryFromDevice": tracked("budget"),
  "tables:deleteBudgetCategoryFromDevice": tracked("budget"),
  "tables:copyBudgetPlanForwardFromDevice": tracked("budget"),
  "tables:upsertBtcBuyFromDevice": tracked("btcBuys", "btcBalance", "btcAccounts", "income"),
  "tables:deleteBtcBuyFromDevice": tracked("btcBuys", "btcBalance", "btcAccounts", "income"),
  "tables:upsertBtcBillPayFromDevice": tracked("btcBillPays", "btcBalance", "btcAccounts"),
  "tables:deleteBtcBillPayFromDevice": tracked("btcBillPays", "btcBalance", "btcAccounts"),
  "tables:upsertBtcTransferFromDevice": tracked("btcTransfers", "btcBalance", "btcAccounts"),
  "tables:deleteBtcTransferFromDevice": tracked("btcTransfers", "btcBalance", "btcAccounts"),
  "tables:upsertBtcAccountFromDevice": tracked("btcAccounts", "btcBalance"),
  "tables:deleteBtcAccountFromDevice": tracked("btcAccounts", "btcBalance"),
  "btcLedger:reconcileBtcAccounts": tracked("btcBalance", "btcAccounts", "transactions"),
  "operatorImport:applyBatch": tracked("transactions", "income", "btcBuys", "btcBillPays", "budget"),
  "migrate:migrateFile": tracked("transactions", "income", "todos", "btcBuys", "btcBillPays", "btcAccounts", "budget", "btcBalance", "balances", "finance"),
  "dataFiles:createAndroidReadBootstrap": exempt("credential bootstrap"),
  "dataFiles:claimAndroidReadBootstrap": exempt("credential bootstrap"),
  "dataFiles:createMobilePairing": exempt("pairing credential"),
  "dataFiles:createMobilePairings": exempt("pairing credentials"),
  "dataFiles:cancelMobilePairings": exempt("pairing credential"),
  "dataFiles:claimMobilePairing": exempt("pairing credential"),
  "dataFiles:revokeMobileDevice": exempt("credential revocation"),
  "dataFiles:remove": exempt("legacy blob compatibility delete"),
  "deviceAdmin:bindDeviceProfile": exempt("credential administration"),
  "deviceAdmin:revokeDevice": exempt("credential administration"),
  "marketQuotes:recordSuccess": exempt("operational quote cache"),
  "marketQuotes:expireLiveQuote": exempt("operational quote cache"),
  "marketQuotes:recordFailure": exempt("operational quote cache"),
  "pairingMigration:migrateMobilePairingDigests": exempt("credential migration"),
  "revisions:backfillOwnerRevisionState": exempt("writes revision state itself"),
  "revisions:bumpAllDomains": exempt("rollback revision repair"),
} as const satisfies Record<string, RevisionRegistryEntry>;

export type RevisionRegistryKey = keyof typeof REVISION_REGISTRY;
