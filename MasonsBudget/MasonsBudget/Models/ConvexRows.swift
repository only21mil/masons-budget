import Foundation
import Observation

/// Explicit visibility choice for Bitcoin reads. Keeping this out of a Bool
/// prevents a call site from accidentally widening adult net worth to children.
enum ConvexRowScope: String, Sendable {
    case visible
    case netWorth
}

/// Closed public row-query catalogue. Arbitrary paths and arguments cannot cross
/// the client boundary, and every Bitcoin case requires an explicit scope.
enum ConvexRowQuery: Sendable {
    case transactions(viewer: FamilyMember)
    case income(viewer: FamilyMember, month: String?)
    case todos(viewer: FamilyMember)
    case btcBuys(viewer: FamilyMember, scope: ConvexRowScope)
    case btcBillPays(viewer: FamilyMember, scope: ConvexRowScope)
    case btcAccounts(viewer: FamilyMember, scope: ConvexRowScope)
    case btcBalanceDocuments(viewer: FamilyMember, scope: ConvexRowScope)
    case budget(viewer: FamilyMember)
    case btcSnapshotMetadata(viewer: FamilyMember, scope: ConvexRowScope)
    case finance(viewer: FamilyMember)
    case marketQuotes
    case ownerRevisions(viewer: FamilyMember)

    var path: String {
        switch self {
        case .transactions: "tables:listTransactions"
        case .income: "tables:listIncome"
        case .todos: "tables:listTodos"
        case .btcBuys: "tables:listBtcBuys"
        case .btcBillPays: "tables:listBtcBillPays"
        case .btcAccounts: "tables:listBtcAccounts"
        case .btcBalanceDocuments: "tables:listBtcBalanceDocuments"
        case .budget: "tables:getBudgetDocument"
        case .btcSnapshotMetadata: "tables:getBtcSnapshotMetadata"
        case .finance: "tables:getFinanceDocument"
        case .marketQuotes: "marketQuotes:getSnapshot"
        case .ownerRevisions: "tables:getOwnerRevisions"
        }
    }

    var arguments: [String: Any] {
        switch self {
        case let .transactions(viewer), let .todos(viewer):
            ["viewer": viewer.rawValue]
        case let .income(viewer, month):
            if let month {
                ["viewer": viewer.rawValue, "month": month]
            } else {
                ["viewer": viewer.rawValue]
            }
        case let .btcBuys(viewer, scope),
             let .btcBillPays(viewer, scope),
             let .btcAccounts(viewer, scope),
             let .btcBalanceDocuments(viewer, scope),
             let .btcSnapshotMetadata(viewer, scope):
            ["viewer": viewer.rawValue, "scope": scope.rawValue]
        case let .budget(viewer):
            ["viewer": viewer.rawValue, "scope": ConvexRowScope.netWorth.rawValue]
        case let .finance(viewer):
            ["viewer": viewer.rawValue, "scope": ConvexRowScope.visible.rawValue]
        case let .ownerRevisions(viewer):
            ["viewer": viewer.rawValue]
        case .marketQuotes:
            [:]
        }
    }

}

/// The common wire envelope returned by each cursor-paged row query.
/// `domainRevision` is read in the same Convex snapshot as the page and is
/// therefore a fence for assembling a complete local generation.
struct ConvexPagedRows<Row: Decodable>: Decodable {
    let contractVersion: Int
    let owner: FamilyMember
    let rows: [Row]
    let nextCursor: String?
    let isDone: Bool
    let domainRevision: Double
}

/// Closed catalogue for the seven capped list queries. Cursor values are
/// opaque Convex continuations and are never interpreted by the client.
enum ConvexRowPageQuery: Sendable {
    case transactions(viewer: FamilyMember, owner: FamilyMember, cursor: String?, pageSize: Int)
    case income(viewer: FamilyMember, owner: FamilyMember, cursor: String?, pageSize: Int)
    case todos(viewer: FamilyMember, owner: FamilyMember, done: Bool, cursor: String?, pageSize: Int)
    case btcBuys(viewer: FamilyMember, owner: FamilyMember, scope: ConvexRowScope, cursor: String?, pageSize: Int)
    case btcBillPays(viewer: FamilyMember, owner: FamilyMember, scope: ConvexRowScope, cursor: String?, pageSize: Int)
    case btcTransfers(viewer: FamilyMember, owner: FamilyMember, scope: ConvexRowScope, cursor: String?, pageSize: Int)
    case btcAccounts(viewer: FamilyMember, owner: FamilyMember, scope: ConvexRowScope, cursor: String?, pageSize: Int)

    var owner: FamilyMember {
        switch self {
        case let .transactions(_, owner, _, _), let .income(_, owner, _, _),
             let .todos(_, owner, _, _, _), let .btcBuys(_, owner, _, _, _),
             let .btcBillPays(_, owner, _, _, _), let .btcTransfers(_, owner, _, _, _),
             let .btcAccounts(_, owner, _, _, _):
            owner
        }
    }

    var path: String {
        switch self {
        case .transactions: "tables:listTransactionsPage"
        case .income: "tables:listIncomePage"
        case .todos: "tables:listTodosPage"
        case .btcBuys: "tables:listBtcBuysPage"
        case .btcBillPays: "tables:listBtcBillPaysPage"
        case .btcTransfers: "tables:listBtcTransfersPage"
        case .btcAccounts: "tables:listBtcAccountsPage"
        }
    }

    var arguments: [String: Any] {
        func base(viewer: FamilyMember, owner: FamilyMember, cursor: String?, pageSize: Int) -> [String: Any] {
            ["viewer": viewer.rawValue, "owner": owner.rawValue, "cursor": cursor ?? NSNull(), "pageSize": pageSize]
        }
        switch self {
        case let .transactions(viewer, owner, cursor, pageSize),
             let .income(viewer, owner, cursor, pageSize):
            return base(viewer: viewer, owner: owner, cursor: cursor, pageSize: pageSize)
        case let .todos(viewer, owner, done, cursor, pageSize):
            var result = base(viewer: viewer, owner: owner, cursor: cursor, pageSize: pageSize)
            result["done"] = done
            return result
        case let .btcBuys(viewer, owner, scope, cursor, pageSize),
             let .btcBillPays(viewer, owner, scope, cursor, pageSize),
             let .btcTransfers(viewer, owner, scope, cursor, pageSize),
             let .btcAccounts(viewer, owner, scope, cursor, pageSize):
            var result = base(viewer: viewer, owner: owner, cursor: cursor, pageSize: pageSize)
            result["scope"] = scope.rawValue
            return result
        }
    }

