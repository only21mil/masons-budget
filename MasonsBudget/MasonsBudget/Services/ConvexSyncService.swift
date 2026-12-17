import Foundation
import os
import SwiftData

protocol SyncMetadataStoring: AnyObject {
    func object(forKey defaultName: String) -> Any?
    func string(forKey defaultName: String) -> String?
    func dictionary(forKey defaultName: String) -> [String: Any]?
    func set(_ value: Any?, forKey defaultName: String)
    func removeObject(forKey defaultName: String)
}

/// WindowGroup can host more than one scene while sync work is App-owned.
/// Excluding the departing ID gives the same answer whether its task cancels
/// before or after the view's onDisappear callback removes it.
@MainActor
final class ConvexSyncWindowPresence {
    private var visible: Set<UUID> = []

    var count: Int { visible.count }

    func register(_ id: UUID) { visible.insert(id) }

    @discardableResult
    func unregister(_ id: UUID) -> Bool {
        guard visible.remove(id) != nil else { return false }
        return visible.isEmpty
    }

    func hasOtherWindow(excluding id: UUID) -> Bool {
        visible.contains { $0 != id }
    }

    func subscriptionEnded(_ id: UUID, cancelShared: () -> Void) {
        if !hasOtherWindow(excluding: id) { cancelShared() }
    }

    func windowDisappeared(_ id: UUID, cancelShared: () -> Void) {
        if unregister(id) { cancelShared() }
    }
}

/// Serializes every app-initiated Convex version check and file sync.
/// Callers keep their own task, so cancelling a view's manual refresh does
/// not cancel an unrelated push that owns the next slot.
@MainActor
final class ConvexSyncExecutionGate {
    static let shared = ConvexSyncExecutionGate()

    private final class Request {
        let id: UUID
        let operation: @MainActor () async -> Void
        private var completion: CheckedContinuation<Void, Never>?

        init(id: UUID, operation: @escaping @MainActor () async -> Void, completion: CheckedContinuation<Void, Never>) {
            self.id = id
            self.operation = operation
            self.completion = completion
        }

        func resumeCaller() {
            completion?.resume()
            completion = nil
        }
    }

    private var active: Request?
    private var activeTask: Task<Void, Never>?
    private var queued: [Request] = []
    private(set) var sessionEpoch = 0
    var queuedCount: Int { queued.count }

    func withSlot(expectedEpoch: Int? = nil, _ operation: @escaping @MainActor () async -> Void) async {
        let id = UUID()
        await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                guard !Task.isCancelled, expectedEpoch.map({ $0 == sessionEpoch }) ?? true else {
                    continuation.resume()
                    return
                }
                let request = Request(id: id, operation: operation, completion: continuation)
                if active == nil {
                    start(request)
                } else {
                    queued.append(request)
                }
            }
        } onCancel: {
            Task { @MainActor [weak self] in self?.cancelRequest(id: id) }
        }
    }

    private func start(_ request: Request) {
        active = request
        activeTask = Task { @MainActor in
            if !Task.isCancelled { await request.operation() }
            finish(id: request.id)
        }
    }

    private func cancelRequest(id: UUID) {
        if let index = queued.firstIndex(where: { $0.id == id }) {
            queued.remove(at: index).resumeCaller()
        } else if active?.id == id {
            activeTask?.cancel()
            active?.resumeCaller()
        }
    }

    /// Lock and profile changes invalidate every app sync request, including
    /// manual refreshes whose view task may not have been cancelled yet.
    func invalidateSession() {
        sessionEpoch += 1
        activeTask?.cancel()
        active?.resumeCaller()
        for request in queued { request.resumeCaller() }
        queued.removeAll()
        // Keep the active slot until even a cancellation-ignoring read exits.
    }

    private func finish(id: UUID) {
        guard active?.id == id else { return }
        active?.resumeCaller()
        active = nil
        activeTask = nil
        if !queued.isEmpty {
            start(queued.removeFirst())
        }
    }
}

/// Owns one cancellable retry timer for the unlocked subscription lifetime.
/// A pushed snapshot replaces the previous one even during backoff, so the
/// due retry uses the newest server versions without another HTTP poll.
@MainActor
final class ConvexSyncRetryController {
    private struct RetryRequest {
        let deadline: TimeInterval
        let member: String
        let action: @MainActor ([String: Double]?, String) async -> Void
    }

    private struct PushRequest {
        let member: String
        let action: @MainActor ([String: Double], String) async -> Void
    }

    private var latestVersions: [String: Double]?
    private var timerTask: Task<Void, Never>?
    private var actionTask: Task<Void, Never>?
    private var queuedRetry: RetryRequest?
    private var queuedPush: PushRequest?
    private var idleWaiters: [UUID: CheckedContinuation<Void, Never>] = [:]
    var idleWaiterCount: Int { idleWaiters.count }
    private let now: () -> TimeInterval
    private let sleep: @Sendable (TimeInterval) async throws -> Void

    var isSyncRunning: Bool { actionTask != nil }

    init(
        now: @escaping () -> TimeInterval = { Date().timeIntervalSince1970 },
        sleep: @escaping @Sendable (TimeInterval) async throws -> Void = { seconds in
            try await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
        }
    ) {
        self.now = now
        self.sleep = sleep
    }

    func noteSnapshot(_ versions: [String: Double]) {
        latestVersions = versions
    }

    /// Claim the same sync slot as a retry before the caller can suspend.
    /// A push cancels a waiting timer; pushes received during an active read
    /// coalesce to the latest snapshot and run after that read completes.
    func submitPush(
        _ versions: [String: Double],
        member: String,
        action: @escaping @MainActor ([String: Double], String) async -> Void
    ) {
        latestVersions = versions
        let request = PushRequest(member: member, action: action)
        if isSyncRunning {
            queuedPush = request
            return
        }
        cancelTimer()
        runAction { await request.action(versions, request.member) }
    }

    func schedule(
        deadline: TimeInterval,
        member: String,
        action: @escaping @MainActor ([String: Double]?, String) async -> Void
    ) {
        let request = RetryRequest(deadline: deadline, member: member, action: action)
        if isSyncRunning {
            queuedRetry = request
            return
        }
        arm(request)
    }

    private func arm(_ request: RetryRequest) {
        cancelTimer()
        let delay = max(0, request.deadline - now())
        timerTask = Task { @MainActor in
            do {
                try await sleep(delay)
            } catch {
                return
            }
            guard !Task.isCancelled else { return }
            timerTask = nil
            runAction { await request.action(self.latestVersions, request.member) }
        }
    }

