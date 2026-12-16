import assert from "node:assert/strict"
import { readFileSync } from "node:fs"
import test from "node:test"

import { budgetBillPaysFor, budgetTransactionsFor, deriveBudgetSpend } from "../src/readModel.ts"
import { deriveMoneyOutToday } from "../src/moneyOutToday.ts"
import type { Budget, BTCBillPay, Transaction } from "../src/readModel.ts"

const fixture = JSON.parse(
  readFileSync(new URL("../fixtures/budget-moneyout-parity-cases.json", import.meta.url), "utf8"),
) as {
  contractVersion: number
  month: string
  budgets: Record<string, { owner: "victor" | "mason"; categories: Array<{ name: string; budgetCents: string }> }>
  transactions: Array<{ id: string; owner: "victor" | "mason"; date: string; category: string; amountCents: string }>
  billPays: Array<{ id: string; owner: "victor" | "mason"; date: string; category: string; budgetEffect: "budget_category" | "credit_card_payment"; amountUsdCents: string; feeUsdCents: string }>
  expect: { adultTotalSpendCents: string; adultUncategorisedCents: string; masonTotalSpendCents: string }
}

const transactions: Transaction[] = fixture.transactions.map((row) => ({
  id: row.id,
  updatedAtMs: 1,
  date: row.date,
  merchant: row.id,
  amount: BigInt(row.amountCents),
  category: row.category,
  card: null,
  note: null,
  owner: row.owner,
}))

const billPays: BTCBillPay[] = fixture.billPays.map((row) => ({
  id: row.id,
  updatedAtMs: 1,
  date: row.date,
  merchant: row.id,
  category: row.category,
  budgetEffect: row.budgetEffect,
  amountUsd: BigInt(row.amountUsdCents),
  btcSpentSats: 1n,
  btcPrice: 1n,
  platform: "River",
  note: null,
  feeUsd: BigInt(row.feeUsdCents),
  reference: null,
  owner: row.owner,
}))

function budgetFor(owner: "victor" | "mason"): Budget {
  const source = owner === "victor" ? fixture.budgets.adult : fixture.budgets.mason
  if (!source) throw new Error(`missing budget fixture for ${owner}`)
  return {
    updatedAtMs: 1,
    month: fixture.month,
    coinbaseOneBalance: 0n,
    categories: source.categories.map((category) => ({
      name: category.name,
      icon: null,
      budget: BigInt(category.budgetCents),
      spent: 0n,
    })),
    effectiveApr: null,
    strategyNote: null,
    income: null,
    mtdIncome: 0n,
    ytdIncome: 0n,
    monthlyHistory: [],
    owner,
  }
}

test("budget and Money Out parity executes every shared fixture case", () => {
  assert.equal(fixture.contractVersion, 1)
  const adultTransactions = budgetTransactionsFor("victor", transactions)
  const adultBillPays = budgetBillPaysFor("victor", billPays)
  const adultSpend = deriveBudgetSpend(budgetFor("victor"), adultTransactions, adultBillPays)
  assert.equal(adultSpend.totalSpend, BigInt(fixture.expect.adultTotalSpendCents))
  assert.equal(adultSpend.uncategorised, BigInt(fixture.expect.adultUncategorisedCents))

  const masonSpend = deriveBudgetSpend(
    budgetFor("mason"),
    budgetTransactionsFor("mason", transactions),
    budgetBillPaysFor("mason", billPays),
  )
  assert.equal(masonSpend.totalSpend, BigInt(fixture.expect.masonTotalSpendCents))

  const dates = [...new Set([...adultTransactions, ...adultBillPays].map((row) => row.date))]
  const moneyOutTotal = dates.reduce(
    (total, date) => total + deriveMoneyOutToday({
      activeProfile: "victor",
      date,
      transactions: adultTransactions,
      billPays: adultBillPays,
    }).totalCents,
    0n,
  )
  assert.equal(moneyOutTotal, adultSpend.totalSpend)
})
