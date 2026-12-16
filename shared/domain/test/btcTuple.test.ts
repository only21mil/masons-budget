import test from "node:test"
import assert from "node:assert/strict"
import { readFileSync } from "node:fs"
import { btcTupleConsistent } from "../src/btcTuple.ts"

const cases = JSON.parse(readFileSync(new URL("../fixtures/btc-tuple-cases.json", import.meta.url), "utf8")) as Array<{
  id: string
  sats: string
  priceCents: string
  usdCents: string
  bps: string
  expect: boolean
}>

test("BTC tuple uses integer tolerance and rejects a digit slip", () => {
  assert.equal(btcTupleConsistent(100_000n, 6_000_000n, 6_000n, 200n), true)
  assert.equal(btcTupleConsistent(1_000_000n, 6_000_000n, 6_000n, 200n), false)
})

test("BTC tuple executes every shared fixture case", () => {
  for (const row of cases) {
    assert.equal(
      btcTupleConsistent(BigInt(row.sats), BigInt(row.priceCents), BigInt(row.usdCents), BigInt(row.bps)),
      row.expect,
      row.id,
    )
  }
})
