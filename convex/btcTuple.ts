// Convex's function bundler only permits imports inside convex/. Keep this
// deployable mirror beside the functions and pin it to the shared-domain copy
// with convex/btcTupleParity.test.ts. The clients use the shared module.
export const BTC_BUY_TUPLE_TOLERANCE_BPS = 200n;
export const BTC_BILL_PAY_TUPLE_TOLERANCE_BPS = 25n;
export function btcTupleConsistent(sats: bigint, priceCents: bigint, usdCents: bigint, bps: bigint): boolean {
  if (sats <= 0n || priceCents <= 0n || usdCents <= 0n || bps < 0n) return false;
  const implied = sats * priceCents;
  const target = usdCents * 100_000_000n;
  const difference = implied >= target ? implied - target : target - implied;
  return difference <= (target * bps) / 10_000n + 100_000_000n;
}
