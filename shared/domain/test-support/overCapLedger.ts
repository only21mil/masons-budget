import { writeFileSync } from "node:fs"
import { join } from "node:path"

export const OVER_CAP_SEED = 20261215
const owners = ["victor", "rachel", "mason", "maddox"] as const
type Owner = (typeof owners)[number]
const pad = (n: number, width: number) => String(n).padStart(width, "0")
const dateFor = (i: number) => {
  const date = new Date(Date.UTC(2025, 0, 1 + (i % 730)))
  return date.toISOString().slice(0, 10)
}
const amountFor = (i: number) => 100 + ((i * 37) % 9900)

export function generateOverCapLedger() {
  const transactions = owners.flatMap((owner) => {
    const count = owner === "victor" ? 1400 : owner === "mason" ? 700 : owner === "maddox" ? 50 : 0
    return Array.from({ length: count }, (_, i) => ({ txId: `syn-transactions-${owner}-${pad(i, 5)}`, owner, date: dateFor(i), amountCents: String(amountFor(i)), category: "Groceries" }))
  })
  const income = Array.from({ length: 2010 }, (_, i) => ({ incomeId: `syn-income-victor-${pad(i, 5)}`, owner: "victor" as Owner, date: dateFor(i), amountCents: String(amountFor(i)) }))
  const todos = owners.flatMap((owner) => Array.from({ length: owner === "victor" ? 2010 : 3 }, (_, i) => ({ todoId: `syn-todos-${owner}-${pad(i, 5)}`, owner, done: i % 2 === 0, updatedAtMs: i + 1 })))
  const btcBuys = owners.flatMap((owner) => {
    const count = owner === "victor" ? 1050 : owner === "mason" ? 960 : 0
    return Array.from({ length: count }, (_, i) => ({ buyId: `syn-btcBuys-${owner}-${pad(i, 5)}`, owner, date: dateFor(i), sats: String(amountFor(i)) }))
  })
  const btcBillPays = Array.from({ length: 2005 }, (_, i) => ({ billPayId: `syn-btcBillPays-victor-${pad(i, 5)}`, owner: "victor" as Owner, date: dateFor(i), amountUsdCents: String(amountFor(i)) }))
  const btcTransfers = Array.from({ length: 2001 }, (_, i) => ({ transferId: `syn-btcTransfers-victor-${pad(i, 5)}`, owner: "victor" as Owner, date: dateFor(i), sats: String(amountFor(i)) }))
  const btcAccounts = ["victor", "mason"].flatMap((owner) => Array.from({ length: owner === "victor" ? 5 : 2 }, (_, i) => ({ key: `synthetic-${owner}-${i}`, owner, sats: String(amountFor(i)) })))
  return { contractVersion: 1, seed: OVER_CAP_SEED, transactions, income, todos, btcBuys, btcBillPays, btcTransfers, btcAccounts }
}

if (process.argv[1]?.endsWith("overCapLedger.ts")) {
  writeFileSync(join(import.meta.dirname, "..", "fixtures", "over-cap-ledger.json"), `${JSON.stringify(generateOverCapLedger())}\n`)
}
