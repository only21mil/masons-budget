import SwiftData
import XCTest

@MainActor
final class TaskRevisionPersistenceTests: XCTestCase {
    private struct WriteCall: Equatable {
        let id: String
        let operation: TodoDeviceWriteOperation
        let baseUpdatedAtMs: Double?
    }

    private final class Harness {
        var writes: [WriteCall] = []
        var revisions: [Double] = []
        var writeError: Error?
        var readError: Error?
        var results: [ConvexWriteResult] = []
    }

    func testAcceptedCreateAndUpdatePersistTheRevisionUsedByTheNextMutation() async throws {
        let configuration = ModelConfiguration(isStoredInMemoryOnly: true)
        let container = try ModelContainer(for: TodoItem.self, configurations: configuration)
        let context = ModelContext(container)
        let todo = TodoItem(
            id: "revision-chain",
            title: "Create",
            owner: .mason,
            createdBy: "app",
        )
        let harness = Harness()
        harness.revisions = [1_800_000_000_001, 1_800_000_000_002]
        context.insert(todo)

        XCTAssertTrue(runMutation(
            todo,
            operation: "Create todo",
            in: context,
            rollback: { context.delete(todo) },
            harness: harness,
            statusStore: SyncStatusStore(),
        ))
        await waitForResults(1, in: harness)

        XCTAssertEqual(harness.results, [.ok])
        XCTAssertEqual(
            harness.writes,
            [WriteCall(id: todo.id, operation: .create, baseUpdatedAtMs: nil)],
        )
        XCTAssertEqual(todo.updatedAtMs, 1_800_000_000_001)
        XCTAssertTrue(todo.hasServerAuthority)
        try assertPersisted(
            id: todo.id,
            title: "Create",
            revision: 1_800_000_000_001,
            authoritative: true,
            in: container,
        )

        let previous = DeletedTodoSnapshot(todo: todo)
        todo.title = "Update"
        todo.updatedAt = Date(timeIntervalSince1970: 1_800_000_001)
        todo.hasServerAuthority = false
        XCTAssertTrue(runMutation(
            todo,
            operation: "Update todo",
            in: context,
            rollback: { previous.apply(to: todo) },
            harness: harness,
            statusStore: SyncStatusStore(),
        ))
        await waitForResults(2, in: harness)

        XCTAssertEqual(harness.results, [.ok, .ok])
        XCTAssertEqual(
            harness.writes,
            [
                WriteCall(id: todo.id, operation: .create, baseUpdatedAtMs: nil),
                WriteCall(
                    id: todo.id,
                    operation: .update,
                    baseUpdatedAtMs: 1_800_000_000_001,
                ),
            ],
        )
        XCTAssertEqual(todo.updatedAtMs, 1_800_000_000_002)
        XCTAssertTrue(todo.hasServerAuthority)
        try assertPersisted(
            id: todo.id,
            title: "Update",
            revision: 1_800_000_000_002,
            authoritative: true,
            in: container,
        )
    }

    func testConflictAndRevisionFailureRestoreThePersistedAuthoritativeState() async throws {
        let errors: [(AppWritebackError, ConvexWriteResult)] = [
            (.remote(.entityConflict), .failed(.staleWrite)),
            (.remote(.revisionRequired), .failed(.revisionRequired)),
        ]

        for (index, expected) in errors.enumerated() {
            let configuration = ModelConfiguration(isStoredInMemoryOnly: true)
            let container = try ModelContainer(for: TodoItem.self, configurations: configuration)
            let context = ModelContext(container)
            let revision = 1_900_000_000_000.0 + Double(index)
            let todo = TodoItem(
                id: "rejected-\(index)",
                title: "Authoritative",
                owner: .rachel,
                createdBy: "app",
                updatedAtMs: revision,
                hasServerAuthority: true,
            )
            context.insert(todo)
            try context.save()
            let previous = DeletedTodoSnapshot(todo: todo)
            todo.title = "Rejected optimistic value"
            todo.updatedAt = Date(timeIntervalSince1970: 1_900_000_001)
            todo.hasServerAuthority = false
            let harness = Harness()
            harness.writeError = expected.0

            XCTAssertTrue(runMutation(
                todo,
                operation: "Update todo",
                in: context,
                rollback: { previous.apply(to: todo) },
                harness: harness,
                statusStore: SyncStatusStore(),
            ))
            await waitForResults(1, in: harness)

            XCTAssertEqual(harness.results, [expected.1])
            XCTAssertEqual(
                harness.writes,
                [WriteCall(id: todo.id, operation: .update, baseUpdatedAtMs: revision)],
            )
            XCTAssertTrue(harness.revisions.isEmpty, "A rejected write must not run the authority refresh.")
            try assertPersisted(
                id: todo.id,
                title: "Authoritative",
                revision: revision,
                authoritative: true,
                in: container,
            )
        }
    }

