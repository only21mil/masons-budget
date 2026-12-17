import Foundation
import SwiftData
import XCTest

final class ConvexRowsTests: XCTestCase {
    func testBundledOverCapLedgerContainsMultiOwnerRows() throws {
        let bundle = Bundle(for: ConvexRowsTests.self)
        let url = try XCTUnwrap(
            bundle.url(forResource: "over-cap-ledger", withExtension: "json")
                ?? bundle.url(forResource: "over-cap-ledger", withExtension: "json", subdirectory: "fixtures")
        )
        let object = try XCTUnwrap(
            try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any]
        )
        XCTAssertEqual(object["contractVersion"] as? Int, 1)
        let transactions = try XCTUnwrap(object["transactions"] as? [[String: Any]])
        XCTAssertGreaterThan(transactions.count, 2_000)
        XCTAssertGreaterThan(Set(transactions.compactMap { $0["owner"] as? String }).count, 1)
    }

    func testBtcTupleContractUsesBuyAndBillPayTolerances() {
        XCTAssertTrue(BTCTupleContract.exactBuy(sats: 100_000, priceCents: 6_000_000, usdCents: 6_120))
        XCTAssertFalse(BTCTupleContract.exactBuy(sats: 100_000, priceCents: 6_000_000, usdCents: 6_124))
        XCTAssertTrue(BTCTupleContract.exactBillPay(sats: 50_141, priceCents: 6_000_000, amountCents: 2_975, feeCents: 25))
        XCTAssertFalse(BTCTupleContract.exactBillPay(sats: 49_584, priceCents: 6_000_000, amountCents: 2_975, feeCents: 25))
        XCTAssertFalse(BTCTupleContract.exactBillPay(sats: 1, priceCents: 1, amountCents: .max, feeCents: 1))
    }

    func testSharedBTCTupleFixtureMatchesAppleContract() throws {
        struct FixtureCase: Decodable {
            let id: String
            let kind: String
            let sats: String
            let usdCents: String
            let priceCents: String
            let bps: String
            let expect: Bool
        }
        let cases: [FixtureCase] = try loadSharedFixture("btc-tuple-cases")
        for item in cases {
            let sats = try XCTUnwrap(Int64(item.sats), item.id)
            let usd = try XCTUnwrap(Int64(item.usdCents), item.id)
            let price = try XCTUnwrap(Int64(item.priceCents), item.id)
            let bps = try XCTUnwrap(Int64(item.bps), item.id)
            let actual = BTCTupleContract.isConsistent(
                sats: sats,
                priceCents: price,
                usdCents: usd,
                toleranceBPS: bps,
            )
            XCTAssertEqual(actual, item.expect, item.id)
        }
    }

    func testSharedBudgetMoneyOutFixtureMatchesBudgetAndMoneyOutRules() throws {
        struct Budget: Decodable { let owner: String; let categories: [Category] }
        struct Category: Decodable { let name: String; let budgetCents: String }
        struct TransactionFixture: Decodable { let id: String; let owner: String; let date: String; let category: String; let amountCents: String }
        struct BillPayFixture: Decodable {
            let id: String
            let owner: String
            let date: String
            let category: String
            let budgetEffect: String?
            let amountUsdCents: String
            let feeUsdCents: String
        }
        struct ExpectedCategory: Decodable { let name: String; let spent: String; let remaining: String; let isOverBudget: Bool }
        struct ExpectedBudget: Decodable {
            let categories: [ExpectedCategory]
            let planned: String
            let actual: String
            let remaining: String
            let uncategorised: String
            let totalSpend: String
            let overBudgetCount: Int
        }
        struct ExpectedOwner: Decodable {
            let budget: ExpectedBudget?
            let moneyOutByDay: [String: String]?
            let moneyOutMonthSum: String?
            let sameAs: String?
        }
        struct Fixture: Decodable {
            let month: String
            let budgets: [String: Budget]
            let transactions: [TransactionFixture]
            let billPays: [BillPayFixture]
            let expect: [String: ExpectedOwner]
        }
        let fixture: Fixture = try loadSharedFixture("budget-moneyout-parity-cases")
        func monthRows(_ date: String) -> Bool { date.hasPrefix(fixture.month) }
        func ownerMatches(_ viewer: FamilyMember, _ owner: FamilyMember) -> Bool {
            viewer.isAdult ? viewer.sharesNetWorth(with: owner) : viewer == owner
        }
        func cents(_ value: String) throws -> Int64 { try XCTUnwrap(Int64(value)) }
        func billInput(_ row: BillPayFixture) throws -> BudgetSpendContract.BillPayInput {
            BudgetSpendContract.BillPayInput(
                category: row.category,
                budgetEffect: row.budgetEffect.flatMap(BTCBillPayBudgetEffect.init(rawValue:)),
                amountUsdCents: try cents(row.amountUsdCents),
                feeUsdCents: try cents(row.feeUsdCents),
            )
        }
        for (key, expected) in fixture.expect {
            let resolved = expected.sameAs.flatMap { fixture.expect[$0] } ?? expected
            let viewer = try XCTUnwrap(FamilyMember(rawValue: key), key)
            let budgetKey = key == "mason" ? "mason" : "adult"
            let budget = try XCTUnwrap(fixture.budgets[budgetKey])
            let txRows = fixture.transactions.filter { monthRows($0.date) && (FamilyMember(rawValue: $0.owner).map { ownerMatches(viewer, $0) } ?? false) }
            let billRows = fixture.billPays.filter { monthRows($0.date) && (FamilyMember(rawValue: $0.owner).map { ownerMatches(viewer, $0) } ?? false) }
            let transactions = try txRows.map { BudgetSpendContract.TransactionInput(category: $0.category, amountCents: try cents($0.amountCents)) }
            let billPays = try billRows.map(billInput)
            let total = BudgetSpendContract.totalSpend(categories: budget.categories.map(\.name), transactions: transactions, billPays: billPays)
            let expectedBudget = try XCTUnwrap(resolved.budget)
            XCTAssertEqual(total, try cents(expectedBudget.totalSpend), key)
            let planned = budget.categories.reduce(Int64(0)) { $0 + (Int64($1.budgetCents) ?? 0) }
            XCTAssertEqual(planned, try cents(expectedBudget.planned), key)
            var actual: Int64 = 0
            var overBudgetCount = 0
            for expectedCategory in expectedBudget.categories {
                let categoryID = BudgetSpendContract.categoryIdentity(expectedCategory.name)
                let spent = transactions.compactMap { item in BudgetSpendContract.categoryIdentity(item.category) == categoryID ? item.amountCents : nil }.reduce(0, +)
                    + billPays.compactMap { item in BudgetSpendContract.categoryIdentity(item.category) == categoryID && item.budgetEffect == .budgetCategory ? item.amountUsdCents + item.feeUsdCents : nil }.reduce(0, +)
                actual += spent
                if spent > (Int64(budget.categories.first { BudgetSpendContract.categoryIdentity($0.name) == categoryID }?.budgetCents ?? "0") ?? 0) { overBudgetCount += 1 }
                XCTAssertEqual(spent, try cents(expectedCategory.spent), "\(key).\(expectedCategory.name)")
                let remaining = (Int64(budget.categories.first { BudgetSpendContract.categoryIdentity($0.name) == categoryID }?.budgetCents ?? "0") ?? 0) - spent
                XCTAssertEqual(remaining, try cents(expectedCategory.remaining), "\(key).\(expectedCategory.name)")
                XCTAssertEqual(remaining < 0, expectedCategory.isOverBudget, "\(key).\(expectedCategory.name)")
            }
            XCTAssertEqual(actual, try cents(expectedBudget.actual), key)
            XCTAssertEqual(planned - actual, try cents(expectedBudget.remaining), key)
            XCTAssertEqual(total - actual, try cents(expectedBudget.uncategorised), key)
            XCTAssertEqual(overBudgetCount, expectedBudget.overBudgetCount, key)

            var byDay: [String: Int64] = [:]
            for day in Set(txRows.map(\.date) + billRows.map(\.date)) {
                let dayTransactions = try txRows.filter { $0.date == day }.map { try MoneyOutTodayTransaction(owner: XCTUnwrap(FamilyMember(rawValue: $0.owner)), day: day, amountCents: cents($0.amountCents), category: $0.category) }
                let dayBillPays = try billRows.filter { $0.date == day }.map { try MoneyOutTodayBillPay(owner: XCTUnwrap(FamilyMember(rawValue: $0.owner)), day: day, principalUsdCents: cents($0.amountUsdCents), feeUsdCents: cents($0.feeUsdCents), budgetEffect: $0.budgetEffect.flatMap(BTCBillPayBudgetEffect.init(rawValue:)) ?? .creditCardPayment) }
                byDay[day] = try MoneyOutTodayContract.deriveCents(viewer: viewer, day: day, transactions: dayTransactions, billPays: dayBillPays)
            }
            let expectedByDay = try (resolved.moneyOutByDay ?? [:]).mapValues { try cents($0) }
            XCTAssertEqual(byDay, expectedByDay, key)
            XCTAssertEqual(byDay.values.reduce(0, +), try cents(resolved.moneyOutMonthSum ?? "0"), key)
        }
    }

    func testOwnerRevisionAggregationDetectsSmallerOwnerAdvanceAndAliasesBalanceDomains() throws {
        let ownerA = ConvexOwnerRevisions.Owner(owner: .victor, revision: 50, domains: ["btcBalance": 50, "btcTransfers": 50], updatedAtMs: 1)
        let ownerB1 = ConvexOwnerRevisions.Owner(owner: .mason, revision: 1, domains: ["btcBalance": 1, "btcTransfers": 1], updatedAtMs: 1)
        let ownerB2 = ConvexOwnerRevisions.Owner(owner: .mason, revision: 2, domains: ["btcBalance": 2, "btcTransfers": 2], updatedAtMs: 2)
        let before = ConvexClient.flattenOwnerRevisions(ConvexOwnerRevisions(contractVersion: 1, viewer: .victor, owners: [ownerA, ownerB1]))
        let after = ConvexClient.flattenOwnerRevisions(ConvexOwnerRevisions(contractVersion: 1, viewer: .victor, owners: [ownerA, ownerB2]))
        XCTAssertNotEqual(before["btc-balance-snapshot"], after["btc-balance-snapshot"])
        XCTAssertNotEqual(before["son-balances"], after["son-balances"])
    }

    func testNaturalIDTieBreakMatchesLinuxAndTodoUsesUpdatedAtMs() {
        XCTAssertGreaterThan(ConvexRowReader.naturalCompare("todo-10", "todo-2"), 0)
        XCTAssertLessThan(ConvexRowReader.naturalCompare("todo-2", "todo-10"), 0)
        XCTAssertEqual(ConvexRowReader.naturalCompare("todo-02", "todo-2"), 0)
        let rows = [
            ConvexTodoRow(todoId: "todo-2", owner: .victor, title: "two", done: false, flagged: false, lane: nil, project: nil, area: nil, due: nil, notes: nil, priority: nil, createdAt: nil, updatedAt: "2099-01-01", completedAt: nil, updatedAtMs: 10),
            ConvexTodoRow(todoId: "todo-10", owner: .victor, title: "ten", done: false, flagged: false, lane: nil, project: nil, area: nil, due: nil, notes: nil, priority: nil, createdAt: nil, updatedAt: "2000-01-01", completedAt: nil, updatedAtMs: 10),
        ]
        let sorted = rows.sorted {
            if $0.updatedAtMs != $1.updatedAtMs { return $0.updatedAtMs > $1.updatedAtMs }
            return ConvexRowReader.naturalCompare($0.todoId, $1.todoId) > 0
        }
        XCTAssertEqual(sorted.map(\.todoId), ["todo-10", "todo-2"])
    }

    // MARK: - Paged reader contract (SB2-O4 / SB2-N5 / SB2-O8 / CT2-N6)

    func testOverCapLedgerFixtureAssemblesEveryOwnerThroughThePagedReader() async throws {
        let bundle = Bundle(for: ConvexRowsTests.self)
        let url = try XCTUnwrap(
            bundle.url(forResource: "over-cap-ledger", withExtension: "json")
                ?? bundle.url(forResource: "over-cap-ledger", withExtension: "json", subdirectory: "fixtures")
        )
        let fixture = try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
        struct ExpectedRow: Decodable {
            let rowCount: Int
            let firstId: String?
            let lastId: String?
            let sumCents: String?
            let sumSats: String?
        }
        let expectedData = try JSONSerialization.data(withJSONObject: try XCTUnwrap(fixture["expect"]))
        let expected = try JSONDecoder().decode([String: [String: ExpectedRow]].self, from: expectedData)
        func rows(_ key: String) throws -> [[String: Any]] { try XCTUnwrap(fixture[key] as? [[String: Any]], key) }
        func int(_ row: [String: Any], _ key: String) -> Int64 { Int64(row[key] as? String ?? "") ?? 0 }
        func month(_ row: [String: Any]) -> String { String((row["date"] as? String ?? "").prefix(7)) }
        func wire(_ value: Int64) -> [String: String] { ConvexTaggedInt64Encoder.encode(value) }

        let transactionRows = try rows("transactions")
        let transactions = transactionRows.map { row -> [String: Any] in
            ["txId": row["txId"] ?? "", "owner": row["owner"] ?? "", "date": row["date"] ?? "", "month": month(row),
             "merchant": "Synthetic", "amountCents": wire(int(row, "amountCents")),
             "category": row["category"] ?? "Other", "updatedAtMs": 1]
        }
        let incomeRows = try rows("income").map { row -> [String: Any] in
            ["incomeId": row["incomeId"] ?? "", "owner": row["owner"] ?? "", "date": row["date"] ?? "", "month": month(row),
             "amountCents": wire(int(row, "amountCents")), "source": "Synthetic"]
        }
        let buys = try rows("btcBuys").map { row -> [String: Any] in
            ["buyId": row["buyId"] ?? "", "owner": row["owner"] ?? "", "date": row["date"] ?? "", "month": month(row),
             "source": "Synthetic", "sats": wire(int(row, "sats")),
             "priceUsdCents": wire(6_000_000), "usdCents": wire(1)]
        }
        let billPayRows = try rows("btcBillPays")
        let billPays = billPayRows.map { row -> [String: Any] in
            ["billPayId": row["billPayId"] ?? "", "owner": row["owner"] ?? "", "date": row["date"] ?? "", "month": month(row),
             "merchant": "Synthetic", "category": "Bills", "amountUsdCents": wire(int(row, "amountUsdCents")),
             "btcSpentSats": wire(1), "btcPriceCents": wire(6_000_000), "budgetEffect": "budget_category"]
        }
        let transfers = try rows("btcTransfers").map { row -> [String: Any] in
            ["transferId": row["transferId"] ?? "", "owner": row["owner"] ?? "", "date": row["date"] ?? "", "month": month(row),
             "fromAccountKey": "cold", "toAccountKey": "hot", "sats": wire(int(row, "sats"))]
        }
        let accountRows = try rows("btcAccounts").map { row -> [String: Any] in
            ["key": row["key"] ?? "", "owner": row["owner"] ?? "", "label": "Synthetic", "custody": "exchange",
             "sats": wire(int(row, "sats")), "asOf": "2027-01-01", "schemaVersion": 1]
        }
        let todoRows = try rows("todos").map { row -> [String: Any] in
            ["todoId": row["todoId"] ?? "", "owner": row["owner"] ?? "", "title": "Synthetic",
             "done": row["done"] ?? false, "flagged": false, "updatedAtMs": row["updatedAtMs"] ?? 0]
        }
        let log = PagedRequestLog()
        let client = pagedFixtureClient([
            "tables:listTransactionsPage": transactions,
            "tables:listIncomePage": incomeRows,
            "tables:listTodosPage": todoRows,
            "tables:listBtcBuysPage": buys,
            "tables:listBtcBillPaysPage": billPays,
            "tables:listBtcTransfersPage": transfers,
            "tables:listBtcAccountsPage": accountRows,
        ], log: log)

        // One owner through the pager itself: 1,400 Victor rows in six pages.
        let pager = ConvexPagedRowReader(client: client)
        let victorOnly = try await pager.read(
            .transactions(viewer: .victor, owner: .victor, cursor: nil, pageSize: pager.pageSize),
            as: ConvexTransactionRow.self,
        )
        XCTAssertEqual(victorOnly.count, 1_400)
        XCTAssertEqual(log.count, 6)

        let reader = ConvexRowReader(client: client)
        let merged = try await reader.transactions(viewer: .victor)
        XCTAssertEqual(merged.count, transactionRows.count)
        XCTAssertEqual(Set(merged.map(\.id)), Set(transactionRows.compactMap { $0["txId"] as? String }))
        let expectedCents = transactionRows.reduce(Int64(0)) { $0 + int($1, "amountCents") }
        XCTAssertEqual(merged.reduce(Decimal(0)) { $0 + $1.amount }, Decimal(expectedCents) / 100)
        XCTAssertTrue(isDateIDDescending(merged.map { ($0.date, $0.id) }))
        func assertExpected(_ row: ExpectedRow, ids: [String], sum: Int64?, _ label: String) throws {
            XCTAssertEqual(ids.count, row.rowCount, label)
            XCTAssertEqual(ids.first, row.firstId, label)
            XCTAssertEqual(ids.last, row.lastId, label)
            if let sum {
                let expectedSum = try XCTUnwrap(Int64(row.sumCents ?? row.sumSats ?? ""), label)
                XCTAssertEqual(sum, expectedSum, label)
            }
        }
        let victorExpected = try XCTUnwrap(expected["victor"])
        try assertExpected(try XCTUnwrap(victorExpected["transactions"]), ids: merged.map(\.id), sum: transactionRows.reduce(0) { $0 + int($1, "amountCents") }, "victor.transactions")
        let incomeResult = try await reader.canonicalIncome(viewer: .victor)
        let income = try XCTUnwrap(incomeResult.value?.rows)
        try assertExpected(try XCTUnwrap(victorExpected["income"]), ids: income.map(\.incomeId), sum: income.reduce(0) { $0 + $1.amountCents }, "victor.income")

        let child = try await reader.transactions(viewer: .mason)
        XCTAssertEqual(child.count, 700)
        XCTAssertTrue(child.allSatisfy { $0.owner == .mason })

        // Multi-owner merges are re-sorted, not left in per-owner blocks.
        let buyRows = try await reader.btcBuyRows(viewer: .victor, scope: .visible)
        XCTAssertEqual(buyRows.count, 2_010)
        XCTAssertEqual(Set(buyRows.map(\.owner)), [.victor, .mason])
        XCTAssertTrue(isDateIDDescending(buyRows.map { ($0.date, $0.buyId) }))
        try assertExpected(try XCTUnwrap(victorExpected["btcBuys"]), ids: buyRows.map(\.buyId), sum: buyRows.reduce(0) { $0 + $1.sats }, "victor.btcBuys")

        let transferRows = try await reader.btcTransferRows(viewer: .victor, scope: .visible)
        XCTAssertEqual(transferRows.count, 2_001)
        XCTAssertTrue(isDateIDDescending(transferRows.map { ($0.date, $0.transferId) }))
        try assertExpected(try XCTUnwrap(victorExpected["btcTransfers"]), ids: transferRows.map(\.transferId), sum: transferRows.reduce(0) { $0 + $1.sats }, "victor.btcTransfers")

        let assembledBillPays = try await reader.btcBillPays(viewer: .victor, scope: .netWorth)
        let ledger = try await reader.canonicalBTCBillPayLedger(viewer: .victor, scope: .netWorth)
        XCTAssertEqual(ledger.value?.count, 2_005)
        XCTAssertEqual(ledger.value?.totalUSDCents, billPayRows.reduce(Int64(0)) { $0 + int($1, "amountUsdCents") })
        try assertExpected(try XCTUnwrap(victorExpected["btcBillPays"]), ids: assembledBillPays.map(\.id), sum: ledger.value?.totalUSDCents, "victor.btcBillPays")
        let accounts = try await reader.btcAccounts(viewer: .victor, scope: .visible)
        try assertExpected(try XCTUnwrap(victorExpected["btcAccounts"]), ids: accounts.map(\.key), sum: accounts.reduce(0) { $0 + $1.sats }, "victor.btcAccounts")

        // Todos are exact-owner for every profile, adults included: Victor
        // reads only his 2,010 rows (both partitions), Rachel only her 3.
        for member in FamilyMember.allCases {
            let todos = try await reader.todos(viewer: member)
            XCTAssertTrue(todos.allSatisfy { $0.owner == member.rawValue }, "\(member.rawValue).todos owner")
            let expectedTodos = try XCTUnwrap(expected[member.rawValue]?["todos"], "\(member.rawValue).todos")
            try assertExpected(expectedTodos, ids: todos.map(\.id), sum: nil, "\(member.rawValue).todos")
        }
        XCTAssertEqual(try XCTUnwrap(expected["victor"]?["todos"]).rowCount, 2_010)
        XCTAssertEqual(try XCTUnwrap(expected["rachel"]?["todos"]).rowCount, 3)
    }

    func testPagedReaderRejectsAContinuationThatContradictsIsDone() async throws {
        let reader = ConvexPagedRowReader(client: ConvexClient(deploymentURL: URL(string: "https://paged.invalid")!))
        let contradictions: [(cursor: String?, isDone: Bool)] = [("more", true), (nil, false)]
        for (cursor, isDone) in contradictions {
            do {
                _ = try await reader.collect(makePage: { _ in
                    ConvexPagedRows(contractVersion: 1, owner: .victor,
                                    rows: [SyntheticPagedRow(id: "a", amount: 1)],
                                    nextCursor: cursor, isDone: isDone, domainRevision: 1)
                }, as: SyntheticPagedRow.self)
                XCTFail("nextCursor \(cursor ?? "null") with isDone \(isDone) must fail closed")
            } catch let error as ConvexRowDecodeError {
                XCTAssertEqual(error, .malformedPagedResponse)
            }
        }
    }

    func testTodoPartitionsShareOneRevisionFenceAndHonorTheReaderPageSize() async throws {
        let todos: [[String: Any]] = (0 ..< 5).map {
            ["todoId": "open-\($0)", "owner": "victor", "title": "Open", "done": false, "flagged": false, "updatedAtMs": Double($0 + 1)]
        } + (0 ..< 3).map {
            ["todoId": "done-\($0)", "owner": "victor", "title": "Done", "done": true, "flagged": false, "updatedAtMs": Double($0 + 10)]
        }
        // Attempt one: a completion toggle lands between the partitions, so
        // the done partition reports a newer revision than the open pages.
        let log = PagedRequestLog()
        let client = pagedFixtureClient(["tables:listTodosPage": todos], log: log) { call, args in
            (args["done"] as? Bool == true || call > 3) ? 2 : 1
        }
        let rows = try await ConvexPagedRowReader(client: client, pageSize: 2).readTodoPartitions(viewer: .victor)
        XCTAssertEqual(Set(rows.map(\.todoId)), Set(todos.compactMap { $0["todoId"] as? String }))
        XCTAssertEqual(rows.count, 8)
        // 3 open pages + 1 rejected done page, then 3 open + 2 done pages.
        XCTAssertEqual(log.count, 9)
        XCTAssertTrue(log.all.allSatisfy { $0["pageSize"] as? Int == 2 })

        // A fence that never agrees across the partitions fails closed.
        let split = pagedFixtureClient(["tables:listTodosPage": todos]) { _, args in
            args["done"] as? Bool == true ? 2 : 1
        }
        do {
            _ = try await ConvexPagedRowReader(client: split, pageSize: 2).readTodoPartitions(viewer: .victor)
            XCTFail("mixed-generation todo partitions must not assemble")
        } catch let error as ConvexRowDecodeError {
            XCTAssertEqual(error, .pagedRevisionChanged)
        }
    }

    func testTodoPartitionsShareOneCombinedPageCeiling() async throws {
        func todos(open: Int, done: Int) -> [[String: Any]] {
            (0 ..< open).map {
                ["todoId": "open-\($0)", "owner": "victor", "title": "Open", "done": false, "flagged": false, "updatedAtMs": Double($0 + 1)]
            } + (0 ..< done).map {
                ["todoId": "done-\($0)", "owner": "victor", "title": "Done", "done": true, "flagged": false, "updatedAtMs": Double($0 + 1)]
            }
        }
        // 120 open pages + 80 completed pages is exactly the 200-page ceiling.
        let atCeiling = PagedRequestLog()
        let rows = try await ConvexPagedRowReader(
            client: pagedFixtureClient(["tables:listTodosPage": todos(open: 120, done: 80)], log: atCeiling),
            pageSize: 1,
        ).readTodoPartitions(viewer: .victor)
        XCTAssertEqual(rows.count, 200)
        XCTAssertEqual(atCeiling.count, 200)

        // One more completed page: neither partition alone passes 200, but
        // together they do, so the owner's todo read fails closed.
        let overCeiling = PagedRequestLog()
        do {
            _ = try await ConvexPagedRowReader(
                client: pagedFixtureClient(["tables:listTodosPage": todos(open: 120, done: 81)], log: overCeiling),
                pageSize: 1,
            ).readTodoPartitions(viewer: .victor)
            XCTFail("120 open + 81 completed pages must exceed the shared 200-page ceiling")
        } catch let error as ConvexRowDecodeError {
            XCTAssertEqual(error, .pagedPageLimitExceeded)
        }
        XCTAssertEqual(overCeiling.count, 201)
    }

    func testTodoPartitionsRejectAnUnknownContractVersion() async throws {
        let todos: [[String: Any]] = [
            ["todoId": "open-0", "owner": "victor", "title": "Open", "done": false, "flagged": false, "updatedAtMs": 1.0],
        ]
        for version in [0, 2] {
            let client = pagedFixtureClient(["tables:listTodosPage": todos], contractVersion: version)
            do {
                _ = try await ConvexPagedRowReader(client: client).readTodoPartitions(viewer: .victor)
                XCTFail("contractVersion \(version) must fail closed")
            } catch let error as ConvexRowDecodeError {
                XCTAssertEqual(error, .malformedPagedResponse)
            }
        }
    }

    func testBillPayPagesRejectARowOutsideTheViewerScope() async throws {
        // Victor's page smuggles a child's row; the page owner is not proof.
        let rows: [[String: Any]] = ["adult", "smuggled"].map { id in
            ["pageOwner": "victor", "billPayId": id, "owner": id == "adult" ? "victor" : "mason",
             "date": "2026-09-01", "month": "2026-09", "merchant": "Power", "category": "Utilities",
             "amountUsdCents": 1_000, "btcSpentSats": 1_000, "btcPriceCents": 6_000_000,
             "budgetEffect": "budget_category"]
        }
        let reader = ConvexRowReader(client: pagedFixtureClient(["tables:listBtcBillPaysPage": rows]))
        do {
            _ = try await reader.canonicalBTCBillPayLedger(viewer: .victor, scope: .netWorth)
            XCTFail("a child row on an adult page must not reach the net-worth ledger")
        } catch {
            XCTAssertEqual(error as? ConvexRowDecodeError, .ownerOutOfScope)
        }
        do {
            _ = try await reader.btcBillPays(viewer: .victor, scope: .netWorth)
            XCTFail("a child row on an adult page must not reach the sync DTOs")
        } catch {
            XCTAssertEqual(error as? ConvexRowDecodeError, .ownerOutOfScope)
        }
    }

    /// Keys are (date, id) pairs; the reader's order is newest date first,
    /// then the larger natural ID first.
    private func isDateIDDescending(_ keys: [(String, String)]) -> Bool {
        zip(keys, keys.dropFirst()).allSatisfy { lhs, rhs in
            let dates = ConvexRowReader.naturalCompare(lhs.0, rhs.0)
            return dates > 0 || (dates == 0 && ConvexRowReader.naturalCompare(lhs.1, rhs.1) > 0)
        }
    }

    /// Serves fixture rows as contract-shaped cursor pages, one owner (and,
    /// for todos, one `done` partition) at a time. `pageOwner` overrides the
    /// owner a row is served under so a test can smuggle an out-of-scope row.
    private func pagedFixtureClient(
        _ rowsByPath: [String: [[String: Any]]],
        log: PagedRequestLog? = nil,
        contractVersion: Int = 1,
        domainRevision: @escaping @Sendable (_ call: Int, _ args: [String: Any]) -> Double = { _, _ in 1 },
    ) -> ConvexClient {
        let calls = LockedInt()
        return ConvexClient(
            deploymentURL: URL(string: "https://paged-fixture.invalid")!,
            requestExecutor: { request in
                let body = try XCTUnwrap(request.httpBody)
                let object = try XCTUnwrap(JSONSerialization.jsonObject(with: body) as? [String: Any])
                let path = try XCTUnwrap(object["path"] as? String)
                let args = try XCTUnwrap(object["args"] as? [String: Any])
                log?.append(args)
                let call = calls.increment()
                let owner = try XCTUnwrap(args["owner"] as? String)
                let pageSize = try XCTUnwrap(args["pageSize"] as? Int)
                let offset = (args["cursor"] as? String).flatMap(Int.init) ?? 0
                var ownerRows = (rowsByPath[path] ?? []).filter {
                    ($0["pageOwner"] as? String ?? $0["owner"] as? String) == owner
                }
                if let done = args["done"] as? Bool {
                    ownerRows = ownerRows.filter { $0["done"] as? Bool == done }
                }
                let end = min(offset + pageSize, ownerRows.count)
                let value: [String: Any] = [
                    "contractVersion": contractVersion,
                    "owner": owner,
                    "rows": Array(ownerRows[offset ..< end]),
                    "nextCursor": end < ownerRows.count ? String(end) : NSNull(),
                    "isDone": end >= ownerRows.count,
                    "domainRevision": domainRevision(call, args),
                ]
                let data = try JSONSerialization.data(withJSONObject: ["status": "success", "value": value])
                let response = try XCTUnwrap(HTTPURLResponse(
                    url: try XCTUnwrap(request.url), statusCode: 200, httpVersion: nil, headerFields: nil,
                ))
                return (data, response)
            },
        )
    }

    private func loadSharedFixture<Fixture: Decodable>(_ name: String) throws -> Fixture {
        let bundle = Bundle(for: ConvexRowsTests.self)
        let url = bundle.url(forResource: name, withExtension: "json")
            ?? bundle.url(forResource: name, withExtension: "json", subdirectory: "fixtures")
        return try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: try XCTUnwrap(url)))
    }

    func testPagedReaderAssembles2150RowsAndPreservesFence() async throws {
        let reader = ConvexPagedRowReader(client: ConvexClient(deploymentURL: URL(string: "https://paged.invalid")!))
        let synthetic = (0 ..< 2_150).map { SyntheticPagedRow(id: "syn-\(String(format: "%05d", $0))", amount: Int64($0 + 1)) }
        let rows = try await reader.collect(makePage: { cursor in
            let offset = cursor.flatMap(Int.init) ?? 0
            let page = Array(synthetic[offset ..< min(offset + 250, synthetic.count)])
            let next = offset + page.count < synthetic.count ? String(offset + page.count) : nil
            return ConvexPagedRows(
                contractVersion: 1,
                owner: .victor,
                rows: page,
                nextCursor: next,
                isDone: next == nil,
                domainRevision: 7,
            )
        }, as: SyntheticPagedRow.self, by: { $0.id < $1.id })
        XCTAssertEqual(rows.count, 2_150)
        XCTAssertEqual(rows.reduce(0) { $0 + $1.amount }, 2_150 * 2_151 / 2)
        XCTAssertEqual(rows.first?.id, "syn-00000")
        XCTAssertEqual(rows.last?.id, "syn-02149")
    }

    func testPagedReaderRestartsWhenRevisionFenceChanges() async throws {
        let reader = ConvexPagedRowReader(client: ConvexClient(deploymentURL: URL(string: "https://paged.invalid")!))
        let state = LockedInt()
        let rows = try await reader.collect(makePage: { cursor in
            let call = state.increment()
            let offset = cursor.flatMap(Int.init) ?? 0
            let revision = call >= 2 ? 2.0 : 1.0
            let next = offset == 0 ? "1" : nil
            return ConvexPagedRows(contractVersion: 1, owner: .victor,
                                   rows: [SyntheticPagedRow(id: "\(call)", amount: 1)],
                                   nextCursor: next, isDone: next == nil, domainRevision: revision)
        }, as: SyntheticPagedRow.self)
        XCTAssertEqual(rows.count, 2)
        XCTAssertGreaterThanOrEqual(state.value, 4)
    }

    func testPagedReaderFailsClosedAfter200Pages() async throws {
        let reader = ConvexPagedRowReader(client: ConvexClient(deploymentURL: URL(string: "https://paged.invalid")!))
        do {
            _ = try await reader.collect(makePage: { cursor in
                let index = Int(cursor ?? "0") ?? 0
                return ConvexPagedRows(contractVersion: 1, owner: .victor, rows: [],
                                       nextCursor: String(index + 1), isDone: false, domainRevision: 1)
            }, as: SyntheticPagedRow.self)
            XCTFail("expected page ceiling")
        } catch let error as ConvexRowDecodeError {
            XCTAssertEqual(error, .pagedPageLimitExceeded)
        }
    }

    func testProductionWireGoldensUseRequestSelectedFormatAndDecodeExactly() async throws {
        let deploymentURL = try XCTUnwrap(URL(string: "https://golden.invalid"))
        let client = ConvexClient(
            deploymentURL: deploymentURL,
            requestExecutor: { request in
                try ConvexWireGoldenReplay.response(for: request)
            },
        )

        let transactions: ConvexRowEnvelope<ConvexTransactionRow> = try await client.fetchRows(
            .transactions(viewer: .victor),
            as: ConvexRowEnvelope<ConvexTransactionRow>.self,
        )
        XCTAssertFalse(transactions.complete)
        XCTAssertEqual(transactions.rows.count, 3)
        XCTAssertEqual(transactions.rows[0].txId, "synthetic-tx-0000000001")
        XCTAssertEqual(transactions.rows[0].amountCents, 1_000)

        let todos: ConvexRowEnvelope<ConvexTodoRow> = try await client.fetchRows(
            .todos(viewer: .victor),
            as: ConvexRowEnvelope<ConvexTodoRow>.self,
        )
        XCTAssertFalse(todos.complete)
        XCTAssertEqual(todos.rows.count, 3)
        XCTAssertEqual(todos.rows[0].todoId, "00000000-0000-4000-8000-000000000001")
        XCTAssertEqual(todos.rows[0].priority, 0)

        let buys: ConvexRowEnvelope<ConvexBTCBuyRow> = try await client.fetchRows(
            .btcBuys(viewer: .victor, scope: .visible),
            as: ConvexRowEnvelope<ConvexBTCBuyRow>.self,
        )
        XCTAssertFalse(buys.complete)
        XCTAssertEqual(buys.rows.count, 3)
        XCTAssertEqual(buys.rows[0].buyId, "sample-buy-0000000001")
        XCTAssertEqual(buys.rows[0].sats, 100_000)
        XCTAssertEqual(buys.rows[0].priceUsdCents, 500_000)
        XCTAssertEqual(buys.rows[0].usdCents, 500_000)
        XCTAssertNil(buys.rows[0].feeUsdCents)

        let billPays: ConvexRowEnvelope<ConvexBTCBillPayRow> = try await client.fetchRows(
            .btcBillPays(viewer: .victor, scope: .visible),
            as: ConvexRowEnvelope<ConvexBTCBillPayRow>.self,
        )
        XCTAssertFalse(billPays.complete)
        XCTAssertEqual(billPays.rows.count, 3)
        XCTAssertEqual(billPays.rows[0].billPayId, "sample-billpay-000000001")
        XCTAssertEqual(billPays.rows[0].amountUsdCents, 120_000)
        XCTAssertEqual(billPays.rows[0].btcSpentSats, 24_000_000)
        XCTAssertEqual(billPays.rows[0].btcPriceCents, 500_000)
        XCTAssertEqual(billPays.rows[0].feeUsdCents, 0)

        let accounts: ConvexRowEnvelope<ConvexBTCAccountRow> = try await client.fetchRows(
            .btcAccounts(viewer: .victor, scope: .visible),
            as: ConvexRowEnvelope<ConvexBTCAccountRow>.self,
        )
        XCTAssertFalse(accounts.complete)
        XCTAssertEqual(accounts.rows.count, 3)
        XCTAssertEqual(accounts.rows[0].key, "sample-account-01")
        XCTAssertEqual(accounts.rows[0].owner, .mason)
        XCTAssertEqual(accounts.rows[0].sats, 100_000_000)

        let budget: ConvexBudgetDocumentEnvelope = try await client.fetchRows(
            .budget(viewer: .victor),
            as: ConvexBudgetDocumentEnvelope.self,
        )
        XCTAssertTrue(budget.complete)
        let budgetDocument = try XCTUnwrap(budget.document)
        XCTAssertEqual(budgetDocument.owner, .victor)
        XCTAssertEqual(budgetDocument.month, "June 2099")
        XCTAssertEqual(budgetDocument.coinbaseOneBalanceCents, 0)
        XCTAssertEqual(budgetDocument.categories.first?.name, "Sample Category 1")
        XCTAssertEqual(budgetDocument.categories.first?.budgetCents, 400_000)
        XCTAssertEqual(budgetDocument.monthlyHistory.first?.month, "January 2099")
        XCTAssertEqual(budgetDocument.monthlyHistory.first?.savingsBps, 2_500)

    }

    func testBudgetEnvelopeRetainsSyntheticNullDocumentHandling() throws {
        let envelope: ConvexBudgetDocumentEnvelope = try decodeTaggedJSON([
            "complete": true,
            "document": NSNull(),
        ])

        XCTAssertNil(envelope.document)
        XCTAssertThrowsError(try envelope.completeDocument()) { error in
            XCTAssertEqual(error as? ConvexRowDecodeError, .missingDocument)
        }
    }

    func testClosedCatalogueRequiresScopeAndReadTokenIsAttached() throws {
        let request = ConvexRowQuery.btcBalanceDocuments(viewer: .rachel, scope: .netWorth)
        XCTAssertEqual(request.path, "tables:listBtcBalanceDocuments")
        XCTAssertEqual(request.arguments["viewer"] as? String, "rachel")
        XCTAssertEqual(request.arguments["scope"] as? String, "netWorth")

        let authenticated = ConvexClient.authenticatedArguments(
            endpoint: "api/query",
            args: request.arguments,
            syncToken: "unused-write-token",
            readToken: "test-read-token",
        )
        XCTAssertEqual(authenticated["token"] as? String, "test-read-token")
        XCTAssertNil(
            ConvexClient.authenticatedArguments(
                endpoint: "api/query",
                args: request.arguments,
                syncToken: "",
                readToken: "",
            )["token"],
        )
    }

    func testSignedTransactionMoneyAndOwnersArePreservedWithoutDouble() throws {
        let envelope: ConvexRowEnvelope<ConvexTransactionRow> = try decodeTaggedJSON([
            "complete": true,
            "rows": [
                transactionRow(owner: "victor", amount: "x8////////8="),
                transactionRow(owner: "mason", amount: "OTAAAAAAAAA="),
            ],
        ])
        let rows = try envelope.completeRows()
        let adult = try rows[0].legacyDTO()
        let child = try rows[1].legacyDTO()

        XCTAssertEqual(adult.amount, Decimal(string: "-123.45")!)
        XCTAssertEqual(adult.owner, .victor)
        XCTAssertEqual(child.amount, Decimal(string: "123.45")!)
        XCTAssertEqual(child.owner, .mason)
    }

    func testBitcoinAccountKeySurvivesTransactionProjection() throws {
        var row = transactionRow(owner: "victor", amount: "OTAAAAAAAAA=")
        row["card"] = "zeus_lightning"
        row["amountSats"] = int64("QOIBAAAAAAA=")
        row["bitcoinAccountKey"] = "zeus-mobile"

        let envelope: ConvexRowEnvelope<ConvexTransactionRow> = try decodeTaggedJSON([
            "complete": true,
            "rows": [row],
        ])
        let transaction = try XCTUnwrap(envelope.completeRows().first?.legacyDTO())

        XCTAssertEqual(transaction.card, "zeus_lightning")
        XCTAssertEqual(transaction.bitcoinAccountKey, "zeus-mobile")
        XCTAssertEqual(transaction.amountSats, 123_456)
    }

    func testFiatRowDecodesWithNilBitcoinAccountKey() throws {
        var row = transactionRow(owner: "victor", amount: "OTAAAAAAAAA=")
        row["card"] = "sofi_card"

        let envelope: ConvexRowEnvelope<ConvexTransactionRow> = try decodeTaggedJSON([
            "complete": true,
            "rows": [row],
        ])
        let transaction = try XCTUnwrap(envelope.completeRows().first?.legacyDTO())

        XCTAssertEqual(transaction.card, "sofi_card")
        XCTAssertNil(transaction.bitcoinAccountKey)
    }

    func testSatIncomeAndRevisionArePreservedThroughTransactionProjection() throws {
        var row = transactionRow(owner: "victor", amount: "KCMAAAAAAAA=")
        row["category"] = "Income"
        row["amountSats"] = int64("QOIBAAAAAAA=")
        row["updatedAtMs"] = 1_777_777_777_777

        let envelope: ConvexRowEnvelope<ConvexTransactionRow> = try decodeTaggedJSON([
            "complete": true,
            "rows": [row],
        ])
        let transaction = try XCTUnwrap(envelope.completeRows().first?.legacyDTO())

        XCTAssertEqual(transaction.amountSats, 123_456)
        XCTAssertEqual(transaction.updatedAtMs, 1_777_777_777_777)
    }

    func testUnexpectedResponseFieldsAreIgnoredButKnownFieldsStayValidated() throws {
        var row = transactionRow(owner: "victor", amount: "OTAAAAAAAAA=")
        row["spendAmount"] = int64("x8////////8=")
        row["displaySpendAmount"] = int64("OTAAAAAAAAA=")
        row["hasOppositeSpendSign"] = true
        row["futureTransactionField"] = ["nested": true]

        let envelope: ConvexRowEnvelope<ConvexTransactionRow> = try decodeTaggedJSON([
            "complete": true,
            "rows": [row],
            "futureEnvelopeField": "ignored",
        ])

        // The server's rendering projection must not replace the signed source
        // amount used by Transaction's spend semantics.
        let transaction = try XCTUnwrap(envelope.completeRows().first?.legacyDTO())
        XCTAssertEqual(transaction.amount, Decimal(string: "123.45")!)

        row["amountCents"] = "not-an-int64"
        XCTAssertThrowsError(
            try decodeTaggedJSON([
                "complete": true,
                "rows": [row],
            ]) as ConvexRowEnvelope<ConvexTransactionRow>,
        )
    }

    func testBothInt64LimitsRemainExactThroughTypedMoneyRows() throws {
        let maximum: ConvexRowEnvelope<ConvexTransactionRow> = try decodeTaggedJSON([
            "complete": true,
            "rows": [transactionRow(owner: "victor", amount: "/////////38=")],
        ])
        let minimum: ConvexRowEnvelope<ConvexTransactionRow> = try decodeTaggedJSON([
            "complete": true,
            "rows": [transactionRow(owner: "mason", amount: "AAAAAAAAAIA=")],
        ])

        let maxAmount = try maximum.completeRows()[0].legacyDTO().amount
        let minAmount = try minimum.completeRows()[0].legacyDTO().amount
        XCTAssertEqual(maxAmount, Decimal(string: "92233720368547758.07")!)
        XCTAssertEqual(minAmount, Decimal(string: "-92233720368547758.08")!)
    }

    func testValueBeyondJavaScriptSafeIntegerRemainsExactInBudgetCategory() throws {
        let envelope: ConvexBudgetDocumentEnvelope = try decodeTaggedJSON([
            "complete": true,
            "document": [
                "owner": "victor",
                "month": "2026-07",
                "coinbaseOneBalanceCents": int64("AAAAAAAAAAA="),
                "categories": [[
                    "name": "Precision",
                    "budgetCents": int64("AQAAAAAAIAA="),
                ]],
                "mtdIncomeCents": int64("AAAAAAAAAAA="),
                "ytdIncomeCents": int64("AAAAAAAAAAA="),
                "monthlyHistory": [],
                "updatedAtMs": 1_777_777_777_777,
            ],
        ])

        let document = try envelope.completeDocument()
        let budget = document.adultBudgetDTO()
        XCTAssertEqual(
            budget.categories[0].budget,
            Decimal(string: "90071992547409.93")!,
        )
        XCTAssertNil(budget.categories[0].spent, "Row budget spend must remain transaction-derived.")
        let intent = try document.categoryDeletionIntent(
            viewer: .rachel,
            trustedCurrentMonth: "2026-07",
            categoryName: "Precision",
        )
        XCTAssertEqual(intent.owner, .victor)
        XCTAssertEqual(intent.source, "budget")
        XCTAssertEqual(intent.baseUpdatedAtMs, 1_777_777_777_777)
    }

    func testUnknownOwnerAndIncompleteSnapshotAreRejected() throws {
        XCTAssertThrowsError(
            try decodeTaggedJSON([
                "complete": true,
                "rows": [transactionRow(owner: "unknown", amount: "AAAAAAAAAAA=")],
            ]) as ConvexRowEnvelope<ConvexTransactionRow>,
        )

        let incomplete: ConvexRowEnvelope<ConvexTransactionRow> = try decodeTaggedJSON([
            "complete": false,
            "rows": [],
        ])
        XCTAssertThrowsError(try incomplete.completeRows()) { error in
            XCTAssertEqual(error as? ConvexRowDecodeError, .incompleteSnapshot)
        }
    }

    func testOnlyAbsentRowAPIErrorsPermitBlobFallback() {
        XCTAssertTrue(
            ConvexError.rowAPIUnavailable(path: "tables:listTransactions").isRowAPIUnavailable,
        )
        XCTAssertTrue(
            ConvexClient.isMissingRowAPIDiagnostic(
                "Could not find public function for 'tables:listTransactions'",
            ),
        )
        XCTAssertTrue(
            ConvexClient.isMissingRowAPIDiagnostic("Table todos does not exist"),
        )
        XCTAssertFalse(
            ConvexError.unauthorized(path: "tables:listTransactions").isRowAPIUnavailable,
        )
        XCTAssertFalse(
            ConvexError.decodeFailed(
                "tables:listTransactions",
                ConvexTaggedInt64Decoder.DecodeError.malformedPayload,
            ).isRowAPIUnavailable,
        )
    }

    func testDateMonthMismatchIsRejectedRatherThanCorrected() throws {
        let envelope: ConvexRowEnvelope<ConvexTransactionRow> = try decodeTaggedJSON([
            "complete": true,
            "rows": [[
                "txId": "bad-month",
                "owner": "victor",
                "date": "2026-07-01",
                "month": "2026-06",
                "merchant": "Test",
                "amountCents": int64("AQAAAAAAAAA="),
                "category": "Other",
                "updatedAtMs": 1,
            ]],
        ])
        XCTAssertThrowsError(try envelope.completeRows()[0].legacyDTO()) { error in
            XCTAssertEqual(error as? ConvexRowDecodeError, .inconsistentMonth)
        }
    }

    func testPreFeeBillPayRowDecodesWithLegacyCreditCardPaymentDefaults() throws {
        let envelope: ConvexRowEnvelope<ConvexBTCBillPayRow> = try decodeTaggedJSON([
            "complete": true,
            "rows": [[
                "billPayId": "legacy-bill-pay",
                "owner": "victor",
                "date": "2026-08-25",
                "month": "2026-08",
                "merchant": "Card",
                "category": "Legacy category",
                "amountUsdCents": int64(value: 10_000),
                "btcSpentSats": int64(value: 100_000),
                "btcPriceCents": int64(value: 10_000_000),
                "updatedAtMs": 1_777_777_777_777,
            ]],
        ])
        let dto = try XCTUnwrap(envelope.completeRows().first).legacyDTO()
        let model = try LedgerMapper.mapBTCBillPay(dto)

        XCTAssertNil(dto.feeUsd)
        XCTAssertNil(dto.budgetEffect)
        XCTAssertEqual(model.effectiveFeeUSD, 0)
        XCTAssertEqual(try model.validatedBudgetEffect(), .creditCardPayment)
        XCTAssertEqual(model.updatedAtMs, 1_777_777_777_777)
    }

    func testTodoRowReaderRejectsCrossProfileRowsFromTheServer() async throws {
        let victorReader = try todoReader(serverRows: [[
            "todoId": "victor-private",
            "owner": "victor",
            "title": "Victor private",
            "done": false,
            "flagged": false,
            "updatedAtMs": 1_777_777_777_777,
        ]])
        let victorTodos = try await victorReader.todos(viewer: .victor)
        XCTAssertEqual(victorTodos.map(\.id), ["victor-private"])
        XCTAssertEqual(victorTodos.first?.updatedAtMs, 1_777_777_777_777)
        let cached = LedgerMapper.mapTodos(victorTodos, viewer: .victor)
        XCTAssertEqual(cached.first?.updatedAtMs, 1_777_777_777_777)
        XCTAssertTrue(cached.first?.hasServerAuthority == true)

        let crossProfileReader = try todoReader(serverRows: [[
            "todoId": "rachel-private",
            "owner": "rachel",
            "title": "Rachel private",
            "done": false,
            "flagged": false,
            "updatedAtMs": 1_777_777_777_778,
        ]])
        do {
            _ = try await crossProfileReader.todos(viewer: .victor)
            XCTFail("Cross-profile server todo was accepted")
        } catch {
            XCTAssertEqual(error as? ConvexRowDecodeError, .ownerOutOfScope)
        }
    }

    @MainActor
    func testCompleteRowOwnerScopeReconcilesOnlyTheExactTodoOwner() throws {
        let configuration = ModelConfiguration(isStoredInMemoryOnly: true)
        let container = try ModelContainer(for: TodoItem.self, configurations: configuration)
        let context = ModelContext(container)
        let service = ConvexSyncService(context: context)
        context.insert(TodoItem(
            id: "stale-victor",
            title: "Stale Victor",
            owner: .victor,
            createdBy: "mc2",
        ))
        context.insert(TodoItem(
            id: "stale-rachel",
            title: "Stale Rachel",
            owner: .rachel,
            createdBy: "app",
        ))
        try context.save()

        try service.replaceTodos(
            visibleTo: .victor,
            with: [],
            replacementOwners: Set(FamilyMember.allCases),
        )
        try context.save()

        let remaining = try context.fetch(FetchDescriptor<TodoItem>())
        XCTAssertEqual(remaining.map(\.id), ["stale-rachel"])
        XCTAssertEqual(remaining.first?.createdBy, "app")
    }

    @MainActor
    func testTodoRefreshInstallsAuthorityOnAnOfflineAppCreateWithoutReplacingItsContent() throws {
        let configuration = ModelConfiguration(isStoredInMemoryOnly: true)
        let container = try ModelContainer(for: TodoItem.self, configurations: configuration)
        let context = ModelContext(container)
        let service = ConvexSyncService(context: context)
        let local = TodoItem(
            id: "offline-create",
            title: "Local optimistic title",
            owner: .mason,
            createdBy: "app",
            hasServerAuthority: false,
        )
        context.insert(local)
        try context.save()

        let remote = TodoItem(
            id: local.id,
            title: "Server projection",
            owner: .mason,
            createdBy: "mc2",
            updatedAtMs: 1_888_888_888_888,
            hasServerAuthority: true,
        )
        try service.replaceTodos(
            visibleTo: .mason,
            with: [remote],
            replacementOwners: [.mason],
        )

        XCTAssertEqual(local.title, "Local optimistic title")
        XCTAssertEqual(local.updatedAtMs, 1_888_888_888_888)
        XCTAssertTrue(local.hasServerAuthority)
        XCTAssertEqual(local.createdBy, "app")
    }

    @MainActor
    func testTodoReplacementRejectsCrossOwnerRows() throws {
        let configuration = ModelConfiguration(isStoredInMemoryOnly: true)
        let container = try ModelContainer(for: TodoItem.self, configurations: configuration)
        let service = ConvexSyncService(context: ModelContext(container))
        let rachelTodo = TodoItem(id: "rachel", title: "Private", owner: .rachel)

        XCTAssertThrowsError(
            try service.replaceTodos(visibleTo: .victor, with: [rachelTodo]),
        ) { error in
            XCTAssertEqual(error as? ConvexRowDecodeError, .ownerOutOfScope)
        }
    }

    func testCanonicalBTCUsesOneDocumentTotalWithoutSummingAccounts() throws {
        let document = ConvexBTCBalanceDocumentRow(
            owner: .victor,
            schemaVersion: 1,
            asOf: "2026-07-16T00:00:00Z",
            accounts: [
                .init(
                    key: "coldcard",
                    label: "Multisig",
                    custody: .selfCustody,
                    sats: 100_000_000,
                    fiatCents: 1,
                ),
                .init(
                    key: "river",
                    label: "River",
                    custody: .exchange,
                    sats: 200_000_000,
                    fiatCents: 2,
                ),
            ],
            totals: .init(
                sats: 541_782_856,
                fiatCents: 35_000_000,
                exchangeSats: 141_782_856,
                selfCustodySats: 400_000_000,
            ),
            source: "btc-balance-snapshot",
            basis: "authoritative",
            confidence: "verified",
        )

        let balance = try XCTUnwrap(
            CanonicalFinancialProjection.btcBalance(documents: [document]).value,
        )
        XCTAssertEqual(balance.totalSats, 541_782_856)
        XCTAssertEqual(balance.exchangeSats, 141_782_856)
        XCTAssertEqual(balance.selfCustodySats, 400_000_000)
        XCTAssertNotEqual(
            balance.totalSats,
            document.accounts.reduce(Int64(0)) { $0 + $1.sats },
            "The authoritative document total must not be recomputed from another projection.",
        )
    }

    func testCanonicalBTCDecodesUnavailableFiatWithoutFabricatingZero() throws {
        let document: ConvexBTCBalanceDocumentRow = try decodeTaggedJSON([
            "owner": "victor",
            "schemaVersion": int64(value: 2),
            "asOf": "2026-08-01T00:00:00Z",
            "accounts": [[
                "key": "river",
                "label": "River",
                "custody": "exchange",
                "sats": int64(value: 7_426_251),
            ]],
            "totals": [
                "sats": int64(value: 7_426_251),
                "exchangeSats": int64(value: 7_426_251),
                "selfCustodySats": int64(value: 0),
            ],
        ])

        let balance = try XCTUnwrap(
            CanonicalFinancialProjection.btcBalance(documents: [document]).value,
        )
        XCTAssertEqual(balance.totalSats, 7_426_251)
        XCTAssertNil(balance.totalFiatCents)
        XCTAssertNil(balance.accounts.first?.fiatCents)
    }

    func testEmptyAndAmbiguousRequiredBTCSourceNeverBecomeZero() throws {
        XCTAssertNil(try CanonicalFinancialProjection.btcBalance(documents: []).value)

        let document = ConvexBTCBalanceDocumentRow(
            owner: .victor,
            schemaVersion: 1,
            asOf: "2026-07-16",
            accounts: [],
            totals: .init(
                sats: 0,
                fiatCents: 0,
                exchangeSats: 0,
                selfCustodySats: 0,
            ),
            source: nil,
            basis: nil,
            confidence: nil,
        )
        XCTAssertThrowsError(
            try CanonicalFinancialProjection.btcBalance(documents: [document, document]),
        ) { error in
            XCTAssertEqual(error as? ConvexRowDecodeError, .ambiguousDocument)
        }
    }

    func testServerShapedIncomeRowDecodesThroughTheRealEnvelope() throws {
        // The wire shape from tables:projectIncome exactly: ten keys, no
        // sourceKey (the server strips it and pins the absence in its own
        // tests). Decoding through the real ConvexRowEnvelope path is what
        // catches a required field the server never sends — the in-memory
        // constructor tests cannot see that class of bug.
        let envelope: ConvexRowEnvelope<ConvexIncomeRow> = try decodeTaggedJSON([
            "complete": true,
            "rows": [[
                "incomeId": "income-1",
                "owner": "victor",
                "date": "2026-07-01",
                "month": "2026-07",
                "amountCents": int64("QOIBAAAAAAA="),
                "source": "River",
                "loggedBy": nil,
                "note": nil,
                "archimedesRequestId": nil,
                "updatedAtMs": 1_777_777_777_777,
            ]],
        ])
        let row = try XCTUnwrap(envelope.completeRows().first)

        XCTAssertEqual(row.incomeId, "income-1")
        XCTAssertEqual(row.amountCents, 123_456)
        XCTAssertEqual(row.source, "River")
    }

    func testHistoricalIncomeDoesNotUseMonthlySnapshotAsYTD() throws {
        let empty = try XCTUnwrap(CanonicalFinancialProjection.income(rows: [], complete: true).value)
        // August and September history contain separate monthly totals, not YTD.
        XCTAssertNil(empty.yearToDate(forMonth: "2026-08", currentMonth: "2026-10", snapshotYTD: 100))
        XCTAssertNil(empty.yearToDate(forMonth: "2026-09", currentMonth: "2026-10", snapshotYTD: 200))
        XCTAssertEqual(empty.yearToDate(forMonth: "2026-10", currentMonth: "2026-10", snapshotYTD: 500), 500)
        let rows = ["2026-08", "2026-09"].map { month in
            ConvexIncomeRow(incomeId: month, owner: .victor, date: month + "-01", month: month,
                            amountCents: 10_000, source: "Pay", loggedBy: nil, note: nil, archimedesRequestId: nil)
        }
        let summary = try XCTUnwrap(CanonicalFinancialProjection.income(rows: rows, complete: true).value)
        XCTAssertEqual(summary.yearToDate(forMonth: "2026-08", currentMonth: "2026-10", snapshotYTD: nil), 100)
        XCTAssertEqual(summary.yearToDate(forMonth: "2026-09", currentMonth: "2026-10", snapshotYTD: nil), 200)
    }

    func testDedicatedIncomeRowsAreTheOnlyIncomeProjection() throws {
        let rows = [
            ConvexIncomeRow(
                incomeId: "income-1",
                owner: .victor,
                date: "2026-07-01",
                month: "2026-07",
                amountCents: 2_500_550,
                source: "River",
                loggedBy: nil,
                note: nil,
                archimedesRequestId: nil,
            ),
            ConvexIncomeRow(
                incomeId: "income-2",
                owner: .victor,
                date: "2026-07-15",
                month: "2026-07",
                amountCents: 988_797,
                source: "Strike",
                loggedBy: nil,
                note: nil,
                archimedesRequestId: nil,
            ),
        ]

        let summary = try XCTUnwrap(
            CanonicalFinancialProjection.income(rows: rows, complete: true).value,
        )
        XCTAssertEqual(summary.cents(forMonth: "2026-07"), 3_489_347)
        XCTAssertEqual(summary.cents(forYear: 2026), 3_489_347)
        XCTAssertEqual(summary.rows.map(\.incomeId), ["income-2", "income-1"])
        XCTAssertEqual(summary.amount(forMonth: "2026-07", emptyLedgerFallback: 1), Decimal(3_489_347) / 100)
        XCTAssertEqual(summary.amount(forMonth: "2026-08", emptyLedgerFallback: 1), 0)
        let empty = try XCTUnwrap(CanonicalFinancialProjection.income(rows: [], complete: true).value)
        XCTAssertTrue(empty.rows.isEmpty)
        XCTAssertEqual(empty.amount(forMonth: "2026-07", emptyLedgerFallback: 123), 123)
        XCTAssertNil(empty.amount(forMonth: "2026-07", emptyLedgerFallback: nil))
        XCTAssertThrowsError(try CanonicalFinancialProjection.income(rows: [], complete: false))
    }

    func testBTCBillPaysStayASeparateRequiredLedger() throws {
        let rows = (0 ..< 31).map { index in
            ConvexBTCBillPayRow(
                billPayId: "bp-\(index)",
                owner: .victor,
                date: "2026-07-01",
                month: "2026-07",
                merchant: "Mortgage",
                category: "Housing",
                amountUsdCents: index == 0 ? 2_563_375 : 1,
                btcSpentSats: 1,
                btcPriceCents: 6_578_947,
                platform: "River",
                note: nil,
                feeUsdCents: 0,
                budgetEffect: .budgetCategory,
                reference: nil,
                updatedAtMs: 1,
            )
        }
        let ledger = try XCTUnwrap(CanonicalFinancialProjection.btcBillPays(rows: rows).value)
        XCTAssertEqual(ledger.count, 31)
        XCTAssertEqual(ledger.totalUSDCents, 2_563_405)
        XCTAssertEqual(ledger.totalSpentSats, 31)
        XCTAssertNil(CanonicalFinancialProjection.btcBillPays(rows: []).value)
    }

    private func transactionRow(owner: String, amount: String) -> [String: Any] {
        [
            "txId": "\(owner)-tx",
            "owner": owner,
            "date": "2026-07-01",
            "month": "2026-07",
            "merchant": "Test",
            "amountCents": int64(amount),
            "category": "Other",
            "updatedAtMs": 1,
        ]
    }

    private func todoReader(serverRows: [[String: Any]]) throws -> ConvexRowReader {
        let client = ConvexClient(
            deploymentURL: URL(string: "https://todo-privacy.invalid")!,
            requestExecutor: { request in
                guard let url = request.url,
                      let response = HTTPURLResponse(
                          url: url,
                          statusCode: 200,
                          httpVersion: "HTTP/1.1",
                          headerFields: ["Content-Type": "application/json"],
                      )
                else { throw URLError(.badServerResponse) }
                let body = try XCTUnwrap(request.httpBody)
                let requestObject = try XCTUnwrap(JSONSerialization.jsonObject(with: body) as? [String: Any])
                let args = try XCTUnwrap(requestObject["args"] as? [String: Any])
                let done = args["done"] as? Bool ?? false
                let envelope: [String: Any] = [
                    "status": "success",
                    "value": [
                        "contractVersion": 1,
                        "owner": "victor",
                        "rows": done ? [] : serverRows,
                        "nextCursor": NSNull(),
                        "isDone": true,
                        "domainRevision": 1,
                    ],
                ]
                let data = try JSONSerialization.data(withJSONObject: envelope)
                return (data, response)
            },
        )
        return ConvexRowReader(client: client)
    }

    /// Takes an already-encoded Convex payload: base64 of eight little-endian
    /// bytes. Most fixtures are written that way deliberately, to pin the exact
    /// wire bytes rather than trusting the encoder.
    private func int64(_ payload: String) -> [String: String] {
        ["$integer": payload]
    }

    /// Encodes a numeric value into the same tagged form. Use this when the test
    /// cares about the quantity rather than the exact bytes — writing a decimal
    /// string into `int64(_:)` produces a payload the real decoder rejects.
    private func int64(value: Int64) -> [String: String] {
        ConvexTaggedInt64Encoder.encode(value)
    }

    private func decodeTaggedJSON<T: Decodable>(_ object: Any) throws -> T {
        let decoded = try ConvexTaggedInt64Decoder.decode(object)
        let data = try JSONSerialization.data(withJSONObject: decoded)
        return try JSONDecoder().decode(T.self, from: data)
    }
}

