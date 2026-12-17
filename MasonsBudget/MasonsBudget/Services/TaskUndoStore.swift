import Foundation
import SwiftData
import SwiftUI

struct DeletedTodoSnapshot: Identifiable {
    let id: String
    let title: String
    let project: String?
    let lane: String?
    let area: String?
    let notes: String?
    let dueDate: Date?
    let priority: Int
    let isFlagged: Bool
    let isDone: Bool
    let owner: String
    let createdBy: String
    let createdAt: Date?
    let updatedAt: Date
    let completedAt: Date?
    let sourceFile: String?
    let updatedAtMs: Double?
    let hasServerAuthority: Bool

    var ownerMember: FamilyMember? {
        FamilyMember(rawValue: owner)
    }

    init(todo: TodoItem) {
        id = todo.id
        title = todo.title
        project = todo.project
        lane = todo.lane
        area = todo.area
        notes = todo.notes
        dueDate = todo.dueDate
        priority = todo.priority
        isFlagged = todo.isFlagged
        isDone = todo.isDone
        owner = todo.owner
        createdBy = todo.createdBy
        createdAt = todo.createdAt
        updatedAt = todo.updatedAt
        completedAt = todo.completedAt
        sourceFile = todo.sourceFile
        updatedAtMs = todo.updatedAtMs
        hasServerAuthority = todo.hasServerAuthority
    }

    func restoredTodo() -> TodoItem {
        let todo = TodoItem(
            id: id,
            title: title,
            project: project,
            lane: lane,
            area: area,
            notes: notes,
            dueDate: dueDate,
            priority: priority,
            isFlagged: isFlagged,
            isDone: isDone,
            owner: FamilyMember(rawValue: owner) ?? .victor,
            createdBy: createdBy,
            createdAt: createdAt,
            updatedAt: updatedAt,
            completedAt: completedAt,
            sourceFile: sourceFile,
            updatedAtMs: updatedAtMs,
            hasServerAuthority: hasServerAuthority,
        )
        todo.owner = owner
        return todo
    }

    func apply(to todo: TodoItem) {
        todo.title = title
        todo.project = project
        todo.lane = lane
        todo.area = area
        todo.notes = notes
        todo.dueDate = dueDate
        todo.priority = priority
        todo.isFlagged = isFlagged
        todo.isDone = isDone
        todo.owner = owner
        todo.createdBy = createdBy
        todo.createdAt = createdAt
        todo.updatedAt = updatedAt
        todo.completedAt = completedAt
        todo.sourceFile = sourceFile
        todo.updatedAtMs = updatedAtMs
        todo.hasServerAuthority = hasServerAuthority
    }
}

/// Owns the narrow SwiftData undo group for one attempted todo deletion.
///
/// A temporary undo manager restores the registered model instance if the save
/// fails, without rolling back unrelated pending edits or changing the caller's
/// existing undo history.
@MainActor
final class TodoDeleteRollback {
    private let modelContext: ModelContext
    private let undoManager: UndoManager
    private let previousUndoManager: UndoManager?
    private var isActive = true

    init(todo: TodoItem, in modelContext: ModelContext) {
        self.modelContext = modelContext
        previousUndoManager = modelContext.undoManager
        undoManager = UndoManager()
        undoManager.groupsByEvent = false

        // Flush earlier edits before installing the operation-local manager so
        // the delete is the only change captured by this undo group.
        modelContext.processPendingChanges()
        modelContext.undoManager = undoManager
        undoManager.beginUndoGrouping()
        modelContext.delete(todo)
        modelContext.processPendingChanges()
        // SwiftData may close the explicit group while coalescing its pending
        // delete. Only close it ourselves when it remains open.
        if undoManager.groupingLevel > 0 {
            undoManager.endUndoGrouping()
        }
    }

    func restore() {
        guard isActive else { return }
        undoManager.undo()
        modelContext.processPendingChanges()
        finish()
    }

    func commit() {
        guard isActive else { return }
        finish()
    }

    private func finish() {
        modelContext.undoManager = previousUndoManager
        isActive = false
    }
}

@MainActor
final class TaskUndoStore: ObservableObject {
    static let shared = TaskUndoStore()

    @Published private(set) var pending: DeletedTodoSnapshot?
    private var nextDeleteToken: UInt64 = 0
    /// Delete requests outlive the six-second undo banner. A sync snapshot
    /// must not reinsert one of these rows until the remote operation reaches
    /// a terminal result.
    private(set) var inFlightDeleteTokens: [String: UInt64] = [:]
    var inFlightDeleteIDs: Set<String> { Set(inFlightDeleteTokens.keys) }

    private var expiryTask: Task<Void, Never>?

    private init() {}

    /// Test seam for clearing a delete fence after an isolated callback check.
    func clearDeleteInFlight(_ id: String) {
        inFlightDeleteTokens.removeValue(forKey: id)
    }

