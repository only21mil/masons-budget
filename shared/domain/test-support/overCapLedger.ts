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
  const tables = { transactions, income, todos, btcBuys, btcBillPays, btcTransfers, btcAccounts }
  const rules = {
    transactions: ["date", "txId", "amountCents", "sumCents"],
    income: ["date", "incomeId", "amountCents", "sumCents"],
    todos: ["updatedAtMs", "todoId", undefined, undefined],
    btcBuys: ["date", "buyId", "sats", "sumSats"],
    btcBillPays: ["date", "billPayId", "amountUsdCents", "sumCents"],
    btcTransfers: ["date", "transferId", "sats", "sumSats"],
    btcAccounts: ["owner", "key", "sats", "sumSats"],
  } as const
  const expect = Object.fromEntries(owners.map((viewer) => {
    const visibleOwners = viewer === "victor" || viewer === "rachel" ? owners : [viewer]
    const byTable = Object.fromEntries(Object.entries(tables).map(([table, rows]) => {
      const [sortKey, idKey, amountKey, sumKey] = rules[table as keyof typeof rules]
      const visible = rows.filter((row) =>
        table === "todos" ? row.owner === viewer : visibleOwners.includes(row.owner),
      )
      const ordered = [...visible].sort((left, right) => {
        const leftValue = left[sortKey as keyof typeof left]
        const rightValue = right[sortKey as keyof typeof right]
        const l = typeof leftValue === "number" && typeof rightValue === "number" ? leftValue : String(leftValue)
        const r = typeof leftValue === "number" && typeof rightValue === "number" ? rightValue : String(rightValue)
        const idL = String(left[idKey as keyof typeof left])
        const idR = String(right[idKey as keyof typeof right])
        const sign = table === "btcAccounts" ? 1 : -1
        const primary = typeof l === "number" && typeof r === "number" ? l - r : l.localeCompare(r)
        return sign * (primary || idL.localeCompare(idR))
      })
      const result: Record<string, unknown> = {
        rowCount: ordered.length,
        firstId: ordered[0]?.[idKey as keyof typeof ordered[number]] ?? null,
        lastId: ordered.at(-1)?.[idKey as keyof typeof ordered[number]] ?? null,
      }
      if (amountKey !== undefined && sumKey !== undefined) {
        result[sumKey] = ordered.reduce((sum, row) => sum + BigInt(String(row[amountKey as keyof typeof row])), 0n).toString()
      }
      return [table, result]
    }))
    return [viewer, byTable]
  }))
  for (const table of Object.keys(tables)) {
    expect[table] = Object.fromEntries(owners.map((viewer) => [viewer, expect[viewer][table]]))
  }
  return { contractVersion: 1, seed: OVER_CAP_SEED, transactions, income, todos, btcBuys, btcBillPays, btcTransfers, btcAccounts, expect }
}

if (process.argv[1]?.endsWith("overCapLedger.ts")) {
  writeFileSync(join(import.meta.dirname, "..", "fixtures", "over-cap-ledger.json"), `${JSON.stringify(generateOverCapLedger())}\n`)
}