    func withCursor(_ cursor: String?) -> Self {
        switch self {
        case let .transactions(viewer, owner, _, pageSize): .transactions(viewer: viewer, owner: owner, cursor: cursor, pageSize: pageSize)
        case let .income(viewer, owner, _, pageSize): .income(viewer: viewer, owner: owner, cursor: cursor, pageSize: pageSize)
        case let .todos(viewer, owner, done, _, pageSize): .todos(viewer: viewer, owner: owner, done: done, cursor: cursor, pageSize: pageSize)
        case let .btcBuys(viewer, owner, scope, _, pageSize): .btcBuys(viewer: viewer, owner: owner, scope: scope, cursor: cursor, pageSize: pageSize)
        case let .btcBillPays(viewer, owner, scope, _, pageSize): .btcBillPays(viewer: viewer, owner: owner, scope: scope, cursor: cursor, pageSize: pageSize)
        case let .btcTransfers(viewer, owner, scope, _, pageSize): .btcTransfers(viewer: viewer, owner: owner, scope: scope, cursor: cursor, pageSize: pageSize)
        case let .btcAccounts(viewer, owner, scope, _, pageSize): .btcAccounts(viewer: viewer, owner: owner, scope: scope, cursor: cursor, pageSize: pageSize)
        }
    }
}

enum ConvexRowDecodeError: LocalizedError, Equatable {
    case invalidShares
    case incompleteSnapshot
    case inconsistentMonth
    case invalidPriority
    case ambiguousDocument
    case missingDocument
    case ownerOutOfScope
    case pagedRevisionChanged
    case pagedPageLimitExceeded
    case malformedPagedResponse

    var errorDescription: String? {
        switch self {
        case .invalidShares:
            "A holding quantity does not match the decimal shares contract."
        case .incompleteSnapshot:
            "A bounded row response cannot replace the local snapshot."
        case .inconsistentMonth:
            "A row month does not match its date."
        case .invalidPriority:
            "A todo priority does not fit Swift Int."
        case .ambiguousDocument:
            "A required financial source returned more than one document."
        case .missingDocument:
            "The requested row document does not exist."
        case .ownerOutOfScope:
            "A row owner is outside the requested viewer and visibility scope."
        case .pagedRevisionChanged:
            "The ledger changed while a paged snapshot was being read."
        case .pagedPageLimitExceeded:
            "The paged ledger response exceeded the safety limit."
        case .malformedPagedResponse:
            "A paged ledger response was incomplete or malformed."
        }
    }
}

struct ConvexRowEnvelope<Row: Decodable>: Decodable {
    let rows: [Row]
    let complete: Bool

    func completeRows() throws -> [Row] {
        guard complete else { throw ConvexRowDecodeError.incompleteSnapshot }
        return rows
    }
}

struct ConvexTransactionRow: Decodable {
    let txId: String
    let owner: FamilyMember
    let date: String
    let month: String
    let merchant: String
    let amountCents: Int64
    let category: String
    let card: String?
    let note: String?
    let amountSats: Int64?
    let bitcoinAccountKey: String?
    let updatedAtMs: Double

    func legacyDTO() throws -> LegacyTransactionDTO {
        try validateDateMonth(date: date, month: month)
        return LegacyTransactionDTO(
            id: txId,
            date: date,
            merchant: merchant,
            amount: decimalMinorUnits(amountCents, scale: 2),
            category: category,
            card: card,
            note: note,
            owner: owner,
            amountSats: amountSats,
            // The server stores sats only on Income the user entered in BTC, so
            // their presence on a row coming back is the origin marker. Without
            // deriving it here, editing a synced Bitcoin income would re-push it
            // with no sats and quietly turn it into an ordinary dollar income.
            enteredInBitcoin: amountSats != nil,
            bitcoinAccountKey: bitcoinAccountKey,
            updatedAtMs: updatedAtMs,
        )
    }
}

struct ConvexTodoRow: Decodable {
    let todoId: String
    let owner: FamilyMember
    let title: String
    let done: Bool
    let flagged: Bool
    let lane: String?
    let project: String?
    let area: String?
    let due: String?
    let notes: String?
    let priority: Int64?
    let createdAt: String?
    let updatedAt: String?
    let completedAt: String?
    let updatedAtMs: Double

    func legacyDTO() throws -> LegacyTodoDTO {
        let decodedPriority: Int?
        if let priority {
            guard let exact = Int(exactly: priority) else {
                throw ConvexRowDecodeError.invalidPriority
            }
            decodedPriority = exact
        } else {
            decodedPriority = nil
        }
        return LegacyTodoDTO(
            rowId: todoId,
            title: title,
            project: project,
            lane: lane,
            area: area,
            due: due,
            notes: notes,
            priority: decodedPriority,
            flagged: flagged,
            done: done,
            owner: owner,
            createdAt: createdAt,
            updatedAt: updatedAt,
            completedAt: completedAt,
            updatedAtMs: updatedAtMs,
        )
    }
}

struct ConvexBTCBuyRow: Decodable {
    let buyId: String
    let owner: FamilyMember
    let date: String
    let month: String
    let source: String
    let accountKey: String?
    let sats: Int64
    let priceUsdCents: Int64
    let usdCents: Int64
    let feeUsdCents: Int64?
    let note: String?
    let status: String?
    let costBasisStatus: String?
    let loggedBy: String?
    let archimedesRequestId: String?
    let updatedAtMs: Double?

    func legacyDTO() throws -> LegacyBTCBuyDTO {
        try validateDateMonth(date: date, month: month)
        return LegacyBTCBuyDTO(
            id: buyId,
            date: date,
            source: source,
            accountKey: accountKey,
            amountSats: sats,
            amountBtc: decimalMinorUnits(sats, scale: 8),
            priceUsd: decimalMinorUnits(priceUsdCents, scale: 2),
            usd: decimalMinorUnits(usdCents, scale: 2),
            note: note,
            status: status,
            costBasisStatus: costBasisStatus,
            loggedBy: loggedBy,
            archimedesRequestId: archimedesRequestId,
            owner: owner.rawValue,
            feeUsd: feeUsdCents.map { decimalMinorUnits($0, scale: 2) },
            updatedAtMs: updatedAtMs,
        )
    }
}

struct ConvexBTCBillPayRow: Decodable {
    let billPayId: String
    let owner: FamilyMember
    let date: String
    let month: String
    let merchant: String
    let category: String
    let amountUsdCents: Int64
    let btcSpentSats: Int64
    let btcPriceCents: Int64
    let platform: String?
    let note: String?
    let feeUsdCents: Int64?
    let budgetEffect: BTCBillPayBudgetEffect?
    let reference: String?
    let updatedAtMs: Double?

