import Foundation

/// Integer-only budget and money-out rules shared by the Apple projections
/// and their fixture tests. Categories use the same trimmed, case-insensitive
/// identity as the shared domain package.
enum BudgetSpendContract {
    struct TransactionInput: Sendable {
        let category: String
        let amountCents: Int64
    }

    struct BillPayInput: Sendable {
        let category: String
        let budgetEffect: BTCBillPayBudgetEffect?
        let amountUsdCents: Int64
        let feeUsdCents: Int64
    }

    static func categoryIdentity(_ category: String) -> String {
        category.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    static func isExcluded(_ category: String) -> Bool {
        let identity = categoryIdentity(category)
        return identity == "income" || identity == "credit card payment"
    }

    static func spendContribution(_ item: TransactionInput) -> Int64? {
        isExcluded(item.category) ? nil : item.amountCents
    }

    static func spendContribution(_ item: BillPayInput) -> Int64? {
        guard item.budgetEffect == .budgetCategory else { return nil }
        let (value, overflow) = item.amountUsdCents.addingReportingOverflow(item.feeUsdCents)
        return overflow ? nil : value
    }

    static func totalSpend(
        categories: [String],
        transactions: [TransactionInput],
        billPays: [BillPayInput],
    ) -> Int64 {
        var byCategory: [String: Int64] = [:]
        for transaction in transactions {
            guard let contribution = spendContribution(transaction) else { continue }
            let key = categoryIdentity(transaction.category)
            byCategory[key, default: 0] += contribution
        }
        for billPay in billPays {
            guard let contribution = spendContribution(billPay) else { continue }
            let key = categoryIdentity(billPay.category)
            byCategory[key, default: 0] += contribution
        }
        var total: Int64 = 0
        for category in categories {
            let key = categoryIdentity(category)
            total += byCategory.removeValue(forKey: key) ?? 0
        }
        total += byCategory.values.reduce(0, +)
        return total
    }
}
