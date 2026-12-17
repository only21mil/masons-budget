import type { Cents } from "./money.ts"

export function categoryIdentity(name: string): string {
  return name.trim().toLocaleLowerCase("en-US")
}

export function isExcludedFromSpend(category: string): boolean {
  const id = categoryIdentity(category)
  return id === "income" || id === "credit card payment"
}

export function spendContribution(item:
  | { readonly kind: "transaction"; readonly category: string; readonly amountCents: Cents }
  | { readonly kind: "btc_bill_pay"; readonly budgetEffect?: "budget_category" | "credit_card_payment" | undefined; readonly amountUsd: Cents; readonly feeUsd: Cents }
  | { readonly kind: "btc_buy" }
): Cents | null {
  if (item.kind === "btc_buy") return null
  if (item.kind === "transaction") return isExcludedFromSpend(item.category) ? null : item.amountCents
  return item.budgetEffect === "budget_category" ? item.amountUsd + item.feeUsd : null
}