private struct SyntheticPagedRow: Decodable {
    let id: String
    let amount: Int64
}

private final class PagedRequestLog: @unchecked Sendable {
    private let lock = NSLock()
    private var entries: [[String: Any]] = []

    func append(_ args: [String: Any]) {
        lock.lock()
        entries.append(args)
        lock.unlock()
    }

    var all: [[String: Any]] {
        lock.lock()
        defer { lock.unlock() }
        return entries
    }

    var count: Int { all.count }
}

private final class LockedInt: @unchecked Sendable {
    private let lock = NSLock()
    private(set) var value = 0
    func increment() -> Int { lock.lock(); defer { lock.unlock() }; value += 1; return value }
}

/// Credential-free transport replay for the shipped request and decode boundary.
///
/// The response filename is chosen from the request's actual `format` value. A
/// production change from `convex_encoded_json` to `json` therefore replays the
/// real decimal-string capture and fails typed `Int64` decoding.
private enum ConvexWireGoldenReplay {
    private static let queryNames = [
        "tables:listTransactions": "listTransactions",
        "tables:listTodos": "listTodos",
        "tables:listBtcBuys": "listBtcBuys",
        "tables:listBtcAccounts": "listBtcAccounts",
        "tables:listBtcBillPays": "listBtcBillPays",
        "tables:getBudgetDocument": "getBudgetDocument",
    ]