    func legacyDTO() throws -> LegacyBTCBillPayDTO {
        try validateDateMonth(date: date, month: month)
        if budgetEffect == .creditCardPayment,
           category != BTCBillPayBudgetEffect.creditCardPaymentCategory
        {
            throw BTCBillPayContractError.inconsistentCreditCardPaymentCategory(category)
        }
        return LegacyBTCBillPayDTO(
            id: billPayId,
            date: date,
            merchant: merchant,
            category: category,
            amountUsd: decimalMinorUnits(amountUsdCents, scale: 2),
            btcSpent: decimalMinorUnits(btcSpentSats, scale: 8),
            btcPrice: decimalMinorUnits(btcPriceCents, scale: 2),
            platform: platform,
            note: note,
            feeUsd: feeUsdCents.map { decimalMinorUnits($0, scale: 2) },
            reference: reference,
            owner: owner.rawValue,
            budgetEffect: budgetEffect,
            updatedAtMs: updatedAtMs,
        )
    }
}

struct ConvexBTCTransferRow: Decodable {
    let transferId: String
    let owner: FamilyMember
    let date: String
    let month: String
    let fromAccountKey: String
    let toAccountKey: String
    let sats: Int64
    let feeSats: Int64?
    let note: String?
    let updatedAtMs: Double?
}

struct ConvexBTCAccountRow: Decodable {
    let key: String
    let owner: FamilyMember
    let label: String
    let custody: BTCCustody
    let sats: Int64
    let fiatCents: Int64?
    let asOf: String
    let schemaVersion: Int64
}

struct ConvexBTCBalanceDocumentRow: Decodable, Sendable {
    struct Account: Decodable, Sendable {
        let key: String
        let label: String
        let custody: BTCCustody
        let sats: Int64
        let fiatCents: Int64?
    }

    struct Totals: Decodable, Sendable {
        let sats: Int64
        let fiatCents: Int64?
        let exchangeSats: Int64
        let selfCustodySats: Int64
    }

    let owner: FamilyMember
    let schemaVersion: Int64
    let asOf: String
    let accounts: [Account]
    let totals: Totals
    let source: String?
    let basis: String?
    let confidence: String?
}

struct ConvexBTCSnapshotMetadataRow: Decodable {
    let owner: FamilyMember
    let schemaVersion: Int64
    let asOf: String
    let source: String?
    let basis: String?
    let confidence: String?
}

struct ConvexBudgetDocumentEnvelope: Decodable {
    let document: ConvexBudgetDocumentRow?
    let complete: Bool

    func completeDocument() throws -> ConvexBudgetDocumentRow {
        guard complete else { throw ConvexRowDecodeError.incompleteSnapshot }
        guard let document else { throw ConvexRowDecodeError.missingDocument }
        return document
    }
}

struct ConvexBudgetDocumentRow: Decodable {
    struct Category: Decodable {
        let name: String
        let icon: String?
        let budgetCents: Int64
    }

    struct Paycheck: Decodable {
        let date: String
        let platform: String?
        let source: String?
        let amountCents: Int64
        let netCents: Int64
        let note: String?
    }

    struct Income: Decodable {
        let weeklyGrossCents: Int64
        let weeklyStrikeCents: Int64
        let weeklyRiverCents: Int64
        let payFrequency: String?
        let monthlyGrossCents: Int64
        let mtdIncomeCents: Int64
        let ytdIncomeCents: Int64
        let paychecks: [Paycheck]
    }

    struct MonthlyHistory: Decodable {
        let month: String
        let incomeCents: Int64
        let expensesCents: Int64
        let savingsBps: Int64
    }

    let owner: FamilyMember
    let month: String
    let coinbaseOneBalanceCents: Int64
    let categories: [Category]
    let effectiveApr: String?
    let strategyNote: String?
    let income: Income?
    let mtdIncomeCents: Int64
    let ytdIncomeCents: Int64
    let monthlyHistory: [MonthlyHistory]
    let updatedAtMs: Double?

    func planCarryEligibility(viewer: FamilyMember, currentMonth: String, selectedMonth: String?) -> BudgetPlanCarryEligibility {
        BudgetPlanCarry.eligibility(
            activeProfile: viewer,
            currentMonth: currentMonth,
            selectedMonth: selectedMonth,
            budgetOwner: owner,
            budgetMonth: BudgetPlanCarry.canonicalStoredMonth(month) ?? month,
            budgetUpdatedAtMs: updatedAtMs,
            baseUpdatedAtMs: updatedAtMs ?? 0,
        )
    }

    var plannedCategoryTotal: Decimal {
        categories.reduce(Decimal(0)) { $0 + decimalMinorUnits($1.budgetCents, scale: 2) }
    }

    func categoryDeletionIntent(
        viewer: FamilyMember,
        trustedCurrentMonth: String,
        categoryName: String,
        source: String? = nil,
    ) throws -> BudgetCategoryDeletionIntent {
        guard let resolvedSource = source ?? BudgetCategoryDeletionIntent.canonicalSource(for: viewer) else {
            throw BudgetCategoryDeletionEligibilityError.unsupportedChildBudget(viewer)
        }
        guard let updatedAtMs else {
            throw BudgetCategoryDeletionEligibilityError.missingRevision
        }
        guard updatedAtMs > 0,
              updatedAtMs <= Double(BudgetCategoryDeletionIntent.maximumExactJSONRevision),
              let exactRevision = Int64(exactly: updatedAtMs)
        else {
            throw BudgetCategoryDeletionEligibilityError.invalidRevisionNumber(updatedAtMs)
        }
        // The local name may carry the owner prefix used for SwiftData name
        // uniqueness; the server document stores bare names, so fold-match the
        // stripped name and carry it on the intent verbatim.
        let bareCategoryName = LedgerMapper.wireBudgetCategoryName(
            from: categoryName,
            owner: viewer.ledgerOwner,
        )
        return try BudgetCategoryDeletionIntent.make(
            viewer: viewer,
            currentMonth: trustedCurrentMonth,
            budgetMonth: month,
            budgetOwner: owner,
            budgetSource: resolvedSource,
            existingCategoryNames: categories.map(\.name),
            categoryName: bareCategoryName,
            budgetUpdatedAtMs: exactRevision,
            baseUpdatedAtMs: exactRevision,
        )
    }

