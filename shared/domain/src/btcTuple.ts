export const BTC_BUY_TUPLE_TOLERANCE_BPS = 200n
export const BTC_BILL_PAY_TUPLE_TOLERANCE_BPS = 25n

/** Integer-only tuple check. price is cents per BTC and sats is satoshis. */
export function btcTupleConsistent(
  sats: bigint,
  priceCents: bigint,
  usdCents: bigint,
  bps: bigint,
): boolean {
  if (sats <= 0n || priceCents <= 0n || usdCents <= 0n || bps < 0n) return false
  const impliedNumerator = sats * priceCents
  const actualNumerator = usdCents * 100_000_000n
  const difference = impliedNumerator > actualNumerator
    ? impliedNumerator - actualNumerator
    : actualNumerator - impliedNumerator
  return difference <= (actualNumerator * bps) / 10_000n + 100_000_000n
}