    static func response(for request: URLRequest) throws -> (Data, URLResponse) {
        let bundle = Bundle(for: ConvexRowsTests.self)
        let jsonResources = jsonResources(in: bundle)
        var context = ReplayContext(
            requestURL: request.url?.absoluteString ?? "<missing>",
            bodyByteCount: request.httpBody?.count,
            hasBodyStream: request.httpBodyStream != nil,
            path: nil,
            format: nil,
            queryName: nil,
            filename: nil,
            bundlePath: bundle.bundleURL.path,
            jsonResourceNames: jsonResources.map(\.lastPathComponent),
        )

        guard let body = request.httpBody else {
            try fail("Golden request has no readable JSON body.", context: context)
        }

        let object: [String: Any]
        do {
            guard let decoded = try JSONSerialization.jsonObject(with: body) as? [String: Any] else {
                try fail("Golden request body is not a JSON object.", context: context)
            }
            object = decoded
        } catch let error as ReplayError {
            throw error
        } catch {
            try fail("Golden request body is invalid JSON: \(error).", context: context)
        }

        context.path = object["path"] as? String
        context.format = object["format"] as? String
        guard let path = context.path, let format = context.format else {
            try fail("Golden request body must contain string path and format values.", context: context)
        }

        context.queryName = queryNames[path]
        guard let queryName = context.queryName else {
            try fail("No golden capture is mapped for the request path.", context: context)
        }

        context.filename = "\(queryName).\(format).json"
        guard let filename = context.filename,
              let fixtureURL = jsonResources.first(where: { $0.lastPathComponent == filename })
        else {
            try fail("The request-selected golden fixture is absent from the test bundle.", context: context)
        }

        let data: Data
        do {
            data = try Data(contentsOf: fixtureURL)
        } catch {
            try fail("The request-selected golden fixture could not be read: \(error).", context: context)
        }

        guard let requestURL = request.url,
              let response = HTTPURLResponse(
                  url: requestURL,
                  statusCode: 200,
                  httpVersion: "HTTP/1.1",
                  headerFields: ["Content-Type": "application/json"],
              )
        else {
            try fail("Golden request has no valid URL.", context: context)
        }
        return (data, response)
    }