    func adultBudgetDTO() -> LegacyBudgetDTO {
        LegacyBudgetDTO(
            month: month,
            coinbaseOneBalance: decimalMinorUnits(coinbaseOneBalanceCents, scale: 2),
            categories: categories.map {
                LegacyBudgetCategoryDTO(
                    name: $0.name,
                    icon: $0.icon,
                    budget: decimalMinorUnits($0.budgetCents, scale: 2),
                    spent: nil,
                )
            },
            strategy: LegacyBudgetStrategyDTO(
                effectiveApr: effectiveApr.flatMap {
                    Decimal(string: $0, locale: Locale(identifier: "en_US_POSIX"))
                },
                strategyNote: strategyNote,
            ),
            income: income?.legacyDTO(),
            mtdIncome: decimalMinorUnits(mtdIncomeCents, scale: 2),
            ytdIncome: decimalMinorUnits(ytdIncomeCents, scale: 2),
            monthlyHistory: monthlyHistory.map {
                LegacyMonthlyHistoryEntryDTO(
                    month: $0.month,
                    income: decimalMinorUnits($0.incomeCents, scale: 2),
                    expenses: decimalMinorUnits($0.expensesCents, scale: 2),
                    savingsPct: decimalMinorUnits($0.savingsBps, scale: 2),
                )
            },
        )
    }

    func childBudgetDTO() -> LegacyMasonBudgetDTO {
        LegacyMasonBudgetDTO(
            month: month,
            owner: owner.rawValue,
            categories: categories.map {
                LegacyBudgetCategoryDTO(
                    name: $0.name,
                    icon: $0.icon,
                    budget: decimalMinorUnits($0.budgetCents, scale: 2),
                    spent: nil,
                )
            },
            allowance: nil,
            income: income?.legacyDTO(),
        )
    }
}

private extension ConvexBudgetDocumentRow.Income {
    func legacyDTO() -> LegacyBudgetIncomeDTO {
        LegacyBudgetIncomeDTO(
            weeklyGross: decimalMinorUnits(weeklyGrossCents, scale: 2),
            weeklyStrike: decimalMinorUnits(weeklyStrikeCents, scale: 2),
            weeklyRiver: decimalMinorUnits(weeklyRiverCents, scale: 2),
            payFrequency: payFrequency,
            monthlyGross: decimalMinorUnits(monthlyGrossCents, scale: 2),
            mtdIncome: decimalMinorUnits(mtdIncomeCents, scale: 2),
            ytdIncome: decimalMinorUnits(ytdIncomeCents, scale: 2),
            paychecks: paychecks.map {
                LegacyPaycheckDTO(
                    date: $0.date,
                    platform: $0.platform,
                    source: $0.source,
                    amount: decimalMinorUnits($0.amountCents, scale: 2),
                    net: decimalMinorUnits($0.netCents, scale: 2),
                    note: $0.note,
                )
            },
        )
    }
}

/// Exact integer-minor-unit conversion. No money value passes through Double.
func decimalMinorUnits(_ value: Int64, scale: Int16) -> Decimal {
    var result = Decimal(value)
    var divisor = Decimal(1)
    for _ in 0 ..< Int(scale) {
        divisor *= 10
    }
    result /= divisor
    return result
}

private func validateDateMonth(date: String, month: String) throws {
    guard date.count >= 7, String(date.prefix(7)) == month else {
        throw ConvexRowDecodeError.inconsistentMonth
    }
}

/// Reads a single owner's pages into one complete snapshot. A write that
/// lands between pages changes the revision fence and causes a bounded restart
/// so callers never persist a mixed-generation ledger.
struct ConvexPagedRowReader: Sendable {
    let client: ConvexClient
    let pageSize: Int
    let maxPages: Int
    let maxAttempts: Int

    init(client: ConvexClient, pageSize: Int = 250, maxPages: Int = 200, maxAttempts: Int = 3) {
        self.client = client
        self.pageSize = pageSize
        self.maxPages = maxPages
        self.maxAttempts = maxAttempts
    }

    func read<Row: Decodable>(
        _ firstQuery: ConvexRowPageQuery,
        as type: Row.Type,
        by areInOrder: ((Row, Row) -> Bool)? = nil,
    ) async throws -> [Row] {
        guard (1 ... 500).contains(pageSize) else { throw ConvexRowDecodeError.malformedPagedResponse }
        return try await collect(
            makePage: { cursor in
                try await client.fetchRows(firstQuery.withCursor(cursor), as: ConvexPagedRows<Row>.self)
            },
            as: type,
            by: areInOrder,
            expectedOwner: firstQuery.owner,
        )
    }

    func readTodoPartitions(
        viewer: FamilyMember,
        pageSize: Int = 250,
    ) async throws -> [ConvexTodoRow] {
        guard (1 ... 500).contains(pageSize) else { throw ConvexRowDecodeError.malformedPagedResponse }
        for _ in 0 ..< maxAttempts {
            var fence: Double?
            var result: [ConvexTodoRow] = []
            var restart = false
            for done in [false, true] {
                var cursor: String?
                var pages = 0
                repeat {
                    let page = try await client.fetchRows(
                        .todos(viewer: viewer, owner: viewer, done: done, cursor: cursor, pageSize: pageSize),
                        as: ConvexPagedRows<ConvexTodoRow>.self,
                    )
                    guard page.contractVersion == 1, page.owner == viewer else {
                        throw ConvexRowDecodeError.ownerOutOfScope
                    }
                    if let fence {
                        guard page.domainRevision == fence else { restart = true; break }
                    } else {
                        fence = page.domainRevision
                    }
                    pages += 1
                    guard pages <= maxPages else { throw ConvexRowDecodeError.pagedPageLimitExceeded }
                    result.append(contentsOf: page.rows)
                    cursor = page.nextCursor
                    if page.isDone { break }
                    guard cursor != nil else { throw ConvexRowDecodeError.malformedPagedResponse }
                } while true
                if restart { break }
            }
            if restart { continue }
            return result
        }
        throw ConvexRowDecodeError.pagedRevisionChanged
    }

