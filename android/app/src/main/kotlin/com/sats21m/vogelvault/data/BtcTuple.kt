package com.sats21m.vogelvault.data

/** Shared integer-only M6 tuple tolerance used by buy and bill-pay writes. */
const val BTC_BUY_TUPLE_TOLERANCE_BPS: Long = 200L
const val BTC_BILL_PAY_TUPLE_TOLERANCE_BPS: Long = 25L

fun btcTupleConsistent(
    sats: Long,
    priceCents: Long,
    usdCents: Long,
    toleranceBps: Long,
): Boolean {
    if (sats <= 0L || priceCents <= 0L || usdCents <= 0L || toleranceBps < 0L) return false
    return try {
        val implied = Math.multiplyExact(sats, priceCents)
        val target = Math.multiplyExact(usdCents, 100_000_000L)
        val difference = kotlin.math.abs(Math.subtractExact(implied, target))
        val allowance = Math.addExact(target / 10_000L * toleranceBps, 100_000_000L)
        difference <= allowance
    } catch (_: ArithmeticException) {
        false
    }
}
