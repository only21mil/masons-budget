import assert from "node:assert/strict"
import { readFileSync } from "node:fs"
import test from "node:test"

const fixture = JSON.parse(readFileSync(new URL("../fixtures/over-cap-ledger.json", import.meta.url), "utf8")) as {
  expect: Record<string, Record<string, { rowCount: number; firstId: string | null; lastId: string | null; sumCents?: string; sumSats?: string }>>
  [table: string]: unknown
}

const tableRules: Record<string, { dateKey: string; idKey: string; sumKey?: string; amountKey?: string }> = {
  transactions: { dateKey: "date", idKey: "txId", sumKey: "sumCents", amountKey: "amountCents" },
  income: { dateKey: "date", idKey: "incomeId", sumKey: "sumCents", amountKey: "amountCents" },
  todos: { dateKey: "updatedAtMs", idKey: "todoId" },
  btcBuys: { dateKey: "date", idKey: "buyId", sumKey: "sumSats", amountKey: "sats" },
  btcBillPays: { dateKey: "date", idKey: "billPayId", sumKey: "sumCents", amountKey: "amountUsdCents" },
  btcTransfers: { dateKey: "date", idKey: "transferId", sumKey: "sumSats", amountKey: "sats" },
  btcAccounts: { dateKey: "owner", idKey: "key", sumKey: "sumSats", amountKey: "sats" },
}

test("Contract 6.5 over-cap fixture matches every viewer golden", () => {
  for (const viewer of ["victor", "rachel", "mason", "maddox"]) {
    const owners = viewer === "victor" || viewer === "rachel" ? ["victor", "rachel", "mason", "maddox"] : [viewer]
    for (const [table, rule] of Object.entries(tableRules)) {
      const rows = (fixture[table] as Array<Record<string, string | number>>).filter((row) =>
        table === "todos" ? String(row.owner) === viewer : owners.includes(String(row.owner)),
      )
      const sorted = [...rows].sort((left, right) => {
        const leftKey = left[rule.dateKey]
        const rightKey = right[rule.dateKey]
        const primary = typeof leftKey === "number" && typeof rightKey === "number" ? leftKey - rightKey : String(leftKey).localeCompare(String(rightKey))
        if (table === "btcAccounts") return primary || `${left[rule.idKey]}`.localeCompare(`${right[rule.idKey]}`)
        return -primary || `${right[rule.idKey]}`.localeCompare(`${left[rule.idKey]}`)
      })
      const expected = fixture.expect[viewer]?.[table]
      if (expected === undefined) throw new Error(`missing expected fixture for ${viewer}.${table}`)
      assert.equal(sorted.length, expected.rowCount, `${viewer}.${table}.rowCount`)
      assert.equal(sorted[0]?.[rule.idKey] ?? null, expected.firstId, `${viewer}.${table}.firstId`)
      assert.equal(sorted.at(-1)?.[rule.idKey] ?? null, expected.lastId, `${viewer}.${table}.lastId`)
      if (rule.sumKey && rule.amountKey) {
        assert.equal(sorted.reduce((total, row) => total + BigInt(String(row[rule.amountKey!])), 0n).toString(), expected[rule.sumKey as "sumCents" | "sumSats"], `${viewer}.${table}.${rule.sumKey}`)
      }
    }
  }
})
