import Foundation

/// Integer-only port of the shared BTC tuple contract. Price and dollar values
/// are cents, sats are whole units. The one-cent floor is part of the wire rule.
enum BTCTupleContract {
    static let buyToleranceBPS: Int64 = 200
    static let billPayToleranceBPS: Int64 = 25
    static let centsPerBTC: Int64 = 100_000_000

    static func isConsistent(sats: Int64, priceCents: Int64, usdCents: Int64, toleranceBPS: Int64) -> Bool {
        guard sats > 0, priceCents > 0, usdCents > 0, toleranceBPS >= 0 else { return false }
        let lhs = WideInt128.multiplied(sats, priceCents)
        let rhs = WideInt128.multiplied(usdCents, centsPerBTC)
        let difference = lhs >= rhs ? lhs - rhs : rhs - lhs
        let tolerance = WideInt128.multiplied(rhs, toleranceBPS) / 10_000 + WideInt128(centsPerBTC)
        return difference <= tolerance
    }

    static func exactBuy(sats: Int64, priceCents: Int64, usdCents: Int64) -> Bool {
        isConsistent(sats: sats, priceCents: priceCents, usdCents: usdCents, toleranceBPS: buyToleranceBPS)
    }

    static func exactBillPay(sats: Int64, priceCents: Int64, amountCents: Int64, feeCents: Int64) -> Bool {
        let (total, overflow) = amountCents.addingReportingOverflow(feeCents)
        guard !overflow else { return false }
        return isConsistent(sats: sats, priceCents: priceCents, usdCents: total, toleranceBPS: billPayToleranceBPS)
    }
}

/// Small signed 128-bit facade using `Decimal` only for overflow-safe integer
/// comparisons. Values in this contract are far below Decimal's exact 38-digit
/// integer range, and no floating-point conversion is involved.
private struct WideInt128: Comparable {
    private let value: Decimal

    init(_ value: Int64) { self.value = Decimal(value) }
    private init(_ value: Decimal) { self.value = value }

    static func multiplied(_ lhs: Int64, _ rhs: Int64) -> WideInt128 {
        WideInt128(Decimal(lhs) * Decimal(rhs))
    }

    static func multiplied(_ lhs: WideInt128, _ rhs: Int64) -> WideInt128 {
        WideInt128(lhs.value * Decimal(rhs))
    }

    static func +(lhs: WideInt128, rhs: WideInt128) -> WideInt128 { WideInt128(lhs.value + rhs.value) }
    static func -(lhs: WideInt128, rhs: WideInt128) -> WideInt128 { WideInt128(lhs.value - rhs.value) }
    static func /(lhs: WideInt128, rhs: Int64) -> WideInt128 { WideInt128(lhs.value / Decimal(rhs)) }
    static func < (lhs: WideInt128, rhs: WideInt128) -> Bool { lhs.value < rhs.value }
}