    func testAcceptedWriteRemainsSuccessfulWhenTerminalRevisionReadFails() async throws {
        let configuration = ModelConfiguration(isStoredInMemoryOnly: true)
        let container = try ModelContainer(for: TodoItem.self, configurations: configuration)
        let context = ModelContext(container)
        let todo = TodoItem(
            id: "accepted-refresh-http-403",
            title: "Keep one create",
            owner: .maddox,
            createdBy: "app",
        )
        let harness = Harness()
        harness.readError = ConvexError.httpError(403)
        let statusStore = SyncStatusStore()
        context.insert(todo)

        XCTAssertTrue(runMutation(
            todo,
            operation: "Create todo",
            in: context,
            rollback: { context.delete(todo) },
            harness: harness,
            statusStore: statusStore,
        ))
        await waitForResults(1, in: harness)

        XCTAssertEqual(harness.results, [.ok])
        XCTAssertEqual(harness.writes.count, 1)
        XCTAssertFalse(todo.hasServerAuthority)
        XCTAssertFalse(statusStore.canRetry)
        XCTAssertNil(statusStore.lastError)

        harness.readError = nil
        harness.revisions = [1_800_000_000_003]
        statusStore.retry()

        XCTAssertEqual(harness.results, [.ok])
        XCTAssertEqual(harness.revisions, [1_800_000_000_003])
        XCTAssertEqual(
            harness.writes,
            [WriteCall(id: todo.id, operation: .create, baseUpdatedAtMs: nil)],
            "An accepted create must not surface a mutation retry.",
        )
        let reloaded = ModelContext(container)
        let rows = try reloaded.fetch(FetchDescriptor<TodoItem>())
        let persisted = try XCTUnwrap(rows.first(where: { $0.id == todo.id }))
        XCTAssertEqual(persisted.title, todo.title)
        XCTAssertNil(persisted.updatedAtMs)
        XCTAssertFalse(persisted.hasServerAuthority)
    }

    // MARK: - Stale snapshot fence (SB2-N2 / SB2-O2 / SB2-S2 / CT2-N3)

    func testRemoteDeleteOfTheNewestAppCreatedTodoRemovesItLocally() async throws {
        let (container, context, service) = try makeSyncFixture()
        let older = TodoItem(
            id: "older-app", title: "Older", owner: .mason, createdBy: "app",
            updatedAtMs: 1_800_000_000_001, hasServerAuthority: true,
        )
        context.insert(older)
        let newest = TodoItem(id: "newest-app", title: "Newest", owner: .mason, createdBy: "app")
        context.insert(newest)
        let harness = Harness()
        harness.revisions = [1_800_000_000_009]
        XCTAssertTrue(runMutation(
            newest, operation: "Create todo", in: context,
            rollback: { context.delete(newest) }, harness: harness, statusStore: SyncStatusStore(),
        ))
        await waitForResults(1, in: harness)
        XCTAssertTrue(newest.hasServerAuthority)

        // Another device deletes the newest todo. This fetch starts after the
        // create completed, so its absence is authoritative even though it
        // carried the largest revision this device has seen.
        try service.replaceTodos(
            visibleTo: .mason,
            with: [serverCopy(id: older.id, title: older.title, revision: 1_800_000_000_001)],
            replacementOwners: [.mason],
            fetchFence: TodoLocalWriteFence.generation,
        )
        try context.save()

        XCTAssertEqual(try persistedIDs(in: container), ["older-app"])
    }

