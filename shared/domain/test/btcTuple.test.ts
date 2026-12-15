import test from "node:test"
import assert from "node:assert/strict"
import { btcTupleConsistent } from "../src/btcTuple.ts"

test("BTC tuple uses integer tolerance and rejects a digit slip", () => {
  assert.equal(btcTupleConsistent(100_000n, 6_000_000n, 6_000n, 200n), true)
  assert.equal(btcTupleConsistent(1_000_000n, 6_000_000n, 6_000n, 200n), false)
})