    /// Transport-independent assembly seam. Tests can feed synthetic pages,
    /// including a revision change and a 200-page ceiling, without a backend.
    func collect<Row: Decodable>(
        makePage: @escaping (String?) async throws -> ConvexPagedRows<Row>,
        as _: Row.Type,
        by areInOrder: ((Row, Row) -> Bool)? = nil,
        expectedOwner: FamilyMember? = nil,
    ) async throws -> [Row] {
        for _ in 0 ..< maxAttempts {
            var cursor: String?
            var fence: Double?
            var pages = 0
            var rows: [Row] = []
            var restart = false
            repeat {
                let page = try await makePage(cursor)
                guard page.contractVersion == 1 else { throw ConvexRowDecodeError.malformedPagedResponse }
                if let expectedOwner, page.owner != expectedOwner {
                    throw ConvexRowDecodeError.ownerOutOfScope
                }
                if let fence {
                    guard page.domainRevision == fence else {
                        restart = true
                        break
                    }
                } else {
                    fence = page.domainRevision
                }
                pages += 1
                guard pages <= maxPages else { throw ConvexRowDecodeError.pagedPageLimitExceeded }
                rows.append(contentsOf: page.rows)
                cursor = page.nextCursor
                if page.isDone { break }
                guard cursor != nil else { throw ConvexRowDecodeError.malformedPagedResponse }
            } while true
            if restart { continue }
            if let areInOrder {
                rows.sort(by: areInOrder)
            }
            return rows
        }
        throw ConvexRowDecodeError.pagedRevisionChanged
    }
}

struct ConvexOwnerRevisions: Decodable, Equatable, Sendable {
    struct Owner: Decodable, Equatable, Sendable {
        let owner: FamilyMember
        let revision: Double
        let domains: [String: Double]
        let updatedAtMs: Double
    }

    let contractVersion: Int
    let viewer: FamilyMember
    let owners: [Owner]
}

struct ConvexRowReader: Sendable {
    let client: ConvexClient
    let usePagedReads: Bool

    init(client: ConvexClient, usePagedReads: Bool = true) {
        self.client = client
        self.usePagedReads = usePagedReads
    }

    private var pager: ConvexPagedRowReader { ConvexPagedRowReader(client: client) }

    private func owners(for viewer: FamilyMember, scope: ConvexRowScope) -> [FamilyMember] {
        FamilyMember.allCases.filter {
            switch scope {
            case .visible: viewer.canSee(dataOwnedBy: $0)
            case .netWorth: viewer.sharesNetWorth(with: $0)
            }
        }.sorted { $0.rawValue < $1.rawValue }
    }

    static func naturalCompare(_ lhs: String, _ rhs: String) -> Int {
        // Scan alternating digit and non-digit chunks, matching the Linux
        // comparator without converting IDs to a fixed-width number.
        func parts(_ value: String) -> [String] {
            guard !value.isEmpty else { return [] }
            var result: [String] = []
            var current = ""
            var numeric: Bool?
            for character in value {
                let isNumeric = character.isNumber
                if let numeric, numeric != isNumeric {
                    result.append(current)
                    current = ""
                }
                numeric = isNumeric
                current.append(character)
            }
            if !current.isEmpty { result.append(current) }
            return result
        }
        let left = parts(lhs)
        let right = parts(rhs)
        for index in 0 ..< max(left.count, right.count) {
            guard index < left.count else { return -1 }
            guard index < right.count else { return 1 }
            let a = left[index]
            let b = right[index]
            if a.allSatisfy(\.isNumber), b.allSatisfy(\.isNumber) {
                let normalizedA = String(a.drop { $0 == "0" }).isEmpty ? "0" : String(a.drop { $0 == "0" })
                let normalizedB = String(b.drop { $0 == "0" }).isEmpty ? "0" : String(b.drop { $0 == "0" })
                if normalizedA.count != normalizedB.count { return normalizedA.count < normalizedB.count ? -1 : 1 }
                if normalizedA != normalizedB { return normalizedA < normalizedB ? -1 : 1 }
            } else if a != b {
                return a < b ? -1 : 1
            }
        }
        return 0
    }

    private func dateIDOrder(_ lhsDate: String, _ lhsID: String, _ rhsDate: String, _ rhsID: String) -> Bool {
        let dates = Self.naturalCompare(lhsDate, rhsDate)
        if dates != 0 { return dates > 0 }
        return Self.naturalCompare(lhsID, rhsID) > 0
    }

    func transactions(viewer: FamilyMember) async throws -> [LegacyTransactionDTO] {
        if !usePagedReads {
            let envelope = try await client.fetchRows(.transactions(viewer: viewer), as: ConvexRowEnvelope<ConvexTransactionRow>.self)
            let rows = try envelope.completeRows()
            guard rows.allSatisfy({ viewer.canSee(dataOwnedBy: $0.owner) }) else { throw ConvexRowDecodeError.ownerOutOfScope }
            return try rows.map { try $0.legacyDTO() }
        }
        var rows: [ConvexTransactionRow] = []
        for owner in owners(for: viewer, scope: .visible) {
            rows += try await pager.read(
                .transactions(viewer: viewer, owner: owner, cursor: nil, pageSize: 250),
                as: ConvexTransactionRow.self,
                by: { self.dateIDOrder($0.date, $0.txId, $1.date, $1.txId) },
            )
        }
        rows.sort { self.dateIDOrder($0.date, $0.txId, $1.date, $1.txId) }
        guard rows.allSatisfy({ viewer.canSee(dataOwnedBy: $0.owner) }) else {
            throw ConvexRowDecodeError.ownerOutOfScope
        }
        return try rows.map { try $0.legacyDTO() }
    }

    func todos(viewer: FamilyMember) async throws -> [LegacyTodoDTO] {
        if !usePagedReads {
            let envelope = try await client.fetchRows(.todos(viewer: viewer), as: ConvexRowEnvelope<ConvexTodoRow>.self)
            let rows = try envelope.completeRows()
            guard rows.allSatisfy({ viewer.canAccessTodo(ownedBy: $0.owner) }) else { throw ConvexRowDecodeError.ownerOutOfScope }
            return try rows.map { try $0.legacyDTO() }
        }
        var rows: [ConvexTodoRow] = []
        // `done` is part of the server index. Both partitions share one
        // revision fence so a completion toggle cannot produce a mixed snapshot.
        rows = try await pager.readTodoPartitions(viewer: viewer)
        rows.sort {
            if $0.updatedAtMs != $1.updatedAtMs { return $0.updatedAtMs > $1.updatedAtMs }
            return Self.naturalCompare($0.todoId, $1.todoId) > 0
        }
        guard rows.allSatisfy({ viewer.canAccessTodo(ownedBy: $0.owner) }) else {
            throw ConvexRowDecodeError.ownerOutOfScope
        }
        return try rows.map { try $0.legacyDTO() }
    }