    func testEmptyRemoteSnapshotDeletesEveryServerAuthoritativeTodo() throws {
        let (container, context, service) = try makeSyncFixture()
        context.insert(TodoItem(id: "app-a", title: "A", owner: .mason, createdBy: "app", updatedAtMs: 10, hasServerAuthority: true))
        context.insert(TodoItem(id: "app-b", title: "B", owner: .mason, createdBy: "app", updatedAtMs: 20, hasServerAuthority: true))
        context.insert(TodoItem(id: "imported", title: "Imported", owner: .mason, createdBy: "mc2", updatedAtMs: 5))
        // Never reached the server, and another profile's row: both out of scope.
        context.insert(TodoItem(id: "offline-create", title: "Offline", owner: .mason, createdBy: "app"))
        context.insert(TodoItem(id: "other-profile", title: "Other", owner: .maddox, createdBy: "app", updatedAtMs: 30, hasServerAuthority: true))
        try context.save()

        try service.replaceTodos(
            visibleTo: .mason,
            with: [],
            replacementOwners: [.mason],
            fetchFence: TodoLocalWriteFence.generation,
        )
        try context.save()

        XCTAssertEqual(try persistedIDs(in: container), ["offline-create", "other-profile"])
    }

    func testLocalCreateAndEditCommittedAfterFetchStartSurviveTheStaleSnapshot() async throws {
        let (container, context, service) = try makeSyncFixture()
        let edited = TodoItem(
            id: "edited", title: "Before", owner: .mason, createdBy: "app",
            updatedAtMs: 1_800_000_000_100, hasServerAuthority: true,
        )
        context.insert(edited)
        try context.save()

        // The snapshot request leaves here; both writes complete while it is in flight.
        let fetchFence = TodoLocalWriteFence.generation
        let created = TodoItem(id: "created", title: "Created mid-fetch", owner: .mason, createdBy: "app")
        context.insert(created)
        let harness = Harness()
        harness.revisions = [1_800_000_000_200, 1_800_000_000_300]
        XCTAssertTrue(runMutation(
            created, operation: "Create todo", in: context,
            rollback: { context.delete(created) }, harness: harness, statusStore: SyncStatusStore(),
        ))
        await waitForResults(1, in: harness)
        let previous = DeletedTodoSnapshot(todo: edited)
        edited.title = "After"
        XCTAssertTrue(runMutation(
            edited, operation: "Update todo", in: context,
            rollback: { previous.apply(to: edited) }, harness: harness, statusStore: SyncStatusStore(),
        ))
        await waitForResults(2, in: harness)
        XCTAssertEqual(harness.results, [.ok, .ok])

        try service.replaceTodos(
            visibleTo: .mason,
            with: [serverCopy(id: "edited", title: "Before", revision: 1_800_000_000_100)],
            replacementOwners: [.mason],
            fetchFence: fetchFence,
        )
        try context.save()

        XCTAssertEqual(try persistedIDs(in: container), ["created", "edited"])
        XCTAssertEqual(edited.title, "After")
        XCTAssertEqual(edited.updatedAtMs, 1_800_000_000_300)
        XCTAssertTrue(created.hasServerAuthority)
        XCTAssertEqual(created.updatedAtMs, 1_800_000_000_200)

        // A snapshot fetched after both writes is authoritative again: a
        // remote delete of the new todo now removes it.
        try service.replaceTodos(
            visibleTo: .mason,
            with: [serverCopy(id: "edited", title: "After", revision: 1_800_000_000_300)],
            replacementOwners: [.mason],
            fetchFence: TodoLocalWriteFence.generation,
        )
        try context.save()
        XCTAssertEqual(try persistedIDs(in: container), ["edited"])
    }

    func testAcceptedEditWithoutRevisionReadbackDoesNotAdoptTheStaleSnapshotRevision() async throws {
        let (_, context, service) = try makeSyncFixture()
        let todo = TodoItem(
            id: "edit-no-readback", title: "Before", owner: .mason, createdBy: "app",
            updatedAtMs: 1_800_000_000_100, hasServerAuthority: true,
        )
        context.insert(todo)
        try context.save()

        let fetchFence = TodoLocalWriteFence.generation
        let harness = Harness()
        harness.readError = ConvexError.httpError(403)
        let previous = DeletedTodoSnapshot(todo: todo)
        todo.title = "After"
        XCTAssertTrue(runMutation(
            todo, operation: "Update todo", in: context,
            rollback: { previous.apply(to: todo) }, harness: harness, statusStore: SyncStatusStore(),
        ))
        await waitForResults(1, in: harness)
        XCTAssertEqual(harness.results, [.ok])
        XCTAssertFalse(todo.hasServerAuthority)

        // The in-flight snapshot still carries the pre-edit revision. Adopting
        // it would make the next edit send a stale base revision.
        try service.replaceTodos(
            visibleTo: .mason,
            with: [serverCopy(id: todo.id, title: "Before", revision: 1_800_000_000_100)],
            replacementOwners: [.mason],
            fetchFence: fetchFence,
        )
        XCTAssertFalse(todo.hasServerAuthority)
        XCTAssertEqual(todo.title, "After")

        // A snapshot fetched after the write installs the accepted revision.
        try service.replaceTodos(
            visibleTo: .mason,
            with: [serverCopy(id: todo.id, title: "After", revision: 1_800_000_000_150)],
            replacementOwners: [.mason],
            fetchFence: TodoLocalWriteFence.generation,
        )
        XCTAssertTrue(todo.hasServerAuthority)
        XCTAssertEqual(todo.updatedAtMs, 1_800_000_000_150)
        XCTAssertEqual(todo.title, "After")
    }