    private static func jsonResources(in bundle: Bundle) -> [URL] {
        guard let enumerator = FileManager.default.enumerator(
            at: bundle.bundleURL,
            includingPropertiesForKeys: [.isRegularFileKey],
            options: [.skipsHiddenFiles],
        ) else {
            return []
        }
        return enumerator.compactMap { $0 as? URL }
            .filter { $0.pathExtension == "json" }
            .sorted { $0.path < $1.path }
    }

    private static func fail(_ reason: String, context: ReplayContext) throws -> Never {
        let message = """
        Convex wire-golden replay failed: \(reason)
        requestURL=\(context.requestURL)
        httpBodyBytes=\(context.bodyByteCount.map { String($0) } ?? "<missing>")
        httpBodyStreamPresent=\(context.hasBodyStream)
        path=\(context.path ?? "<missing>")
        format=\(context.format ?? "<missing>")
        queryName=\(context.queryName ?? "<unresolved>")
        filename=\(context.filename ?? "<unresolved>")
        bundle=\(context.bundlePath)
        jsonResources=\(context.jsonResourceNames)
        """
        print(message)
        XCTFail(message)
        throw ReplayError.invalidRequest(message)
    }

    private struct ReplayContext {
        let requestURL: String
        let bodyByteCount: Int?
        let hasBodyStream: Bool
        var path: String?
        var format: String?
        var queryName: String?
        var filename: String?
        let bundlePath: String
        let jsonResourceNames: [String]
    }

    private enum ReplayError: LocalizedError {
        case invalidRequest(String)

        var errorDescription: String? {
            switch self {
            case let .invalidRequest(message): message
            }
        }
    }
}