    private func runAction(_ action: @escaping @MainActor () async -> Void) {
        actionTask = Task { @MainActor in
            await action()
            finishAction()
        }
    }

    private func finishAction() {
        actionTask = nil
        if let queuedPush, let latestVersions {
            self.queuedPush = nil
            runAction { await queuedPush.action(latestVersions, queuedPush.member) }
        } else if let queuedRetry {
            self.queuedRetry = nil
            arm(queuedRetry)
        }
        if actionTask == nil { resumeIdleWaiters() }
    }

    /// Let an already emitted version finish applying if the stream ends
    /// normally. Cancelling the caller releases this wait immediately and
    /// cancels the owned action, even though Task.value itself is not cancellable.
    func waitForActiveSync() async {
        guard !Task.isCancelled, actionTask != nil else { return }
        let id = UUID()
        await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                if Task.isCancelled || actionTask == nil {
                    continuation.resume()
                } else {
                    idleWaiters[id] = continuation
                }
            }
        } onCancel: {
            Task { @MainActor [weak self] in self?.cancel() }
        }
    }

    private func resumeIdleWaiters() {
        let waiters = Array(idleWaiters.values)
        idleWaiters.removeAll()
        for waiter in waiters { waiter.resume() }
    }

    func cancelTimer() {
        timerTask?.cancel()
        timerTask = nil
        queuedRetry = nil
    }

    func cancel() {
        cancelTimer()
        actionTask?.cancel()
        queuedPush = nil
        latestVersions = nil
        resumeIdleWaiters()
    }
}

extension UserDefaults: SyncMetadataStoring {}

/// Monotonic fence for completed local todo writes.
///
/// A todo snapshot is only as fresh as the moment its fetch started. When a
/// local create, edit, restore or delete for a todo completes after that
/// moment, the in-flight snapshot cannot prove the todo's absence or presence,
/// and must not install its older revision on that row. Every other row is
/// reconciled normally, so a remote delete of the newest todo, or an empty
/// snapshot, still removes the server-authoritative local copies.
@MainActor
enum TodoLocalWriteFence {
    private(set) static var generation: UInt64 = 0
    /// Last completion generation per todo id. Bounded by the number of
    /// distinct todos this process has written.
    private static var completedAt: [String: UInt64] = [:]

    static func recordCompletedWrite(id: String) {
        generation &+= 1
        completedAt[id] = generation
    }

    /// True when a local write for `id` completed after `fence` was taken.
    static func completedWrite(for id: String, after fence: UInt64) -> Bool {
        (completedAt[id] ?? 0) > fence
    }

    /// Installs an accepted server revision for a local write and records the
    /// completion in the same main-actor step.
    static func installAcceptedRevision(_ revision: Double, on todo: TodoItem) {
        todo.updatedAtMs = revision
        todo.hasServerAuthority = true
        recordCompletedWrite(id: todo.id)
    }
}

@MainActor
final class ConvexSyncService {
    private let reader: ConvexDataReader
    private let context: ModelContext
    private let metadataStore: any SyncMetadataStoring
    private let now: () -> TimeInterval
    private let log = Logger(subsystem: "com.sats21m.masonsbudget", category: "ConvexSync")

    static let lastSyncKey = "mc2_last_sync"
    static let lastSyncErrorKey = "mc2_last_sync_error"
    static let syncCountKey = "mc2_sync_entity_count"
    static let selectedMemberKey = "selected_family_member"
    static let dataVersionsKey = "mc2_data_versions"

    static let failureCountKey = "mc2_sync_failure_count"
    static let nextRetryKey = "mc2_sync_next_retry"
    static let versionsMemberKey = "mc2_versions_member"
    static let failedFilesKey = "mc2_sync_failed_files"
    private var polledVersions: [String: Double]?

    /// Persisted deadline for a failed read. The subscription caller uses
    /// this to arm one retry even when the server version stays unchanged.
    var retryDeadline: TimeInterval? {
        metadataStore.object(forKey: Self.nextRetryKey) as? Double
    }

    private var syncingMember: FamilyMember?

    private var currentMember: FamilyMember { syncingMember ?? selectedMember }

    private var selectedMember: FamilyMember {
        let raw = metadataStore.string(forKey: Self.selectedMemberKey) ?? "victor"
        return FamilyMember(rawValue: raw) ?? .victor
    }

    init(
        reader: ConvexDataReader,
        context: ModelContext,
        metadataStore: any SyncMetadataStoring = UserDefaults.standard,
        now: @escaping () -> TimeInterval = { Date().timeIntervalSince1970 }
    ) {
        self.reader = reader
        self.context = context
        self.metadataStore = metadataStore
        self.now = now
    }

    /// Convenience init using the default Convex client.
    init(
        context: ModelContext,
        metadataStore: any SyncMetadataStoring = UserDefaults.standard,
        now: @escaping () -> TimeInterval = { Date().timeIntervalSince1970 }
    ) {
        reader = ConvexDataReader()
        self.context = context
        self.metadataStore = metadataStore
        self.now = now
    }