    func testDeleteCompletedAfterFetchStartIsNotResurrectedByTheStaleSnapshot() throws {
        let (container, context, service) = try makeSyncFixture()
        let fetchFence = TodoLocalWriteFence.generation
        // The local row is already gone; its remote delete completes mid-fetch.
        TodoLocalWriteFence.recordCompletedWrite(id: "deleted-mid-fetch")

        try service.replaceTodos(
            visibleTo: .mason,
            with: [serverCopy(id: "deleted-mid-fetch", title: "Gone", revision: 1)],
            replacementOwners: [.mason],
            fetchFence: fetchFence,
        )
        try context.save()
        XCTAssertEqual(try persistedIDs(in: container), [])

        // A later snapshot that still lists the row is authoritative.
        try service.replaceTodos(
            visibleTo: .mason,
            with: [serverCopy(id: "deleted-mid-fetch", title: "Gone", revision: 1)],
            replacementOwners: [.mason],
            fetchFence: TodoLocalWriteFence.generation,
        )
        try context.save()
        XCTAssertEqual(try persistedIDs(in: container), ["deleted-mid-fetch"])
    }

    func testDismissedUndoBannerDoesNotResurrectDeleteStillInFlight() throws {
        let (container, context, service) = try makeSyncFixture()
        let id = "delete-in-flight"
        let fetchFence = TodoLocalWriteFence.generation
        let todo = TodoItem(
            id: id, title: "Delete locally", owner: .mason, createdBy: "app",
            updatedAtMs: 1, hasServerAuthority: true,
        )
        context.insert(todo)
        try context.save()
        XCTAssertTrue(TaskUndoStore.shared.delete(todo, in: context))
        defer {
            TaskUndoStore.shared.dismiss()
            TaskUndoStore.shared.clearDeleteInFlight(id)
        }
        TaskUndoStore.shared.dismiss()

        try service.replaceTodos(
            visibleTo: .mason,
            with: [serverCopy(id: id, title: "Stale pre-delete row", revision: 1)],
            replacementOwners: [.mason],
            fetchFence: fetchFence,
        )
        try context.save()

        XCTAssertEqual(try persistedIDs(in: container), [])
    }

    func testDeleteDirectlyPresentsUndoBannerAndTracksTheDelete() throws {
        let (_, context, _) = try makeSyncFixture()
        let todo = TodoItem(
            id: "undo-direct", title: "Delete me", owner: .mason, createdBy: "app",
            updatedAtMs: 1, hasServerAuthority: true,
        )
        context.insert(todo)
        try context.save()
        defer {
            TaskUndoStore.shared.dismiss()
            TaskUndoStore.shared.clearDeleteInFlight(todo.id)
        }

        XCTAssertTrue(TaskUndoStore.shared.delete(todo, in: context))
        XCTAssertEqual(TaskUndoStore.shared.pending?.id, todo.id)
        XCTAssertTrue(TaskUndoStore.shared.inFlightDeleteIDs.contains(todo.id))
    }

    func testFastDeleteSuccessKeepsUndoBannerAfterRemovingItsToken() throws {
        let (_, context, _) = try makeSyncFixture()
        let todo = TodoItem(
            id: "undo-success", title: "Keep banner", owner: .mason, createdBy: "app",
            updatedAtMs: 1, hasServerAuthority: true,
        )
        context.insert(todo)
        try context.save()
        defer {
            TaskUndoStore.shared.dismiss()
            TaskUndoStore.shared.clearDeleteInFlight(todo.id)
        }

        XCTAssertTrue(TaskUndoStore.shared.delete(todo, in: context))
        let token = try XCTUnwrap(TaskUndoStore.shared.inFlightDeleteTokens[todo.id])
        TaskUndoStore.shared.finishDeleteSuccess(id: todo.id, token: token)
        XCTAssertEqual(TaskUndoStore.shared.pending?.id, todo.id)
        XCTAssertFalse(TaskUndoStore.shared.inFlightDeleteIDs.contains(todo.id))
    }