    func canonicalIncome(
        viewer: FamilyMember,
    ) async throws -> RequiredFinancialSource<CanonicalIncomeSummary> {
        if !usePagedReads {
            let envelope = try await client.fetchRows(.income(viewer: viewer, month: nil), as: ConvexRowEnvelope<ConvexIncomeRow>.self)
            let rows = try envelope.completeRows()
            guard rows.allSatisfy({ viewer.canSee(dataOwnedBy: $0.owner) }) else { throw ConvexRowDecodeError.ownerOutOfScope }
            return try CanonicalFinancialProjection.income(rows: rows.filter { viewer.sharesNetWorth(with: $0.owner) }, complete: true)
        }
        var rows: [ConvexIncomeRow] = []
        for owner in owners(for: viewer, scope: .visible) {
            rows += try await pager.read(
                .income(viewer: viewer, owner: owner, cursor: nil, pageSize: 250),
                as: ConvexIncomeRow.self,
                by: { self.dateIDOrder($0.date, $0.incomeId, $1.date, $1.incomeId) },
            )
        }
        rows.sort { self.dateIDOrder($0.date, $0.incomeId, $1.date, $1.incomeId) }
        guard rows.allSatisfy({ viewer.canSee(dataOwnedBy: $0.owner) }) else {
            throw ConvexRowDecodeError.ownerOutOfScope
        }
        let householdRows = rows.filter { viewer.sharesNetWorth(with: $0.owner) }
        return try CanonicalFinancialProjection.income(rows: householdRows, complete: true)
    }

    func btcBuys(viewer: FamilyMember, scope: ConvexRowScope) async throws -> [LegacyBTCBuyDTO] {
        if !usePagedReads {
            let envelope = try await client.fetchRows(.btcBuys(viewer: viewer, scope: scope), as: ConvexRowEnvelope<ConvexBTCBuyRow>.self)
            let rows = try envelope.completeRows()
            guard rows.allSatisfy({ ownerIsVisible($0.owner, to: viewer, scope: scope) }) else { throw ConvexRowDecodeError.ownerOutOfScope }
            return try rows.map { try $0.legacyDTO() }
        }
        var rows: [ConvexBTCBuyRow] = []
        for owner in owners(for: viewer, scope: scope) {
            rows += try await pager.read(
                .btcBuys(viewer: viewer, owner: owner, scope: scope, cursor: nil, pageSize: 250),
                as: ConvexBTCBuyRow.self,
                by: { self.dateIDOrder($0.date, $0.buyId, $1.date, $1.buyId) },
            )
        }
        rows.sort { self.dateIDOrder($0.date, $0.buyId, $1.date, $1.buyId) }
        guard rows.allSatisfy({ ownerIsVisible($0.owner, to: viewer, scope: scope) }) else {
            throw ConvexRowDecodeError.ownerOutOfScope
        }
        return try rows.map { try $0.legacyDTO() }
    }

    func btcBillPays(viewer: FamilyMember, scope: ConvexRowScope) async throws -> [LegacyBTCBillPayDTO] {
        if !usePagedReads {
            let envelope = try await client.fetchRows(.btcBillPays(viewer: viewer, scope: scope), as: ConvexRowEnvelope<ConvexBTCBillPayRow>.self)
            let rows = try envelope.completeRows()
            guard rows.allSatisfy({ ownerIsVisible($0.owner, to: viewer, scope: scope) }) else { throw ConvexRowDecodeError.ownerOutOfScope }
            return try rows.map { try $0.legacyDTO() }
        }
        var rows: [ConvexBTCBillPayRow] = []
        for owner in owners(for: viewer, scope: scope) {
            rows += try await pager.read(
                .btcBillPays(viewer: viewer, owner: owner, scope: scope, cursor: nil, pageSize: 250),
                as: ConvexBTCBillPayRow.self,
                by: { self.dateIDOrder($0.date, $0.billPayId, $1.date, $1.billPayId) },
            )
        }
        rows.sort { self.dateIDOrder($0.date, $0.billPayId, $1.date, $1.billPayId) }
        guard rows.allSatisfy({ ownerIsVisible($0.owner, to: viewer, scope: scope) }) else {
            throw ConvexRowDecodeError.ownerOutOfScope
        }
        return try rows.map { try $0.legacyDTO() }
    }

    func btcBuyRows(viewer: FamilyMember, scope: ConvexRowScope) async throws -> [ConvexBTCBuyRow] {
        var rows: [ConvexBTCBuyRow] = []
        for owner in owners(for: viewer, scope: scope) {
            rows += try await pager.read(
                .btcBuys(viewer: viewer, owner: owner, scope: scope, cursor: nil, pageSize: 250),
                as: ConvexBTCBuyRow.self,
                by: { self.dateIDOrder($0.date, $0.buyId, $1.date, $1.buyId) },
            )
        }
        guard rows.allSatisfy({ ownerIsVisible($0.owner, to: viewer, scope: scope) && !$0.buyId.isEmpty }) else {
            throw ConvexRowDecodeError.ownerOutOfScope
        }
        return rows
    }

    func btcTransferRows(viewer: FamilyMember, scope: ConvexRowScope) async throws -> [ConvexBTCTransferRow] {
        var rows: [ConvexBTCTransferRow] = []
        for owner in owners(for: viewer, scope: scope) {
            rows += try await pager.read(
                .btcTransfers(viewer: viewer, owner: owner, scope: scope, cursor: nil, pageSize: 250),
                as: ConvexBTCTransferRow.self,
                by: { self.dateIDOrder($0.date, $0.transferId, $1.date, $1.transferId) },
            )
        }
        guard rows.allSatisfy({ ownerIsVisible($0.owner, to: viewer, scope: scope) && !$0.transferId.isEmpty }) else {
            throw ConvexRowDecodeError.ownerOutOfScope
        }
        return rows
    }

    func canonicalBTCBalance(
        viewer: FamilyMember,
        scope: ConvexRowScope,
    ) async throws -> RequiredFinancialSource<CanonicalBTCBalance> {
        let envelope = try await client.fetchRows(
            .btcBalanceDocuments(viewer: viewer, scope: scope),
            as: ConvexRowEnvelope<ConvexBTCBalanceDocumentRow>.self,
        )
        let rows = try envelope.completeRows()
        guard rows.allSatisfy({ ownerIsVisible($0.owner, to: viewer, scope: scope) }) else {
            throw ConvexRowDecodeError.ownerOutOfScope
        }
        return try CanonicalFinancialProjection.btcBalance(documents: rows)
    }