    func syncAll() async {
        log.info("Starting Convex sync")
        guard syncingMember == nil else { return }
        let member = selectedMember
        syncingMember = member
        defer { syncingMember = nil }
        let incremental = polledVersions != nil
        // Capture before reading files. A version fetched after a read could
        // acknowledge a newer payload that this device has never received.
        let versions: [String: Double]?
        if let polledVersions {
            versions = polledVersions
        } else {
            versions = try? await reader.checkVersions()
        }
        guard !Task.isCancelled, selectedMember == member else { return }
        polledVersions = nil
        let saved = metadataStore.dictionary(forKey: Self.dataVersionsKey) as? [String: Double] ?? [:]
        let sameMember = metadataStore.string(forKey: Self.versionsMemberKey) == member.rawValue
        let previouslyFailed = Set(metadataStore.object(forKey: Self.failedFilesKey) as? [String] ?? [])
        var errors: [String] = []
        var attempted: Set<String> = []
        var completed: Set<String> = []
        var totalEntities = 0

        func syncFile(_ name: String, operation: (inout [String]) async -> Int) async {
            guard !Task.isCancelled, selectedMember == member else { return }
            if incremental, sameMember, !previouslyFailed.contains(name),
               let version = versions?[name], saved[name] == version { return }
            attempted.insert(name)
            let failuresBefore = errors.count
            totalEntities += await operation(&errors)
            if failuresBefore == errors.count { completed.insert(name) }
        }

        await syncFile("todos", operation: syncTodos)
        if member.isAdult {
            await syncFile("transactions", operation: syncTransactions)
            await syncFile("budget", operation: syncBudget)
            await syncFile("btc-balance-snapshot", operation: syncBTCAccounts)
            await syncFile("son-balances", operation: syncSonBalances)
            await syncFile("bitcoin-buys", operation: syncBTCBuys)
            await syncFile("bitcoin-bill-pays", operation: syncBTCBillPays)
            await syncFile("finances", operation: syncFinances)
        } else if member.hasDedicatedChildFinanceFiles {
            await syncFile("son-balances", operation: syncSonBalances)
            await syncFile("mason-budget", operation: syncMasonBudget)
            await syncFile("mason-transactions", operation: syncMasonTransactions)
            await syncFile("mason-bitcoin-buys", operation: syncMasonBTCBuys)
            await syncFile("finances", operation: syncFinances)
        }

        guard !Task.isCancelled, selectedMember == member else { return }

        do {
            try recordNetWorthSnapshot()
        } catch {
            errors.append("Net worth snapshot")
        }
        do {
            try context.save()
        } catch {
            // No file may be acknowledged when its local save failed.
            completed.removeAll()
            errors.append("Could not save downloaded data")
        }
        guard !Task.isCancelled, selectedMember == member else { return }
        if versions == nil { errors.append("Could not check for updates") }
        guard selectedMember == member else { return }
        publishSyncResult(
            member: member,
            previous: sameMember ? saved : [:],
            remote: versions ?? [:],
            completed: completed,
            failed: attempted.subtracting(completed),
            errors: errors,
            totalEntities: totalEntities,
        )
    }

    private func publishSyncResult(
        member: FamilyMember,
        previous: [String: Double],
        remote: [String: Double],
        completed: Set<String>,
        failed: Set<String>,
        errors: [String],
        totalEntities: Int,
    ) {
        var published = Self.completedVersions(
            previous: previous,
            remote: remote,
            completed: completed,
        )
        // A successful source is loaded even when the revision probe was
        // temporarily unreachable. Store a local success marker so fresh,
        // genuinely empty data does not render as unavailable.
        for source in completed where published[source] == nil {
            published[source] = now()
        }
        metadataStore.set(member.rawValue, forKey: Self.versionsMemberKey)
        metadataStore.set(Array(failed), forKey: Self.failedFilesKey)
        if errors.isEmpty {
            metadataStore.removeObject(forKey: Self.failureCountKey)
            metadataStore.removeObject(forKey: Self.nextRetryKey)
            Self.publishSuccessfulSync(
                versions: published,
                totalEntities: totalEntities,
                timestamp: now(),
                to: metadataStore,
            )
        } else {
            Self.recordFailure(errors.joined(separator: "; "), at: now(), to: metadataStore)
            // Successful files survive a sibling failure. Publish only after save.
            metadataStore.set(published, forKey: Self.dataVersionsKey)
        }
    }

    /// Subscription-driven variant: compares a pushed versions snapshot
    /// instead of fetching one over HTTP. Shares the backoff/member guards
    /// with the event-driven `hasUpdates()`.
    func hasUpdates(remote: [String: Double]) async -> Bool {
        guard !Task.isCancelled else { return false }
        let now = now()
        let sameMember = metadataStore.string(forKey: Self.versionsMemberKey) == currentMember.rawValue
        let nextRetry = metadataStore.object(forKey: Self.nextRetryKey) as? Double ?? 0
        guard !sameMember || now >= nextRetry else { return false }
        polledVersions = remote
        let saved = metadataStore.dictionary(forKey: Self.dataVersionsKey) as? [String: Double] ?? [:]
        let files = Self.files(for: currentMember)
        return !sameMember || metadataStore.string(forKey: Self.lastSyncErrorKey) != nil
            || files.contains { remote[$0] != saved[$0] }
    }

    /// Event-driven one-shot check (foreground/profile switches) that
    /// fetches the versions over HTTP, then compares like the
    /// subscription path. Backoff is persisted because the app creates a
    /// new service per check. Explicit syncAll calls still run immediately
    /// for setup/retry.
    func hasUpdates() async -> Bool {
        let now = now()
        let member = selectedMember
        let sameMember = metadataStore.string(forKey: Self.versionsMemberKey) == member.rawValue
        let nextRetry = metadataStore.object(forKey: Self.nextRetryKey) as? Double ?? 0
        guard !sameMember || now >= nextRetry else { return false }
        do {
            let remote = try await reader.checkVersions()
            guard !Task.isCancelled, selectedMember == member else { return false }
            return await hasUpdates(remote: remote)
        } catch {
            guard !Task.isCancelled, selectedMember == member else { return false }
            if !sameMember { metadataStore.removeObject(forKey: Self.dataVersionsKey) }
            metadataStore.set(member.rawValue, forKey: Self.versionsMemberKey)
            Self.recordFailure("Updates: \(Self.syncDiagnostic(error))", at: now, to: metadataStore)
            return false
        }
    }

    static func files(for member: FamilyMember) -> Set<String> {
        if member.isAdult {
            return ["todos", "transactions", "budget", "btc-balance-snapshot", "son-balances",
                    "bitcoin-buys", "bitcoin-bill-pays", "finances"]
        }
        if member.hasDedicatedChildFinanceFiles {
            return ["todos", "son-balances", "mason-budget", "mason-transactions", "mason-bitcoin-buys", "finances"]
        }
        return ["todos"]
    }

    static func completedVersions(
        previous: [String: Double],
        remote: [String: Double],
        completed: Set<String>,
    ) -> [String: Double] {
        var result = previous
        for file in completed { result[file] = remote[file] }
        return result
    }

    static func retryDelay(failureCount: Int) -> TimeInterval {
        min(300, 15 * pow(2, Double(min(max(failureCount - 1, 0), 5))))
    }

    static func recordFailure(_ message: String, at now: TimeInterval, to store: any SyncMetadataStoring) {
        let count = min((store.object(forKey: failureCountKey) as? Int ?? 0) + 1, 6)
        store.set(count, forKey: failureCountKey)
        store.set(now + retryDelay(failureCount: count), forKey: nextRetryKey)
        store.set(message, forKey: lastSyncErrorKey)
    }

    static func syncDiagnostic(_ error: Error) -> String {
        if let convex = error as? ConvexError {
            switch convex {
            case .offTailnetOrUnreachable: return "OFF_TAILNET"
            case .offline: return "OFFLINE"
            default: break
            }
            if convex.isReadTokenInvalid { return "READ_TOKEN_INVALID" }
            if convex.isConfigMissing { return "CONFIG_MISSING" }
        }
        return "UNAVAILABLE"
    }