    func testLateDeleteCallbacksCannotReapAnUndoRestore() throws {
        let (_, context, _) = try makeSyncFixture()
        let todo = TodoItem(
            id: "undo-restore", title: "Restore me", owner: .mason, createdBy: "app",
            updatedAtMs: 1, hasServerAuthority: true,
        )
        context.insert(todo)
        try context.save()
        let snapshot = DeletedTodoSnapshot(todo: todo)
        let oldToken = TaskUndoStore.shared.beginDeleteTracking(snapshot)
        defer {
            TaskUndoStore.shared.dismiss()
            TaskUndoStore.shared.clearDeleteInFlight(todo.id)
        }
        context.delete(todo)
        try context.save()
        TaskUndoStore.shared.restore(in: context)
        TaskUndoStore.shared.finishDeleteSuccess(id: todo.id, token: oldToken)
        TaskUndoStore.shared.finishDeleteFailure(snapshot, token: oldToken, in: context)

        XCTAssertNotNil(try context.fetch(FetchDescriptor<TodoItem>()).first(where: { $0.id == todo.id }))
        XCTAssertEqual(TaskUndoStore.shared.pending?.id, todo.id)
    }

    func testUndoOffTailnetChangesNothingAndStartsNoRestore() throws {
        let (_, context, _) = try makeSyncFixture()
        let todo = TodoItem(
            id: "undo-off-tailnet", title: "Stay deleted", owner: .mason, createdBy: "app",
            updatedAtMs: 1, hasServerAuthority: true,
        )
        context.insert(todo)
        try context.save()
        let snapshot = DeletedTodoSnapshot(todo: todo)
        let token = TaskUndoStore.shared.beginDeleteTracking(snapshot)
        defer {
            TaskUndoStore.shared.dismiss()
            TaskUndoStore.shared.clearDeleteInFlight(snapshot.id)
        }
        context.delete(todo)
        try context.save()

        // The banner passes the lock derived from the persisted read diagnostic.
        let offTailnet = "Todos: \(ConvexSyncService.syncDiagnostic(ConvexError.offTailnetOrUnreachable))"
        let writesAllowed = ReadConnectionStatus.allowsWrite(lastReadError: offTailnet)
        XCTAssertFalse(writesAllowed)
        TaskUndoStore.shared.restore(in: context, writesAllowed: writesAllowed)

        // No local row, the delete fence still held, and the banner still
        // pending so Undo works once the tailnet is back.
        XCTAssertNil(try context.fetch(FetchDescriptor<TodoItem>()).first(where: { $0.id == snapshot.id }))
        XCTAssertEqual(TaskUndoStore.shared.inFlightDeleteTokens[snapshot.id], token)
        XCTAssertEqual(TaskUndoStore.shared.pending?.id, snapshot.id)
    }

    func testRetryableDeleteDismissReleasesExactTokenBeforeServerReplacement() throws {
        let (_, context, service) = try makeSyncFixture()
        let todo = TodoItem(
            id: "dismiss-delete", title: "Server survives", owner: .mason, createdBy: "app",
            updatedAtMs: 1, hasServerAuthority: true,
        )
        context.insert(todo)
        try context.save()
        let snapshot = DeletedTodoSnapshot(todo: todo)
        let token = TaskUndoStore.shared.beginDeleteTracking(snapshot)
        let status = SyncStatusStore()
        let operation = status.begin("Delete todo")
        status.complete(
            "Delete todo",
            id: operation,
            result: .failed(.transport),
            retry: {},
            onDismiss: {
                TaskUndoStore.shared.finishDeleteSuccess(id: snapshot.id, token: token)
            },
        )
        context.delete(todo)
        try context.save()
        defer {
            status.resetForTesting()
            TaskUndoStore.shared.dismiss()
            TaskUndoStore.shared.clearDeleteInFlight(snapshot.id)
        }

        try service.replaceTodos(
            visibleTo: .mason,
            with: [serverCopy(id: snapshot.id, title: snapshot.title, revision: 2)],
            replacementOwners: [.mason],
        )
        XCTAssertNil(try context.fetch(FetchDescriptor<TodoItem>()).first(where: { $0.id == snapshot.id }))

        status.dismissFailure()
        XCTAssertNil(TaskUndoStore.shared.inFlightDeleteTokens[snapshot.id])
        // The undo banner independently blocks reinsertion until its window
        // closes; model that expiry so only the delete fence is under test.
        TaskUndoStore.shared.dismiss()
        try service.replaceTodos(
            visibleTo: .mason,
            with: [serverCopy(id: snapshot.id, title: snapshot.title, revision: 2)],
            replacementOwners: [.mason],
        )
        XCTAssertNotNil(try context.fetch(FetchDescriptor<TodoItem>()).first(where: { $0.id == snapshot.id }))
    }

