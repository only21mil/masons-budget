import assert from "node:assert/strict"
import { readFileSync } from "node:fs"
import test from "node:test"

import { budgetBillPaysFor, budgetTransactionsFor, deriveBudgetSpend } from "../src/readModel.ts"
import { deriveMoneyOutToday } from "../src/moneyOutToday.ts"
import { isExcludedFromSpend } from "../src/spendRule.ts"
import type { Budget, BTCBillPay, Transaction } from "../src/readModel.ts"

const fixture = JSON.parse(readFileSync(new URL("../fixtures/budget-moneyout-parity-cases.json", import.meta.url), "utf8")) as {
  contractVersion: number
  month: string
  budgets: Record<string, { owner: "victor" | "mason"; categories: Array<{ name: string; budgetCents: string }> }>
  transactions: Array<{ id: string; owner: "victor" | "rachel" | "mason"; date: string; category: string; amountCents: string }>
  billPays: Array<{ id: string; owner: "victor" | "rachel" | "mason"; date: string; category: string; budgetEffect?: "budget_category" | "credit_card_payment"; amountUsdCents: string; feeUsdCents: string }>
  expect: Record<string, { sameAs?: string; budget?: { categories: Array<{ name: string; spent: string; remaining: string; isOverBudget: boolean }>; planned: string; actual: string; remaining: string; uncategorised: string; totalSpend: string; overBudgetCount: number }; moneyOutByDay: Record<string, string>; moneyOutMonthSum: string }>
}

const transactions: Transaction[] = fixture.transactions.map((row) => ({ id: row.id, updatedAtMs: 1, date: row.date, merchant: row.id, amount: BigInt(row.amountCents), category: row.category, card: null, note: null, owner: row.owner }))
const billPays: BTCBillPay[] = fixture.billPays.map((row) => ({ id: row.id, updatedAtMs: 1, date: row.date, merchant: row.id, category: row.category, ...(row.budgetEffect === undefined ? {} : { budgetEffect: row.budgetEffect }), amountUsd: BigInt(row.amountUsdCents), btcSpentSats: 1n, btcPrice: 1n, platform: "River", note: null, feeUsd: BigInt(row.feeUsdCents), reference: null, owner: row.owner }))

function budgetFor(owner: "victor" | "mason"): Budget {
  const source = owner === "victor" ? fixture.budgets.adult : fixture.budgets.mason
  if (source === undefined) throw new Error(`missing budget fixture for ${owner}`)
  return { updatedAtMs: 1, month: fixture.month, coinbaseOneBalance: 0n, categories: source.categories.map((category) => ({ name: category.name, icon: null, budget: BigInt(category.budgetCents), spent: 0n })), effectiveApr: null, strategyNote: null, income: null, mtdIncome: 0n, ytdIncome: 0n, monthlyHistory: [], owner }
}

test("budget and Money Out parity executes the complete Contract 3.5 fixture for every profile", () => {
  assert.equal(fixture.contractVersion, 1)
  for (const profile of ["rachel", "victor", "mason"] as const) {
    const expected = fixture.expect[profile]
    if (expected === undefined) throw new Error(`missing expected fixture for ${profile}`)
    const canonical = expected.sameAs ? fixture.expect[expected.sameAs] : expected
    if (canonical === undefined) throw new Error(`missing canonical expected fixture for ${profile}`)
    const budgetOwner = profile === "mason" ? "mason" : "victor"
    const scopedTransactions = budgetTransactionsFor(profile, transactions)
    const scopedBillPays = budgetBillPaysFor(profile, billPays)
    const spend = deriveBudgetSpend(budgetFor(budgetOwner), scopedTransactions, scopedBillPays)
    const budget = canonical.budget!
    assert.deepEqual(spend.categories.map((category) => ({ name: category.name, spent: category.spent.toString(), remaining: category.remaining.toString(), isOverBudget: category.isOverBudget })), budget.categories)
    assert.equal(spend.planned.toString(), budget.planned)
    assert.equal(spend.actual.toString(), budget.actual)
    assert.equal(spend.remaining.toString(), budget.remaining)
    assert.equal(spend.uncategorised.toString(), budget.uncategorised)
    assert.equal(spend.totalSpend.toString(), budget.totalSpend)
    assert.equal(spend.overBudgetCount, budget.overBudgetCount)

    const actualByDay: Record<string, string> = {}
    for (const date of Object.keys(canonical.moneyOutByDay)) {
      actualByDay[date] = deriveMoneyOutToday({ activeProfile: profile, date, transactions: scopedTransactions, billPays: scopedBillPays }).totalCents.toString()
    }
    assert.deepEqual(actualByDay, canonical.moneyOutByDay)
    const monthSum = Object.values(actualByDay).reduce((sum, amount) => sum + BigInt(amount), 0n)
    assert.equal(monthSum.toString(), canonical.moneyOutMonthSum)
    assert.equal(monthSum.toString(), spend.totalSpend.toString())
  }
})

test("shared parity fixture carries deliberate unknown fields", () => {
  assert.equal(fixture.transactions.length, 9)
  assert.equal(fixture.billPays.length, 4)
  assert.equal(fixture.billPays.find((row) => row.id === "b4")?.budgetEffect, undefined)
})

test("padded income categories are excluded from spend", () => {
  assert.equal(isExcludedFromSpend(" income "), true)
})