    static func publishSuccessfulSync(
        versions: [String: Double],
        totalEntities: Int,
        timestamp: TimeInterval,
        to store: any SyncMetadataStoring,
    ) {
        store.set(timestamp, forKey: lastSyncKey)
        store.set(totalEntities, forKey: syncCountKey)
        store.removeObject(forKey: lastSyncErrorKey)
        // Completion marker. Do not add writes after this line.
        store.set(versions, forKey: dataVersionsKey)
    }

    // MARK: - Individual sync methods

    /// A cancelled retry or a changed profile must not apply a response
    /// that arrived after the view stopped owning this sync.
    private func checkSyncActive() throws {
        try Task.checkCancellation()
        guard selectedMember == syncingMember else { throw CancellationError() }
    }

    private func syncTransactions(_ errors: inout [String]) async -> Int {
        do {
            let batch = try await reader.readTransactions(viewer: currentMember)
            try checkSyncActive()
            let models = LedgerMapper.mapTransactions(batch.value)
            let owners = batch.replacementOwners.map { Array($0) } ?? [.victor, .rachel]
            try replaceTransactions(
                ownedBy: owners,
                with: models,
                rowAuthoritative: batch.isRowAuthoritative,
            )
            return models.count
        } catch {
            log.error("Transactions sync failed: \(error.localizedDescription)")
            errors.append("Transactions: \(Self.syncDiagnostic(error))")
            return 0
        }
    }

    private func syncBudget(_ errors: inout [String]) async -> Int {
        do {
            let dto = try await reader.readBudget(viewer: currentMember)
            try checkSyncActive()
            let currentSnapshot = LedgerMapper.mapBudgetSnapshot(dto)
            let historicalSnapshots = LedgerMapper.mapMonthlyHistory(dto.monthlyHistory)
            let categories = LedgerMapper.mapBudgetCategories(dto.categories)
            try replaceBudgetData(forOwner: .victor, snapshots: [currentSnapshot] + historicalSnapshots, categories: categories)

            let incomeTransactions = LedgerMapper.mapPaychecksToTransactions(dto.income?.paychecks)
            try replaceIncomeTransactions(forOwner: .victor, with: incomeTransactions)

            return 1 + historicalSnapshots.count + categories.count + incomeTransactions.count
        } catch {
            log.error("Budget sync failed: \(error.localizedDescription)")
            errors.append("Budget: \(Self.syncDiagnostic(error))")
            return 0
        }
    }

    private func syncBTCAccounts(_ errors: inout [String]) async -> Int {
        do {
            let rows = try await reader.readBalanceAccounts(viewer: currentMember)
            try checkSyncActive()
            let accounts = rows.map { $0.model() }
            try replaceBTCAccounts(ownedBy: [.victor, .rachel], with: accounts)
            return accounts.count
        } catch {
            log.error("BTC accounts sync failed: \(error.localizedDescription)")
            errors.append("BTC accounts: \(Self.syncDiagnostic(error))")
            return 0
        }
    }

    private func syncBTCBuys(_ errors: inout [String]) async -> Int {
        do {
            let batch = try await reader.readBTCBuys(viewer: currentMember)
            try checkSyncActive()
            let models = try batch.value.map { try LedgerMapper.mapBTCBuy($0) }
            try replaceBTCBuys(
                ownedBy: [.victor, .rachel],
                with: models,
                rowAuthoritative: batch.isRowAuthoritative,
            )
            return models.count
        } catch {
            log.error("BTC buys sync failed: \(error.localizedDescription)")
            errors.append("BTC buys: \(Self.syncDiagnostic(error))")
            return 0
        }
    }

    private func syncBTCBillPays(_ errors: inout [String]) async -> Int {
        do {
            let dtos = try await reader.readBTCBillPays(viewer: currentMember)
            try checkSyncActive()
            let models = try dtos.map { try LedgerMapper.mapBTCBillPay($0) }
            try replaceBTCBillPays(ownedBy: [.victor, .rachel], with: models)
            return models.count
        } catch {
            log.error("BTC bill pays sync failed: \(error.localizedDescription)")
            errors.append("BTC bill pays: \(Self.syncDiagnostic(error))")
            return 0
        }
    }

    private func syncTodos(_ errors: inout [String]) async -> Int {
        do {
            // Taken before the request leaves: any local write that completes
            // while this snapshot is in flight is newer than the snapshot.
            let fetchFence = TodoLocalWriteFence.generation
            let batch = try await reader.readTodos(viewer: currentMember)
            try checkSyncActive()
            let models = LedgerMapper.mapTodos(batch.value, viewer: currentMember)
            try replaceTodos(
                visibleTo: currentMember,
                with: models,
                replacementOwners: batch.replacementOwners,
                fetchFence: fetchFence,
            )
            return models.count
        } catch {
            log.error("Todos sync failed: \(error.localizedDescription)")
            errors.append("Todos: \(Self.syncDiagnostic(error))")
            return 0
        }
    }

    private func syncFinances(_ errors: inout [String]) async -> Int {
        do {
            let dto = try await reader.readFinances(viewer: currentMember)
            try checkSyncActive()
            let accounts = LedgerMapper.mapFinances(dto, owner: currentMember)
            try replaceHoldingAccounts(visibleTo: currentMember, with: accounts)
            return accounts.count
        } catch {
            log.error("Finances sync failed: \(error.localizedDescription)")
            errors.append("Finances: \(Self.syncDiagnostic(error))")
            return 0
        }
    }

    private func syncSonBalances(_ errors: inout [String]) async -> Int {
        do {
            let rows = try await reader.readBalanceAccounts(viewer: currentMember, owner: .mason)
            try checkSyncActive()
            let accounts = rows.map { $0.model() }
            try replaceBTCAccounts(ownedBy: [.mason], with: accounts)
            return accounts.count
        } catch {
            log.error("Son balances sync failed: \(error.localizedDescription)")
            errors.append("Son balances: \(Self.syncDiagnostic(error))")
            return 0
        }
    }

    private func syncMasonBudget(_ errors: inout [String]) async -> Int {
        do {
            let dto = try await reader.readMasonBudget(viewer: currentMember)
            try checkSyncActive()
            let categories = LedgerMapper.mapBudgetCategories(dto.categories, owner: .mason)
            let snapshot = makeMasonSnapshot(from: dto)

            try replaceBudgetData(forOwner: .mason, snapshots: [snapshot], categories: categories)
            return 1 + categories.count
        } catch {
            log.error("Mason budget sync failed: \(error.localizedDescription)")
            errors.append("Mason budget: \(Self.syncDiagnostic(error))")
            return 0
        }
    }