    func canonicalBTCBillPayLedger(
        viewer: FamilyMember,
        scope: ConvexRowScope,
    ) async throws -> RequiredFinancialSource<CanonicalBTCBillPayLedger> {
        // Bill pays are capped on the unpaged endpoint. Reuse the same
        // owner-scoped cursor assembly as the sync reader for this projection.
        let pagedReader = ConvexRowReader(client: client)
        return CanonicalFinancialProjection.btcBillPays(
            rows: try await pagedReader.pagedBTCBillPayRows(viewer: viewer, scope: scope),
        )
    }

    private func pagedBTCBillPayRows(viewer: FamilyMember, scope: ConvexRowScope) async throws -> [ConvexBTCBillPayRow] {
        var rows: [ConvexBTCBillPayRow] = []
        for owner in owners(for: viewer, scope: scope) {
            rows += try await pager.read(
                .btcBillPays(viewer: viewer, owner: owner, scope: scope, cursor: nil, pageSize: 250),
                as: ConvexBTCBillPayRow.self,
                by: { self.dateIDOrder($0.date, $0.billPayId, $1.date, $1.billPayId) },
            )
        }
        return rows
    }

    func budget(viewer: FamilyMember) async throws -> ConvexBudgetDocumentRow {
        let envelope = try await client.fetchRows(
            .budget(viewer: viewer),
            as: ConvexBudgetDocumentEnvelope.self,
        )
        let document = try envelope.completeDocument()
        guard viewer.sharesNetWorth(with: document.owner) else {
            throw ConvexRowDecodeError.ownerOutOfScope
        }
        return document
    }

    func btcAccounts(
        viewer: FamilyMember,
        scope: ConvexRowScope,
    ) async throws -> [ConvexBTCAccountRow] {
        if !usePagedReads {
            let envelope = try await client.fetchRows(.btcAccounts(viewer: viewer, scope: scope), as: ConvexRowEnvelope<ConvexBTCAccountRow>.self)
            let rows = try envelope.completeRows()
            guard rows.allSatisfy({ ownerIsVisible($0.owner, to: viewer, scope: scope) }) else { throw ConvexRowDecodeError.ownerOutOfScope }
            return rows
        }
        var rows: [ConvexBTCAccountRow] = []
        for owner in owners(for: viewer, scope: scope) {
            rows += try await pager.read(
                .btcAccounts(viewer: viewer, owner: owner, scope: scope, cursor: nil, pageSize: 250),
                as: ConvexBTCAccountRow.self,
                by: { $0.owner.rawValue == $1.owner.rawValue ? $0.key < $1.key : $0.owner.rawValue < $1.owner.rawValue },
            )
        }
        rows.sort { $0.owner.rawValue == $1.owner.rawValue ? $0.key < $1.key : $0.owner.rawValue < $1.owner.rawValue }
        guard rows.allSatisfy({ ownerIsVisible($0.owner, to: viewer, scope: scope) }) else {
            throw ConvexRowDecodeError.ownerOutOfScope
        }
        return rows
    }

    func btcSnapshotMetadata(
        viewer: FamilyMember,
        scope: ConvexRowScope,
    ) async throws -> [ConvexBTCSnapshotMetadataRow] {
        let envelope = try await client.fetchRows(
            .btcSnapshotMetadata(viewer: viewer, scope: scope),
            as: ConvexRowEnvelope<ConvexBTCSnapshotMetadataRow>.self,
        )
        let rows = try envelope.completeRows()
        guard rows.allSatisfy({ ownerIsVisible($0.owner, to: viewer, scope: scope) }) else {
            throw ConvexRowDecodeError.ownerOutOfScope
        }
        return rows
    }

}

private func ownerIsVisible(
    _ owner: FamilyMember,
    to viewer: FamilyMember,
    scope: ConvexRowScope,
) -> Bool {
    switch scope {
    case .visible:
        viewer.canSee(dataOwnedBy: owner)
    case .netWorth:
        viewer.sharesNetWorth(with: owner)
    }
}

/// A required financial source must prove that it exists before the UI may
/// render a numeric value. In particular, an empty row response is not zero.
enum RequiredFinancialSource<Value: Sendable>: Sendable {
    case loading
    case available(Value)
    case unavailable

    var value: Value? {
        guard case let .available(value) = self else { return nil }
        return value
    }
}

struct CanonicalBTCBalance: Sendable {
    struct Account: Sendable {
        let key: String
        let label: String
        let custody: BTCCustody
        let sats: Int64
        let fiatCents: Int64?
    }

    let owner: FamilyMember
    let asOf: String
    let totalSats: Int64
    let totalFiatCents: Int64?
    let exchangeSats: Int64
    let selfCustodySats: Int64
    let accounts: [Account]
}

struct CanonicalBTCBillPayLedger: Sendable {
    let count: Int
    let totalUSDCents: Int64
    let totalSpentSats: Int64
}

struct CanonicalIncomeSummary: Sendable {
    let rows: [ConvexIncomeRow]

    func amount(forMonth month: String, emptyLedgerFallback: Decimal?) -> Decimal? {
        if rows.isEmpty { return emptyLedgerFallback }
        return Decimal(monthCents[month, default: 0]) / 100
    }

    /// Historical monthly snapshots do not contain cumulative annual income.
    func yearToDate(forMonth month: String, currentMonth: String, snapshotYTD: Decimal?) -> Decimal? {
        if rows.isEmpty { return month == currentMonth ? snapshotYTD : nil }
        let year = String(month.prefix(4))
        return monthCents.filter { $0.key.hasPrefix(year + "-") && $0.key <= month }
            .reduce(Decimal(0)) { $0 + Decimal($1.value) / 100 }
    }

    let monthCents: [String: Int64]
    let yearCents: [Int: Int64]

    func cents(forMonth month: String) -> Int64? {
        monthCents[month]
    }

    func cents(forYear year: Int) -> Int64? {
        yearCents[year]
    }
}

/// The public income projection from `tables:projectIncome`. The server
/// deliberately strips the storage-only `sourceKey` field at this boundary
/// and pins its absence in `tables.test.ts`. This row carries the nine
/// fields it needs; the wire also sends `updatedAtMs`, which this row does
/// not use.
struct ConvexIncomeRow: Decodable, Sendable {
    let incomeId: String
    let owner: FamilyMember
    let date: String
    let month: String
    let amountCents: Int64
    let source: String
    let loggedBy: String?
    let note: String?
    let archimedesRequestId: String?
}

