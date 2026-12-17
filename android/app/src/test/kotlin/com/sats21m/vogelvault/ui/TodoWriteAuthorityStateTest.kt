package com.sats21m.vogelvault.ui

import androidx.compose.material3.SnackbarHostState
import com.sats21m.vogelvault.data.ConvexConfig
import com.sats21m.vogelvault.data.ConvexDeviceCredential
import com.sats21m.vogelvault.data.ConvexDeviceCredentialSource
import com.sats21m.vogelvault.data.ConvexDeviceMutationClient
import com.sats21m.vogelvault.data.HttpTextResponse
import com.sats21m.vogelvault.data.HttpPoster
import com.sats21m.vogelvault.data.MutableConvexConfigSource
import com.sats21m.vogelvault.data.RecordingPoster
import com.sats21m.vogelvault.domain.FamilyMember
import com.sats21m.vogelvault.domain.TodoItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.coroutines.runBlocking

class TodoWriteAuthorityStateTest {
    @Test
    fun `delete completed after tailnet loss does not offer Undo or restore`() = runBlocking {
        val responseReady = CompletableDeferred<Unit>()
        var restoreCalls = 0
        val poster = object : HttpPoster {
            override suspend fun postJson(url: String, body: String): HttpTextResponse {
                responseReady.await()
                return if ("restoreTodoFromDevice" in body) {
                    restoreCalls++
                    HttpTextResponse(
                        200,
                        """{"status":"success","value":{"ok":true,"entityId":"tailnet-task","updatedAtMs":1800000000001}}""",
                    )
                } else {
                    HttpTextResponse(
                        200,
                        """{"status":"success","value":{"ok":true,"entityId":"tailnet-task","removed":true}}""",
                    )
                }
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val snackbar = SnackbarHostState()
        var writesAllowed = true
        val state = TodoWriteState(
            gateway = TodoMutationGateway(
                ConvexDeviceMutationClient(
                    configSource = MutableConvexConfigSource(
                        ConvexConfig(deploymentUrl = "https://todo-device-test.convex.cloud"),
                    ),
                    credentialSource = ConvexDeviceCredentialSource {
                        ConvexDeviceCredential("test-device", "t".repeat(43), FamilyMember.MASON)
                    },
                    http = poster,
                ),
            ),
            activeProfile = FamilyMember.MASON,
            scope = scope,
            snackbar = snackbar,
            nowMillis = { 1_800_000_000_000L },
            onWriteSucceeded = {},
            onCredentialRejected = { null },
            deletedMessage = { "deleted" },
            undoLabel = "Undo",
            writesAllowed = { writesAllowed },
        )
        val todo = TodoItem(
            id = "tailnet-task",
            title = "Tailnet task",
            owner = FamilyMember.MASON,
            updatedAtMs = 1_800_000_000_000L,
        )

        state.delete(todo, onRemoved = {}, onRestored = {})
        writesAllowed = false
        responseReady.complete(Unit)

        withTimeout(1_000L) {
            while (snackbar.currentSnackbarData == null) yield()
        }
        assertEquals(null, snackbar.currentSnackbarData?.visuals?.actionLabel)
        snackbar.currentSnackbarData?.dismiss()
        withTimeout(1_000L) {
            while (state.deletePending) yield()
        }
        assertEquals(0, restoreCalls)
        scope.cancel()
    }

    @Test
    fun `accepted update keeps cached row blocked until a newer authoritative revision arrives`() {
        val baseRevision = 1_800_000_000_000L
        val original = TodoItem(
            id = "authority-task",
            title = "Original",
            owner = FamilyMember.MASON,
            updatedAtMs = baseRevision,
        )
        val localEdit = original.copy(title = "Local edit", updatedAtMs = baseRevision + 900)
        val poster = RecordingPoster(
            HttpTextResponse(
                200,
                """{"status":"success","value":{"ok":true,"entityId":"${original.id}","outcome":"updated"}}""",
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var accepted: TodoItem? = null
        var refreshes = 0
        val state = TodoWriteState(
            gateway = TodoMutationGateway(
                ConvexDeviceMutationClient(
                    configSource = MutableConvexConfigSource(
                        ConvexConfig(deploymentUrl = "https://todo-device-test.convex.cloud"),
                    ),
                    credentialSource = ConvexDeviceCredentialSource {
                        ConvexDeviceCredential(
                            "test-device",
                            "t".repeat(43),
                            FamilyMember.MASON,
                        )
                    },
                    http = poster,
                ),
            ),
            activeProfile = FamilyMember.MASON,
            scope = scope,
            snackbar = SnackbarHostState(),
            nowMillis = { baseRevision },
            onWriteSucceeded = { refreshes += 1 },
            onCredentialRejected = { null },
            deletedMessage = { "deleted" },
            undoLabel = "Undo",
        )

        state.upsert(localEdit, baseRevision, TodoWriteAction.UPDATE) { accepted = it }

        assertEquals(baseRevision, assertNotNull(accepted).updatedAtMs)
        assertEquals(1, refreshes)
        assertTrue(original.id in state.busyIds)

        state.filterIncoming(listOf(original))
        assertTrue(original.id in state.busyIds, "a stale cache row reopened the write path")

        val authoritative = localEdit.copy(updatedAtMs = baseRevision + 1)
        assertEquals(listOf(authoritative), state.filterIncoming(listOf(authoritative)))
        assertFalse(original.id in state.busyIds)
        scope.cancel()
    }

    @Test
    fun `zero-revision rows release the busy flag when authority echoes zero back`() {
        val original = TodoItem(
            id = "migrated-task",
            title = "Original",
            owner = FamilyMember.MASON,
            updatedAtMs = 0L,
        )
        val localEdit = original.copy(title = "Local edit")
        val poster = RecordingPoster(
            HttpTextResponse(
                200,
                """{"status":"success","value":{"ok":true,"entityId":"${original.id}","outcome":"updated"}}""",
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var refreshes = 0
        val state = TodoWriteState(
            gateway = TodoMutationGateway(
                ConvexDeviceMutationClient(
                    configSource = MutableConvexConfigSource(
                        ConvexConfig(deploymentUrl = "https://todo-device-test.convex.cloud"),
                    ),
                    credentialSource = ConvexDeviceCredentialSource {
                        ConvexDeviceCredential(
                            "test-device",
                            "t".repeat(43),
                            FamilyMember.MASON,
                        )
                    },
                    http = poster,
                ),
            ),
            activeProfile = FamilyMember.MASON,
            scope = scope,
            snackbar = SnackbarHostState(),
            nowMillis = { 1_000L },
            onWriteSucceeded = { refreshes += 1 },
            onCredentialRejected = { null },
            deletedMessage = { "deleted" },
            undoLabel = "Undo",
        )

        state.upsert(localEdit, baseUpdatedAtMs = 0L, TodoWriteAction.UPDATE) { }
        assertEquals(1, refreshes)
        assertTrue(original.id in state.busyIds)

        // The migrated row's revision never advances: authority echoes 0 at 0.
        // That equality is the only confirmation this write can produce, so
        // the row must not stay disabled until an unrelated refresh happens
        // to mint a larger revision.
        assertEquals(listOf(original), state.filterIncoming(listOf(original)))
        assertFalse(original.id in state.busyIds)
        scope.cancel()
    }
}