    /// Build Mason's monthly snapshot. Prefers a real `income` block (e.g., River
    /// direct-deposit paychecks) when present; falls back to the legacy
    /// `allowance` field for kids who don't have real income yet.
    private func makeMasonSnapshot(from dto: LegacyMasonBudgetDTO) -> MonthlyBudgetSnapshot {
        let masonKey = "mason:\(dto.month)"
        if let income = dto.income, let weeklyGross = income.weeklyGross, weeklyGross > 0 {
            let monthly = income.monthlyGross ?? (weeklyGross * Decimal(52) / Decimal(12))
            let actualIncome = LedgerMapper.actualIncomeTotals(income: income, budgetMonth: dto.month)
            return MonthlyBudgetSnapshot(
                monthKey: masonKey,
                weeklyGross: weeklyGross,
                weeklyStrike: income.weeklyStrike ?? 0,
                weeklyRiver: income.weeklyRiver ?? 0,
                monthlyGross: monthly,
                mtdIncome: actualIncome.mtd,
                ytdIncome: actualIncome.ytd,
                payFrequency: income.payFrequency ?? "weekly",
                strategyNote: nil,
            )
        }

        let weeklyAllowance = dto.allowance?.weekly ?? 0
        return MonthlyBudgetSnapshot(
            monthKey: masonKey,
            weeklyGross: weeklyAllowance,
            monthlyGross: weeklyAllowance * 4,
            mtdIncome: weeklyAllowance * 4,
            ytdIncome: weeklyAllowance * 4,
            strategyNote: "Allowance: $\(weeklyAllowance)/week from \(dto.allowance?.source ?? "Parents")",
        )
    }

    private func syncMasonTransactions(_ errors: inout [String]) async -> Int {
        do {
            let dtos = try await reader.readMasonTransactions(viewer: currentMember)
            try checkSyncActive()
            let models = LedgerMapper.mapTransactions(dtos, owner: .mason)
            try replaceTransactions(ownedBy: [.mason], with: models)
            return models.count
        } catch {
            log.error("Mason transactions sync failed: \(error.localizedDescription)")
            errors.append("Mason transactions: \(Self.syncDiagnostic(error))")
            return 0
        }
    }

    private func syncMasonBTCBuys(_ errors: inout [String]) async -> Int {
        do {
            let batch = try await reader.readMasonBTCBuys(viewer: currentMember)
            try checkSyncActive()
            let models = try batch.value.map { try LedgerMapper.mapBTCBuy($0, owner: .mason) }
            try replaceBTCBuys(
                ownedBy: [.mason],
                with: models,
                rowAuthoritative: batch.isRowAuthoritative,
            )
            return models.count
        } catch {
            log.error("Mason BTC buys sync failed: \(error.localizedDescription)")
            errors.append("Mason BTC buys: \(Self.syncDiagnostic(error))")
            return 0
        }
    }

    func recordNetWorthSnapshot() throws {
            // Only record one snapshot per day per canonical ledger owner to avoid unbounded growth
            let cal = Calendar.current
            let existing = try context.fetch(FetchDescriptor<NetWorthSnapshot>())
            let todaySnapshots = existing.filter {
                $0.ownerMember == currentMember.ledgerOwner && cal.isDateInToday($0.date)
            }
            // Remove today's stale snapshots — we'll replace with fresh data
            for old in todaySnapshots {
                context.delete(old)
            }

            // Prune snapshots older than 90 days to keep storage bounded
            let cutoff = cal.date(byAdding: .day, value: -90, to: Date()) ?? Date()
            for old in existing.filter({ $0.date < cutoff }) {
                context.delete(old)
            }

            let btcAccounts = try context.fetch(FetchDescriptor<BTCAccount>())
            let holdingAccounts = try context.fetch(FetchDescriptor<HoldingAccount>())

            let btcValue = btcAccounts
                .filter { currentMember.sharesNetWorth(with: $0.ownerMember) }
                .reduce(Decimal(0)) { $0 + $1.usdValue() }
            let vooPrice = StockPriceService.vooPrice
            let ibitPrice = StockPriceService.ibitPrice
            let holdingsValue = holdingAccounts
                .filter { currentMember.sharesNetWorth(with: $0.ownerMember) }
                .reduce(Decimal(0)) { $0 + $1.liveValue(vooPrice: vooPrice, ibitPrice: ibitPrice) }

            let snapshot = NetWorthSnapshot(
                totalValue: btcValue + holdingsValue,
                btcValue: btcValue,
                holdingsValue: holdingsValue,
                owner: currentMember.ledgerOwner,
            )
            context.insert(snapshot)
    }

    private func replaceBudgetData(forOwner owner: FamilyMember, snapshots: [MonthlyBudgetSnapshot], categories: [BudgetCategory]) throws {
        let existingSnapshots = try context.fetch(FetchDescriptor<MonthlyBudgetSnapshot>())
        let existingCats = try context.fetch(FetchDescriptor<BudgetCategory>())

        // Snapshots: keyed by unique monthKey. Index ALL existing rows so an insert
        // can never collide with an out-of-scope monthKey.
        let prefix = owner == .victor ? "" : "\(owner.rawValue):"
        let remoteSnapshotKeys = Set(snapshots.map(\.monthKey))
        var existingSnapshotByKey: [String: MonthlyBudgetSnapshot] = [:]
        for s in existingSnapshots {
            existingSnapshotByKey[s.monthKey] = s
        }
        for s in existingSnapshots {
            let isOwned = owner == .victor ? !s.monthKey.contains(":") : s.monthKey.hasPrefix(prefix)
            guard isOwned else { continue }
            guard !remoteSnapshotKeys.contains(s.monthKey) else { continue }
            context.delete(s)
        }
        for snapshot in snapshots {
            if let local = existingSnapshotByKey[snapshot.monthKey] {
                updateMonthlyBudgetSnapshot(local, from: snapshot)
            } else {
                context.insert(snapshot)
            }
        }

        // Categories: keyed by unique name. Index ALL existing rows so an insert
        // can never collide with an out-of-scope name.
        let remoteCatKeys = Set(categories.map(\.name))
        var existingCatByKey: [String: BudgetCategory] = [:]
        for cat in existingCats {
            existingCatByKey[cat.name] = cat
        }
        for cat in existingCats where cat.owner == owner.rawValue {
            guard !remoteCatKeys.contains(cat.name) else { continue }
            context.delete(cat)
        }
        for cat in categories {
            if let local = existingCatByKey[cat.name] {
                updateBudgetCategory(local, from: cat)
            } else {
                context.insert(cat)
            }
        }
    }