enum CanonicalFinancialProjection {
    static func btcBalance(
        documents: [ConvexBTCBalanceDocumentRow],
    ) throws -> RequiredFinancialSource<CanonicalBTCBalance> {
        guard !documents.isEmpty else { return .unavailable }
        guard documents.count == 1, let document = documents.first else {
            throw ConvexRowDecodeError.ambiguousDocument
        }
        return .available(
            CanonicalBTCBalance(
                owner: document.owner,
                asOf: document.asOf,
                totalSats: document.totals.sats,
                totalFiatCents: document.totals.fiatCents,
                exchangeSats: document.totals.exchangeSats,
                selfCustodySats: document.totals.selfCustodySats,
                accounts: document.accounts.map {
                    CanonicalBTCBalance.Account(
                        key: $0.key,
                        label: $0.label,
                        custody: $0.custody,
                        sats: $0.sats,
                        fiatCents: $0.fiatCents,
                    )
                },
            ),
        )
    }

    static func btcBillPays(
        rows: [ConvexBTCBillPayRow],
    ) -> RequiredFinancialSource<CanonicalBTCBillPayLedger> {
        guard !rows.isEmpty else { return .unavailable }
        var usdCents: Int64 = 0
        var spentSats: Int64 = 0
        for row in rows {
            let (nextUSD, usdOverflow) = usdCents.addingReportingOverflow(row.amountUsdCents)
            let (nextSats, satsOverflow) = spentSats.addingReportingOverflow(row.btcSpentSats)
            guard !usdOverflow, !satsOverflow else { return .unavailable }
            usdCents = nextUSD
            spentSats = nextSats
        }
        return .available(
            CanonicalBTCBillPayLedger(
                count: rows.count,
                totalUSDCents: usdCents,
                totalSpentSats: spentSats,
            ),
        )
    }

    static func btcBillPays(
        legacyRows rows: [LegacyBTCBillPayDTO],
    ) -> RequiredFinancialSource<CanonicalBTCBillPayLedger> {
        guard !rows.isEmpty else { return .unavailable }
        let usd = rows.reduce(Decimal(0)) { $0 + $1.amountUsd }
        let sats = rows.reduce(Decimal(0)) { $0 + $1.btcSpent }
        let usdCents = NSDecimalNumber(decimal: usd * 100).int64Value
        let spentSats = NSDecimalNumber(decimal: sats * 100_000_000).int64Value
        return .available(
            CanonicalBTCBillPayLedger(
                count: rows.count,
                totalUSDCents: usdCents,
                totalSpentSats: spentSats,
            ),
        )
    }

    static func income(
        rows: [ConvexIncomeRow],
        complete: Bool,
    ) throws -> RequiredFinancialSource<CanonicalIncomeSummary> {
        guard complete else { throw ConvexRowDecodeError.incompleteSnapshot }
        var monthCents: [String: Int64] = [:]
        var yearCents: [Int: Int64] = [:]
        for row in rows {
            try validateIncomeDateMonth(date: row.date, month: row.month)
            let currentMonth = monthCents[row.month, default: 0]
            let (nextMonth, monthOverflow) = currentMonth.addingReportingOverflow(row.amountCents)
            guard !monthOverflow else { return .unavailable }
            monthCents[row.month] = nextMonth

            guard let year = Int(row.month.prefix(4)) else {
                throw ConvexRowDecodeError.inconsistentMonth
            }
            let currentYear = yearCents[year, default: 0]
            let (nextYear, yearOverflow) = currentYear.addingReportingOverflow(row.amountCents)
            guard !yearOverflow else { return .unavailable }
            yearCents[year] = nextYear
        }
        return .available(CanonicalIncomeSummary(rows: rows.sorted { $0.date > $1.date }, monthCents: monthCents, yearCents: yearCents))
    }

    private static func validateIncomeDateMonth(date: String, month: String) throws {
        guard date.count >= 7, String(date.prefix(7)) == month else {
            throw ConvexRowDecodeError.inconsistentMonth
        }
    }
}

/// Profile and recovery events that restart the root's financial-source task.
struct CanonicalFinancialLoadID: Equatable {
    let viewer: FamilyMember
    let lastReadSuccess: Double
    let reloadRequest: UUID
}

/// Shared UI state for sources that must never fall back to an inferred zero.
@MainActor
@Observable
final class CanonicalFinancialSourceStore {
    private(set) var btcBalance: RequiredFinancialSource<CanonicalBTCBalance> = .loading
    private(set) var income: RequiredFinancialSource<CanonicalIncomeSummary> = .unavailable
    private(set) var btcBillPays: RequiredFinancialSource<CanonicalBTCBillPayLedger> = .loading

    private let reader: ConvexRowReader
    private var loadGeneration = UUID()
    private var loadingViewer: FamilyMember?
    private var reloadRequest = UUID()

    init(client: ConvexClient? = nil) {
        let resolvedClient = client ?? ConvexClient(deploymentURL: ConvexConfig.deploymentURL)
        reader = ConvexRowReader(client: resolvedClient)
    }

    func loadID(viewer: FamilyMember, lastReadSuccess: Double) -> CanonicalFinancialLoadID {
        CanonicalFinancialLoadID(
            viewer: viewer,
            lastReadSuccess: lastReadSuccess,
            reloadRequest: reloadRequest,
        )
    }

    /// Setup sheets share this signal with the root's lifecycle-owned task.
    func requestReload() {
        reloadRequest = UUID()
    }

    func load(viewer: FamilyMember) async {
        guard !Task.isCancelled else { return }
        let generation = UUID()
        loadGeneration = generation
        loadingViewer = viewer
        btcBalance = .loading
        income = .unavailable
        btcBillPays = .loading

        do {
            let result = try await reader.canonicalBTCBalance(viewer: viewer, scope: .netWorth)
            guard mayPublish(generation: generation, viewer: viewer) else { return }
            btcBalance = result
        } catch {
            guard mayPublish(generation: generation, viewer: viewer) else { return }
            btcBalance = .unavailable
        }

        do {
            let result = try await reader.canonicalIncome(viewer: viewer)
            guard mayPublish(generation: generation, viewer: viewer) else { return }
            income = result
        } catch {
            guard mayPublish(generation: generation, viewer: viewer) else { return }
            income = .unavailable
        }

        do {
            let result = try await reader.canonicalBTCBillPayLedger(
                viewer: viewer,
                scope: .netWorth,
            )
            guard mayPublish(generation: generation, viewer: viewer) else { return }
            btcBillPays = result
        } catch {
            guard mayPublish(generation: generation, viewer: viewer) else { return }
            btcBillPays = .unavailable
        }
    }

    private func mayPublish(generation: UUID, viewer: FamilyMember) -> Bool {
        !Task.isCancelled && loadGeneration == generation && loadingViewer == viewer
    }
}