    func testReplaceTodosPreservesPostFetchLocalEditOnMC2TodoWithOlderTimestamp() throws {
        let (_, context, service) = try makeSyncFixture()
        let restored = TodoItem(
            id: "mc2-restored", title: "Restored locally", owner: .mason, createdBy: "mc2",
            updatedAtMs: 10, hasServerAuthority: false,
        )
        context.insert(restored)
        try context.save()

        let fetchFence = TodoLocalWriteFence.generation
        restored.title = "Edited after fetch"
        TodoLocalWriteFence.recordCompletedWrite(id: restored.id)
        try service.replaceTodos(
            visibleTo: .mason,
            with: [serverCopy(id: restored.id, title: "Stale server title", revision: 99)],
            replacementOwners: [.mason],
            fetchFence: fetchFence,
        )
        XCTAssertEqual(restored.title, "Edited after fetch")
    }

    private func makeSyncFixture() throws -> (ModelContainer, ModelContext, ConvexSyncService) {
        let configuration = ModelConfiguration(isStoredInMemoryOnly: true)
        let container = try ModelContainer(for: TodoItem.self, configurations: configuration)
        let context = ModelContext(container)
        return (container, context, ConvexSyncService(context: context))
    }

    private func serverCopy(id: String, title: String, revision: Double) -> TodoItem {
        TodoItem(
            id: id, title: title, owner: .mason, createdBy: "mc2",
            updatedAtMs: revision, hasServerAuthority: true,
        )
    }

    private func persistedIDs(in container: ModelContainer) throws -> [String] {
        try ModelContext(container).fetch(FetchDescriptor<TodoItem>()).map(\.id).sorted()
    }

    private func runMutation(
        _ todo: TodoItem,
        operation: String,
        in context: ModelContext,
        rollback: @escaping @MainActor @Sendable () -> Void,
        harness: Harness,
        statusStore: SyncStatusStore,
    ) -> Bool {
        TaskMutationSave.perform(
            operation: operation,
            in: context,
            rollbackMutation: rollback,
            remoteWrite: { completion in
                AppWriteSyncService.pushTodo(
                    todo,
                    statusStore: statusStore,
                    automaticRetries: 0,
                    retryDelayNanoseconds: 0,
                    preflight: { nil },
                    write: { payload, _, writeOperation, baseUpdatedAtMs in
                        harness.writes.append(WriteCall(
                            id: payload.id,
                            operation: writeOperation,
                            baseUpdatedAtMs: baseUpdatedAtMs,
                        ))
                        if let error = harness.writeError {
                            throw error
                        }
                        return nil
                    },
                    readRevision: { id, _ in
                        guard id == todo.id, !harness.revisions.isEmpty else {
                            throw harness.readError ?? AppWritebackError.unexpectedResponse
                        }
                        return harness.revisions.removeFirst()
                    },
                    onResult: completion,
                )
            },
            onResult: { harness.results.append($0) },
        )
    }

    private func assertPersisted(
        id: String,
        title: String,
        revision: Double,
        authoritative: Bool,
        in container: ModelContainer,
    ) throws {
        let reloaded = ModelContext(container)
        let rows = try reloaded.fetch(FetchDescriptor<TodoItem>())
        let todo = try XCTUnwrap(rows.first(where: { $0.id == id }))
        XCTAssertEqual(todo.title, title)
        XCTAssertEqual(todo.updatedAtMs, revision)
        XCTAssertEqual(todo.hasServerAuthority, authoritative)
    }

    private func waitForResults(_ count: Int, in harness: Harness) async {
        for _ in 0 ..< 100 {
            if harness.results.count >= count {
                return
            }
            try? await Task.sleep(nanoseconds: 10_000_000)
        }
        XCTFail("Timed out waiting for \(count) task mutation results")
    }
}