    private func updateMonthlyBudgetSnapshot(_ local: MonthlyBudgetSnapshot, from remote: MonthlyBudgetSnapshot) {
        local.coinbaseOneBalance = remote.coinbaseOneBalance
        local.weeklyGross = remote.weeklyGross
        local.weeklyStrike = remote.weeklyStrike
        local.weeklyRiver = remote.weeklyRiver
        local.monthlyGross = remote.monthlyGross
        local.mtdIncome = remote.mtdIncome
        local.ytdIncome = remote.ytdIncome
        local.payFrequency = remote.payFrequency
        local.strategyNote = remote.strategyNote
        local.lastUpdated = remote.lastUpdated
    }

    private func updateBudgetCategory(_ local: BudgetCategory, from remote: BudgetCategory) {
        local.icon = remote.icon
        local.monthlyBudget = remote.monthlyBudget
        local.sortOrder = remote.sortOrder
        local.isIncome = remote.isIncome
        local.owner = remote.owner
    }

    private func replaceBTCAccounts(ownedBy owners: [FamilyMember], with accounts: [BTCAccount]) throws {
        let existing = try context.fetch(FetchDescriptor<BTCAccount>())

        let remoteKeys = Set(accounts.map(\.identity))
        var existingByKey: [String: BTCAccount] = [:]
        for account in existing {
            if account.identity.isEmpty {
                account.identity = BTCAccount.identity(owner: account.ownerMember, key: account.key)
            }
            existingByKey[account.identity] = account
        }

        for account in existing where owners.contains(account.ownerMember) {
            guard !remoteKeys.contains(account.identity) else { continue }
            context.delete(account)
        }

        for account in accounts {
            if let local = existingByKey[account.identity] {
                updateBTCAccount(local, from: account)
            } else {
                context.insert(account)
            }
        }
    }

    private func updateBTCAccount(_ local: BTCAccount, from remote: BTCAccount) {
        local.label = remote.label
        local.custody = remote.custody
        local.btc = remote.btc
        local.fiat = remote.fiat
        local.owner = remote.owner
        local.identity = BTCAccount.identity(owner: remote.ownerMember, key: local.key)
        local.lastUpdated = remote.lastUpdated
    }

    func replaceTransactions(
        ownedBy owners: [FamilyMember],
        with transactions: [Transaction],
        rowAuthoritative: Bool = false,
    ) throws {
        let existing = try context.fetch(FetchDescriptor<Transaction>())

        let remoteIds = Set(transactions.map(\.id))
        var existingById: [String: Transaction] = [:]
        for transaction in existing {
            existingById[transaction.id] = transaction
        }

        for transaction in existing where owners.contains(transaction.ownerMember) && transaction.createdBy == "mc2" {
            // Budget paychecks have their own file/version and replacement pass.
            // A transactions-only refresh must not remove unchanged income.
            guard transaction.sourceFile != "budget.json" else { continue }
            guard !remoteIds.contains(transaction.id) else { continue }
            context.delete(transaction)
        }

        // Retry actions are intentionally in-memory. The source marker makes
        // their failure durable: after a complete authoritative row read, remove
        // only retry-pending app rows the server still does not contain. Active
        // attempts clear the marker before network I/O, so sync cannot reap an
        // in-flight optimistic row.
        if rowAuthoritative {
            for transaction in existing where owners.contains(transaction.ownerMember)
                && transaction.createdBy == "app"
                && transaction.sourceFile == Transaction.pendingRowWriteSource
            {
                guard !AppWriteSyncService.hasLiveOptimisticTransaction(transaction.id) else {
                    continue
                }
                guard !remoteIds.contains(transaction.id) else { continue }
                context.delete(transaction)
            }
        }

        for transaction in transactions {
            if let local = existingById[transaction.id] {
                updateTransaction(local, from: transaction)
            } else {
                context.insert(transaction)
            }
        }
    }

    private func updateTransaction(_ local: Transaction, from remote: Transaction) {
        let preservesLocalImportProvenance = local.createdBy == "csv_import"
            || local.createdBy == "voice"
        local.date = remote.date
        local.merchant = remote.merchant
        local.amount = remote.amount
        local.category = remote.category
        local.amountSats = remote.amountSats
        local.enteredInBitcoin = remote.enteredInBitcoin
        local.card = remote.card
        local.bitcoinAccountKey = remote.bitcoinAccountKey
        local.note = remote.note
        local.owner = remote.owner
        if !preservesLocalImportProvenance {
            local.createdBy = remote.createdBy
        }
        local.createdAt = remote.createdAt
        if !preservesLocalImportProvenance {
            local.sourceFile = remote.sourceFile
        }
        local.updatedAtMs = remote.updatedAtMs
    }

    private func replaceBTCBuys(
        ownedBy owners: [FamilyMember],
        with buys: [BTCBuy],
        rowAuthoritative: Bool = false,
    ) throws {
        let existing = try context.fetch(FetchDescriptor<BTCBuy>())

        let remoteIds = Set(buys.map(\.id))
        var existingById: [String: BTCBuy] = [:]
        for buy in existing {
            existingById[buy.id] = buy
        }

        for buy in existing {
            guard let member = buy.ownerMember, owners.contains(member) else { continue }
            guard !remoteIds.contains(buy.id) else { continue }
            // App-logged buys are exempt from the sweep only while the read is
            // not row-authoritative: a blob or degraded read cannot prove
            // absence. A complete authoritative row read does, so a
            // server-absent app-logged buy is a rejected write or a dead
            // optimistic row and is reaped instead of surviving every sync.
            let exemptFromSweep = buy.loggedBy == "app" && !rowAuthoritative
            guard !exemptFromSweep else { continue }
            context.delete(buy)
        }

        for buy in buys {
            if let local = existingById[buy.id] {
                updateBTCBuy(local, from: buy)
            } else {
                context.insert(buy)
            }
        }
    }

    private func updateBTCBuy(_ local: BTCBuy, from remote: BTCBuy) {
        local.date = remote.date
        local.source = remote.source
        local.accountKey = remote.accountKey
        local.amountBTC = remote.amountBTC
        local.amountSats = remote.amountSats
        local.priceUSD = remote.priceUSD
        local.usd = remote.usd
        local.feeUsdCents = remote.feeUsdCents
        local.note = remote.note
        local.status = remote.status
        local.costBasisStatus = remote.costBasisStatus
        local.loggedBy = remote.loggedBy
        local.archimedesRequestId = remote.archimedesRequestId
        local.owner = remote.owner
        local.updatedAtMs = remote.updatedAtMs
    }

