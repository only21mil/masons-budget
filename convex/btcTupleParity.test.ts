import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import * as convexTuple from "./btcTuple";
import * as domainTuple from "../shared/domain/src/btcTuple";

const cases = JSON.parse(
  readFileSync(new URL("../shared/domain/fixtures/btc-tuple-cases.json", import.meta.url), "utf8"),
) as Array<{ id: string; sats: string; priceCents: string; usdCents: string; bps: string; expect: boolean }>;

describe("BTC tuple rule parity", () => {
  it("keeps the Convex bundler mirror byte-for-byte equivalent in behavior", () => {
    expect(convexTuple.BTC_BUY_TUPLE_TOLERANCE_BPS).toBe(domainTuple.BTC_BUY_TUPLE_TOLERANCE_BPS);
    expect(convexTuple.BTC_BILL_PAY_TUPLE_TOLERANCE_BPS).toBe(domainTuple.BTC_BILL_PAY_TUPLE_TOLERANCE_BPS);
    for (const [sats, price, usd, bps] of [
      [100_000n, 6_000_000n, 6_000n, 200n],
      [1_000_000n, 6_000_000n, 6_000n, 200n],
      [0n, 1n, 1n, 200n],
      [100_000n, 6_000_000n, 6_000n, 25n],
    ] as const) {
      expect(convexTuple.btcTupleConsistent(sats, price, usd, bps)).toBe(
        domainTuple.btcTupleConsistent(sats, price, usd, bps),
      );
    }
  });

  it("executes every shared BTC tuple fixture in both implementations", () => {
    for (const row of cases) {
      const args: [bigint, bigint, bigint, bigint] = [BigInt(row.sats), BigInt(row.priceCents), BigInt(row.usdCents), BigInt(row.bps)];
      expect(convexTuple.btcTupleConsistent(...args), row.id).toBe(row.expect);
      expect(domainTuple.btcTupleConsistent(...args), row.id).toBe(row.expect);
    }
  });
});