    @discardableResult
    func delete(_ todo: TodoItem, in modelContext: ModelContext) -> Bool {
        let snapshot = DeletedTodoSnapshot(todo: todo)
        let rollback = Self.beginTrackedDelete(todo, in: modelContext)
        let didSave = LocalMutationSave.perform(operation: "Delete todo", in: modelContext, rollbackMutation: {
            Self.restoreFailedDelete(rollback)
        }) {
            rollback.commit()
            let deleteToken = self.beginDeleteTracking(snapshot)
            AppWriteSyncService.deleteTodo(
                id: snapshot.id,
                owner: snapshot.ownerMember,
                baseUpdatedAtMs: snapshot.updatedAtMs,
                onResult: { result in
                    if result.isOk {
                        // AppWriteSyncService records the completed-write
                        // fence before delivering this terminal result.
                        self.finishDeleteSuccess(id: snapshot.id, token: deleteToken)
                    } else if !result.isRetryable {
                        self.finishDeleteFailure(snapshot, token: deleteToken, in: modelContext)
                    }
                },
                onDismiss: {
                    self.finishDeleteSuccess(id: snapshot.id, token: deleteToken)
                },
            )
        }
        return didSave
    }

    /// `writesAllowed` carries the Contract 7.2 off-tailnet lock. While it is
    /// false nothing changes: the banner stays pending, the delete fence stays
    /// held and no local row or remote write is started.
    func restore(in modelContext: ModelContext, writesAllowed: Bool = true) {
        guard writesAllowed, let snapshot = pending else { return }
        // Undo owns the row again. Keep the banner pending until the restore
        // result arrives so an in-flight delete snapshot cannot reap it.
        inFlightDeleteTokens.removeValue(forKey: snapshot.id)
        let previous: DeletedTodoSnapshot?
        let todo: TodoItem
        if let existing = existingTodo(id: snapshot.id, in: modelContext) {
            previous = DeletedTodoSnapshot(todo: existing)
            snapshot.apply(to: existing)
            todo = existing
        } else {
            previous = nil
            let restored = snapshot.restoredTodo()
            modelContext.insert(restored)
            todo = restored
        }
        todo.hasServerAuthority = false
        TaskMutationSave.perform(operation: "Restore todo", in: modelContext, rollbackMutation: {
            if let previous {
                previous.apply(to: todo)
            } else {
                modelContext.delete(todo)
            }
        }) { completion in
            AppWriteSyncService.restoreTodo(
                id: snapshot.id,
                owner: snapshot.ownerMember,
                baseUpdatedAtMs: snapshot.updatedAtMs,
                onAcceptedRevision: { revision in
                    TodoLocalWriteFence.installAcceptedRevision(revision, on: todo)
                },
                onResult: { result in
                    completion(result)
                    if result.isOk {
                        self.clearPending(matching: snapshot.id)
                    }
                },
            )
        }
    }

    func dismiss() {
        clearPending()
    }

    private func present(_ snapshot: DeletedTodoSnapshot) {
        expiryTask?.cancel()
        pending = snapshot
        expiryTask = Task { [weak self] in
            try? await Task.sleep(nanoseconds: 6_000_000_000)
            guard !Task.isCancelled else { return }
            await MainActor.run {
                self?.clearPending(matching: snapshot.id)
            }
        }
    }

    /// Production and test seam for starting delete tracking with a known snapshot.
    @discardableResult
    func beginDeleteTracking(_ snapshot: DeletedTodoSnapshot) -> UInt64 {
        let token = beginDeleteToken(for: snapshot.id)
        present(snapshot)
        return token
    }

    /// Test and callback seam for the token associated with one delete.
    func finishDeleteSuccess(id: String, token: UInt64) {
        guard inFlightDeleteTokens[id] == token else { return }
        inFlightDeleteTokens.removeValue(forKey: id)
    }

    /// Test and callback seam for a terminal delete failure.
    func finishDeleteFailure(_ snapshot: DeletedTodoSnapshot, token: UInt64, in modelContext: ModelContext) {
        guard inFlightDeleteTokens[snapshot.id] == token else { return }
        inFlightDeleteTokens.removeValue(forKey: snapshot.id)
        if existingTodo(id: snapshot.id, in: modelContext) == nil {
            modelContext.insert(snapshot.restoredTodo())
        }
        clearPending(matching: snapshot.id)
        do {
            try modelContext.save()
        } catch {
            SyncStatusStore.shared.recordLocalFailure(
                "Delete todo",
                failure: .persistence,
            )
        }
    }

    private func clearPending(matching id: String? = nil) {
        if let id, pending?.id != id { return }
        expiryTask?.cancel()
        expiryTask = nil
        pending = nil
    }

    private func existingTodo(id: String, in modelContext: ModelContext) -> TodoItem? {
        let descriptor = FetchDescriptor<TodoItem>(
            predicate: #Predicate { todo in
                todo.id == id
            },
        )
        return try? modelContext.fetch(descriptor).first
    }

    private func beginDeleteToken(for id: String) -> UInt64 {
        nextDeleteToken &+= 1
        inFlightDeleteTokens[id] = nextDeleteToken
        return nextDeleteToken
    }

    static func beginTrackedDelete(
        _ todo: TodoItem,
        in modelContext: ModelContext,
    ) -> TodoDeleteRollback {
        TodoDeleteRollback(todo: todo, in: modelContext)
    }

    static func restoreFailedDelete(_ rollback: TodoDeleteRollback) {
        rollback.restore()
    }
}