    private func replaceBTCBillPays(ownedBy owners: [FamilyMember], with billPays: [BTCBillPay]) throws {
        let existing = try context.fetch(FetchDescriptor<BTCBillPay>())

        let remoteIds = Set(billPays.map(\.id))
        var existingById: [String: BTCBillPay] = [:]
        for billPay in existing {
            existingById[billPay.id] = billPay
        }

        for billPay in existing where owners.contains(billPay.ownerMember) {
            guard !remoteIds.contains(billPay.id) else { continue }
            context.delete(billPay)
        }

        for billPay in billPays {
            if let local = existingById[billPay.id] {
                updateBTCBillPay(local, from: billPay)
            } else {
                context.insert(billPay)
            }
        }
    }

    private func updateBTCBillPay(_ local: BTCBillPay, from remote: BTCBillPay) {
        local.date = remote.date
        local.merchant = remote.merchant
        local.category = remote.category
        local.amountUSD = remote.amountUSD
        local.btcSpent = remote.btcSpent
        local.btcPrice = remote.btcPrice
        local.feeUSD = remote.feeUSD
        local.budgetEffect = remote.budgetEffect
        local.platform = remote.platform
        local.note = remote.note
        local.reference = remote.reference
        local.owner = remote.owner
        local.updatedAtMs = remote.updatedAtMs
    }

    // MARK: - LWW tie-break policy (single statement of record)
    //
    // Every reconciler resolves ties the same way; do not invent a local
    // variant in a new updater:
    //   * Content lane (Date `updatedAt`): strict `>`. On an exact tie the
    //     local row stays — a sync must never rewrite a row it cannot prove
    //     newer. The server's `listTodos` ordering prefers the
    //     lexicographically larger todoId on equal `updatedAtMs`, but that is
    //     a read-stability rule, not a write rule, and does not license
    //     content churn on ties.
    //   * Revision lane (`updatedAtMs`): non-strict `>=`. An equal revision
    //     still proves the authoritative row's identity, so installing it
    //     (with `hasServerAuthority`) is correct even though content is
    //     untouched.
    private static func installTodoRevision(_ local: TodoItem, revision: Double?) {
        if let revision,
           local.updatedAtMs == nil || revision >= (local.updatedAtMs ?? -1)
        {
            local.updatedAtMs = revision
            local.hasServerAuthority = true
        }
    }

    /// - Parameter fetchFence: `TodoLocalWriteFence.generation` read before the
    ///   snapshot was requested. Nil treats the snapshot as fetched now.
    func replaceTodos(
        visibleTo viewer: FamilyMember,
        with remoteTodos: [TodoItem],
        replacementOwners: Set<FamilyMember>? = nil,
        fetchFence: UInt64? = nil,
    ) throws {
        guard remoteTodos.allSatisfy({ viewer.canAccessTodo(ownedBy: $0.ownerMember) }) else {
            throw ConvexRowDecodeError.ownerOutOfScope
        }
        let existing = try context.fetch(FetchDescriptor<TodoItem>())
        let exactOwnerExisting = existing.filter { viewer.canAccessTodo(ownedBy: $0.ownerMember) }

        // A complete row snapshot explicitly names its replacement scope, even
        // when one owner currently has zero rows. Legacy payloads can only prove
        // absence for owners actually present in the payload. App-created and
        // other-profile todos are untouched in either mode.
        let requestedOwners = replacementOwners ?? Set(remoteTodos.map(\.ownerMember))
        let remoteOwners = requestedOwners.intersection([viewer])
        // `mc2` is persisted provenance from the legacy import, not a live system name.
        let scopedLegacyImports = exactOwnerExisting.filter {
            $0.createdBy == "mc2" && remoteOwners.contains($0.ownerMember)
        }
        let scopedAuthoritativeApp = exactOwnerExisting.filter {
            $0.createdBy == "app" && $0.hasServerAuthority && remoteOwners.contains($0.ownerMember)
        }
        // Full id index across ALL existing rows so an insert can never collide with an
        // existing @Attribute(.unique) id (app-created or out-of-scope owner).
        let existingById = Dictionary(existing.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        let remoteById = Dictionary(remoteTodos.map { ($0.id, $0) }, uniquingKeysWith: { a, _ in a })
        let fence = fetchFence ?? TodoLocalWriteFence.generation
        // A local write that completed after the fetch started is newer than
        // this snapshot for that one todo. Freshness is per row, never
        // inferred from the snapshot's largest revision.
        func writtenAfterFetch(_ id: String) -> Bool {
            TodoLocalWriteFence.completedWrite(for: id, after: fence)
        }
        // A todo the user just deleted is removed locally immediately and its
        // remote delete starts immediately. Do not resurrect it if a sync lands
        // while that delete is still in flight. Same-actor (@MainActor) read.
        let pendingDeleteID = TaskUndoStore.shared.pending?.id
        let inFlightDeleteIDs = TaskUndoStore.shared.inFlightDeleteIDs
        let pendingDeleteIDs: Set<String> = pendingDeleteID.map { [$0] } ?? []
        let deletingIDs = inFlightDeleteIDs.union(pendingDeleteIDs)

        for remote in remoteTodos {
            if inFlightDeleteIDs.contains(remote.id) {
                if let local = existingById[remote.id] {
                    context.delete(local)
                }
                continue
            }
            if let local = existingById[remote.id] {
                guard viewer.canAccessTodo(ownedBy: local.ownerMember) else {
                    log.warning("Skipping imported todo \(remote.id): id belongs to another profile")
                    continue
                }
                // Keep optimistic app content, but let the matching authoritative
                // row install its exact revision. Without this, an accepted create
                // stays revisionless forever and every later edit must fail closed.
                if local.createdBy == "app" {
                    guard local.ownerMember == remote.ownerMember else {
                        log.warning("Skipping imported todo \(remote.id): id belongs to another profile")
                        continue
                    }
                    if !local.hasServerAuthority {
                        // An accepted local write whose revision readback has
                        // not landed must not adopt the stale snapshot revision.
                        if !writtenAfterFetch(local.id) {
                            Self.installTodoRevision(local, revision: remote.updatedAtMs)
                        }
                        continue
                    }
                    // Strict server-revision order: an older in-flight
                    // snapshot never overwrites a newer local edit.
                    guard let remoteRevision = remote.updatedAtMs,
                          remoteRevision > (local.updatedAtMs ?? -1)
                    else { continue }
                    local.title = remote.title
                    local.project = remote.project
                    local.lane = remote.lane
                    local.area = remote.area
                    local.notes = remote.notes
                    local.dueDate = remote.dueDate
                    local.priority = remote.priority
                    local.isFlagged = remote.isFlagged
                    local.isDone = remote.isDone
                    local.owner = remote.owner
                    local.createdAt = remote.createdAt
                    local.updatedAt = remote.updatedAt
                    local.completedAt = remote.completedAt
                    local.sourceFile = remote.sourceFile
                    Self.installTodoRevision(local, revision: remoteRevision)
                    continue
                }
                guard local.createdBy == "mc2" else {
                    log.warning("Skipping imported todo \(remote.id): id already owned by another source")
                    continue
                }
                guard !writtenAfterFetch(local.id) else { continue }
                // Content lane: strict `>` — see the tie-break policy above.
                if remote.updatedAt > local.updatedAt {
                    local.title = remote.title
                    local.project = remote.project
                    local.lane = remote.lane
                    local.area = remote.area
                    local.notes = remote.notes
                    local.dueDate = remote.dueDate
                    local.priority = remote.priority
                    local.isFlagged = remote.isFlagged
                    local.isDone = remote.isDone
                    local.owner = remote.owner
                    local.createdAt = remote.createdAt
                    local.updatedAt = remote.updatedAt
                    local.completedAt = remote.completedAt
                    local.sourceFile = remote.sourceFile
                    local.createdBy = "mc2"
                }
                Self.installTodoRevision(local, revision: remote.updatedAtMs)
            } else if !deletingIDs.contains(remote.id), !writtenAfterFetch(remote.id) {
                // A delete that completed after the fetch started outranks the
                // stale snapshot that still lists the todo.
                context.insert(remote)
            }
        }

        for local in scopedLegacyImports where remoteById[local.id] == nil && !deletingIDs.contains(local.id) && !writtenAfterFetch(local.id) {
            context.delete(local)
        }
        for local in scopedAuthoritativeApp
            where remoteById[local.id] == nil && !deletingIDs.contains(local.id) && !writtenAfterFetch(local.id)
        {
            context.delete(local)
        }
    }

    func replaceIncomeTransactions(forOwner owner: FamilyMember, with transactions: [Transaction]) throws {
        let existing = try context.fetch(FetchDescriptor<Transaction>())

        let remoteIds = Set(transactions.map(\.id))
        var existingById: [String: Transaction] = [:]
        for tx in existing {
            existingById[tx.id] = tx
        }

        // Budget sync owns only paycheck-derived rows. Row-API transactions
        // also arrive as createdBy=mc2, but belong to transactions.json and
        // must survive the syncTransactions -> syncBudget sequence.
        for tx in existing where tx.ownerMember == owner
            && tx.category == "Income"
            && tx.createdBy == "mc2"
            && tx.sourceFile == "budget.json"
        {
            guard !remoteIds.contains(tx.id) else { continue }
            context.delete(tx)
        }

        for tx in transactions {
            if let local = existingById[tx.id] {
                updateTransaction(local, from: tx)
            } else {
                context.insert(tx)
            }
        }
    }

    private func replaceHoldingAccounts(visibleTo viewer: FamilyMember, with accounts: [HoldingAccount]) throws {
        let existing = try context.fetch(FetchDescriptor<HoldingAccount>())

        let remoteNames = Set(accounts.map(\.name))
        var existingByName: [String: HoldingAccount] = [:]
        for account in existing {
            existingByName[account.name] = account
        }

        for account in existing where viewer.canSee(dataOwnedBy: account.ownerMember) {
            guard !remoteNames.contains(account.name) else { continue }
            context.delete(account)
        }

        for account in accounts {
            if let local = existingByName[account.name] {
                // Update the existing (uniquely-named) parent in place. The remote
                // parent object is discarded; only its freshly-built cascade children
                // are reparented onto the local row. Holding / HoldingLot carry no
                // unique attribute, so delete+reinsert of children is collision-safe.
                updateHoldingAccount(local, from: account)
            } else {
                // Brand-new account: its cascade children come with it.
                context.insert(account)
            }
        }
    }

    private func updateHoldingAccount(_ local: HoldingAccount, from remote: HoldingAccount) {
        local.provider = remote.provider
        local.owner = remote.owner
        local.totalValue = remote.totalValue
        local.weeklyContribution = remote.weeklyContribution
        local.lastUpdated = remote.lastUpdated

        // Update children in place by holding name instead of delete+reinserting
        // the whole cascade on every sync: no row churn, and references held by
        // anything observing the old children stay valid. Holdings carry a name
        // inside the account; lots have no stable key, so a holding's lots are
        // replaced only when they actually differ.
        var localByName: [String: Holding] = [:]
        for holding in local.holdings {
            localByName[holding.name] = holding
        }
        var matchedNames = Set<String>()
        for remoteHolding in remote.holdings {
            if let existing = localByName[remoteHolding.name] {
                matchedNames.insert(remoteHolding.name)
                existing.category = remoteHolding.category
                existing.ticker = remoteHolding.ticker
                existing.value = remoteHolding.value
                existing.costBasis = remoteHolding.costBasis
                existing.gainPct = remoteHolding.gainPct
                existing.shares = remoteHolding.shares
                existing.avgCost = remoteHolding.avgCost
                existing.currentPricePerShare = remoteHolding.currentPricePerShare
                existing.isProxy = remoteHolding.isProxy
                existing.proxyNote = remoteHolding.proxyNote
                if !lotsMatch(existing.lots, remoteHolding.lots) {
                    for lot in existing.lots {
                        context.delete(lot)
                    }
                    existing.lots = remoteHolding.lots
                }
            } else {
                // Brand-new holding from the remote snapshot: its cascade
                // lots come with it, exactly like the parent insert path.
                local.holdings.append(remoteHolding)
            }
        }
        for name in localByName.keys where !matchedNames.contains(name) {
            if let removed = localByName[name] {
                context.delete(removed)
            }
        }
    }

    private func lotsMatch(_ local: [HoldingLot], _ remote: [HoldingLot]) -> Bool {
        guard local.count == remote.count else { return false }
        for (x, y) in zip(local, remote) {
            if x.date != y.date
                || x.type != y.type
                || x.pricePerShare != y.pricePerShare
                || x.shares != y.shares
                || x.amountInvested != y.amountInvested
                || x.note != y.note
            {
                return false
            }
        }
        return true
    }
}
