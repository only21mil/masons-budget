package com.sats21m.vogelvault.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.sats21m.vogelvault.R
import com.sats21m.vogelvault.data.RowReadDiagnostic
import com.sats21m.vogelvault.data.RowReadFailure
import com.sats21m.vogelvault.data.RowReadProjection
import com.sats21m.vogelvault.data.ConvexConfig
import com.sats21m.vogelvault.data.ConvexDeviceCredential
import com.sats21m.vogelvault.data.ConvexDeviceCredentialSource
import com.sats21m.vogelvault.data.ConvexDeviceMutationClient
import com.sats21m.vogelvault.data.HttpTextResponse
import com.sats21m.vogelvault.data.MutableConvexConfigSource
import com.sats21m.vogelvault.data.RecordingPoster
import com.sats21m.vogelvault.domain.FamilyMember
import com.sats21m.vogelvault.domain.Fixtures
import com.sats21m.vogelvault.domain.Freshness
import com.sats21m.vogelvault.domain.TodoItem
import com.sats21m.vogelvault.domain.Transaction
import com.sats21m.vogelvault.ui.components.LedgerCondition
import com.sats21m.vogelvault.ui.components.WriteRefusalLine
import com.sats21m.vogelvault.ui.theme.VogelVaultTheme
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * Off-Tailscale UX (Contract 7.2): the banner copy, and every write control being
 * disabled with the inline note "Saving needs a Tailscale connection.".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TaskListsCrudApplication::class)
class OffTailnetWritesTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private lateinit var controller: ActivityController<ComponentActivity>

    private val now = Instant.parse("2027-01-15T12:00:00Z").toEpochMilli()
    private val fiveMinutesAgo = now - 5 * 60_000L

    private val todo = TodoItem(
        id = "off-tailnet-task",
        title = "Renew family insurance",
        project = "Annual planning",
        area = "Household",
        due = "2027-02-02",
        flagged = false,
        owner = FamilyMember.VICTOR,
        lane = "personal",
        notes = "Keep this private note",
        priority = 1L,
        createdAt = "2027-01-01T12:00:00Z",
        updatedAt = "2027-01-10T12:00:00Z",
        updatedAtMs = 1_800_000_000_000L,
    )

    @Before
    fun start() {
        controller = Robolectric.buildActivity(ComponentActivity::class.java)
        controller.get().setTheme(R.style.Theme_VogelVault)
        controller.setup()
    }

    @After
    fun stop() {
        controller.pause().stop().destroy()
    }

    private val offTailnetDiagnostics =
        setOf(RowReadDiagnostic(RowReadProjection.TRANSACTIONS, RowReadFailure.OFF_TAILNET))

    private fun stateWith(
        failure: RowReadFailure?,
        status: Freshness,
        savedAt: Long?,
        destination: Destination = Destination.HOME,
    ): VaultUiState {
        val base = Fixtures.envelope(FamilyMember.VICTOR, Freshness.LIVE)
        val data = base.copy(
            transactions = base.transactions.copy(status = status, updatedAt = savedAt),
            todos = base.todos.copy(status = status, updatedAt = savedAt),
            btcBuys = base.btcBuys.copy(status = status, updatedAt = savedAt),
            btcAccounts = base.btcAccounts.copy(status = status, updatedAt = savedAt),
        )
        return VaultUiState(
            activeProfile = FamilyMember.VICTOR,
            destination = destination,
            data = data,
            now = now,
        ).copy(
            rowReadDiagnostics = failure?.let {
                setOf(RowReadDiagnostic(RowReadProjection.TRANSACTIONS, it))
            }.orEmpty(),
        )
    }

    private fun conditionsFor(
        state: VaultUiState,
        onOpenTailscale: (() -> Unit)? = {},
    ): List<LedgerCondition> {
        var captured: List<LedgerCondition> = emptyList()
        compose.runOnUiThread {
            controller.get().setContent {
                VogelVaultTheme {
                    captured = shellConditions(state, null, {}, onOpenTailscale)
                }
            }
        }
        settle()
        return captured
    }

    private fun string(id: Int, vararg args: Any): String = controller.get().getString(id, *args)

    private fun settle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.waitForIdle()
        }
    }

    // ── Pure state logic ────────────────────────────────────────────────────

    @Test
    fun `writes are unavailable only while the off-tailnet failure is primary`() {
        assertTrue(stateWith(RowReadFailure.OFF_TAILNET, Freshness.STALE, fiveMinutesAgo).writesUnavailableOffTailnet)
        assertFalse(stateWith(null, Freshness.LIVE, fiveMinutesAgo).writesUnavailableOffTailnet)
        // A reachable but unhealthy server is not "off Tailscale".
        assertFalse(stateWith(RowReadFailure.TRANSPORT, Freshness.STALE, fiveMinutesAgo).writesUnavailableOffTailnet)
        assertFalse(stateWith(RowReadFailure.HTTP, Freshness.STALE, fiveMinutesAgo).writesUnavailableOffTailnet)
        // A credential problem outranks reachability, so it keeps its own diagnosis.
        val unauthorized = stateWith(RowReadFailure.OFF_TAILNET, Freshness.STALE, fiveMinutesAgo).copy(
            rowReadDiagnostics = offTailnetDiagnostics +
                RowReadDiagnostic(RowReadProjection.TODOS, RowReadFailure.UNAUTHORIZED),
        )
        assertFalse(unauthorized.writesUnavailableOffTailnet)
    }

    @Test
    fun `write control enabled needs both the base condition and a tailnet connection`() {
        assertTrue(writeControlEnabled(baseEnabled = true, isOffTailnet = false))
        assertFalse(writeControlEnabled(baseEnabled = true, isOffTailnet = true))
        assertFalse(writeControlEnabled(baseEnabled = false, isOffTailnet = false))
        assertFalse(writeControlEnabled(baseEnabled = false, isOffTailnet = true))
    }

    @Test
    fun `write refusal retry is hidden off tailnet`() {
        controller.get().setContent {
            VogelVaultTheme {
                CompositionLocalProvider(LocalOffTailnetWrites provides true) {
                    WriteRefusalLine("Could not save", retry = {}, enabled = true, accepted = false)
                }
            }
        }
        settle()
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
    }

    @Test
    fun `todo Undo is hidden off tailnet`() = runBlocking {
        val snackbar = SnackbarHostState()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val state = TodoWriteState(
            gateway = TodoMutationGateway(
                ConvexDeviceMutationClient(
                    configSource = MutableConvexConfigSource(
                        ConvexConfig(deploymentUrl = "https://todo-device-test.convex.cloud"),
                    ),
                    credentialSource = ConvexDeviceCredentialSource {
                        ConvexDeviceCredential("test-device", "t".repeat(43), FamilyMember.VICTOR)
                    },
                    http = RecordingPoster(
                        HttpTextResponse(
                            200,
                            """{"status":"success","value":{"ok":true,"entityId":"off-tailnet-task","removed":true}}""",
                        ),
                    ),
                ),
            ),
            activeProfile = FamilyMember.VICTOR,
            scope = scope,
            snackbar = snackbar,
            nowMillis = { now },
            onWriteSucceeded = {},
            onCredentialRejected = { null },
            deletedMessage = { "deleted" },
            undoLabel = "Undo",
            writesAllowed = { false },
        )
        state.delete(todo, onRemoved = { _: TodoItem -> }, onRestored = { _: TodoItem -> })
        assertNotNull(snackbar.currentSnackbarData)
        assertNull(snackbar.currentSnackbarData?.visuals?.actionLabel)
        state.close()
        scope.cancel()
    }

    // ── Banner copy ─────────────────────────────────────────────────────────

    @Test
    fun `off tailnet with a cached snapshot shows the stale banner and relative saved time`() {
        val open = {}
        val conditions = conditionsFor(
            stateWith(RowReadFailure.OFF_TAILNET, Freshness.STALE, fiveMinutesAgo),
            onOpenTailscale = open,
        )

        val banner = conditions.single { it.id == "row-read" }
        assertEquals(string(R.string.convex_row_failure_off_tailnet_title), banner.title)
        assertEquals(
            string(R.string.convex_row_failure_off_tailnet_detail, "5 minutes ago"),
            banner.detail,
        )
        assertTrue(banner.detail.orEmpty().contains("viewing last saved snapshot (saved 5 minutes ago)"))
        assertEquals(string(R.string.convex_row_failure_open_tailscale), banner.actionLabel)
        assertEquals(open, banner.retry)

        val write = conditions.single { it.id == "off-tailnet-write" }
        assertEquals("Saving needs a Tailscale connection.", write.detail)
        // Offline is never an authorization or generic refresh failure.
        assertTrue(conditions.none { it.id == "authorization" || it.id == "refresh" })
    }

    @Test
    fun `off tailnet without a cached snapshot shows the no snapshot copy`() {
        val conditions = conditionsFor(stateWith(RowReadFailure.OFF_TAILNET, Freshness.EMPTY, null))

        val banner = conditions.single { it.id == "row-read" }
        assertEquals("Connect Tailscale to load your household data.", banner.detail)
        assertEquals(string(R.string.convex_row_failure_off_tailnet_no_snapshot_detail), banner.detail)
        assertFalse(banner.detail.orEmpty().contains("viewing last saved snapshot"))
        assertNotNull(conditions.singleOrNull { it.id == "off-tailnet-write" })
    }

    @Test
    fun `a stale slice with no save time reads as no snapshot`() {
        val conditions = conditionsFor(stateWith(RowReadFailure.OFF_TAILNET, Freshness.STALE, null))
        assertEquals(
            string(R.string.convex_row_failure_off_tailnet_no_snapshot_detail),
            conditions.single { it.id == "row-read" }.detail,
        )
    }

    @Test
    fun `open tailscale action is hidden when the app cannot be launched`() {
        val conditions = conditionsFor(
            stateWith(RowReadFailure.OFF_TAILNET, Freshness.STALE, fiveMinutesAgo),
            onOpenTailscale = null,
        )
        assertNull(conditions.single { it.id == "row-read" }.retry)
    }

    @Test
    fun `relative saved time is localised from resources`() {
        fun detail(savedAgoMillis: Long) = conditionsFor(
            stateWith(RowReadFailure.OFF_TAILNET, Freshness.STALE, now - savedAgoMillis),
        ).single { it.id == "row-read" }.detail

        val minute = 60_000L
        assertTrue(detail(10_000L).orEmpty().contains("saved just now"))
        assertTrue(detail(minute).orEmpty().contains("saved 1 minute ago"))
        assertTrue(detail(59 * minute).orEmpty().contains("saved 59 minutes ago"))
        assertTrue(detail(60 * minute).orEmpty().contains("saved 1 hour ago"))
        assertTrue(detail(3 * 60 * minute).orEmpty().contains("saved 3 hours ago"))
        assertTrue(detail(24 * 60 * minute).orEmpty().contains("saved 1 day ago"))
        assertTrue(detail(4 * 24 * 60 * minute).orEmpty().contains("saved 4 days ago"))
    }

    // ── Write sheets ────────────────────────────────────────────────────────

    @Test
    fun `ledger sheet explains disabled saving and follows the shell local`() {
        controller.get().setContent {
            VogelVaultTheme {
                CompositionLocalProvider(LocalOffTailnetWrites provides true) {
                    LedgerSheet(
                        title = "Edit",
                        onDismissRequest = {},
                        actions = {
                            VaultButton(
                                label = "Save",
                                onClick = {},
                                enabled = writeControlEnabled(true, LocalOffTailnetWrites.current),
                            )
                        },
                    ) { Text("Body") }
                }
            }
        }
        settle()
        compose.onNodeWithText("Saving needs a Tailscale connection.").assertExists()
        compose.onNodeWithText("Save").assertIsNotEnabled()
    }

    @Test
    fun `ledger sheet shows no note and saves normally on the tailnet`() {
        controller.get().setContent {
            VogelVaultTheme {
                LedgerSheet(
                    title = "Edit",
                    onDismissRequest = {},
                    actions = {
                        VaultButton(
                            label = "Save",
                            onClick = {},
                            enabled = writeControlEnabled(true, LocalOffTailnetWrites.current),
                        )
                    },
                ) { Text("Body") }
            }
        }
        settle()
        assertTrue(compose.onAllNodesWithTag(OFF_TAILNET_WRITE_NOTE_TEST_TAG).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("Save").assertIsEnabled()
    }

    @Test
    fun `add task sheet disables save and shows the note off tailnet`() {
        showAddTaskSheet(isOffTailnet = true)
        compose.onNodeWithText(string(R.string.tasks_save)).assertIsNotEnabled()
        compose.onNodeWithText("Saving needs a Tailscale connection.").assertExists()
    }

    @Test
    fun `add task sheet saves normally on the tailnet`() {
        showAddTaskSheet(isOffTailnet = false)
        compose.onNodeWithText(string(R.string.tasks_save)).assertIsEnabled()
        assertTrue(
            compose.onAllNodesWithText("Saving needs a Tailscale connection.").fetchSemanticsNodes().isEmpty(),
        )
    }

    private fun showAddTaskSheet(isOffTailnet: Boolean) {
        controller.get().setContent {
            VogelVaultTheme {
                AddTaskSheet(
                    owner = FamilyMember.VICTOR,
                    onDismiss = {},
                    onSaved = {},
                    onWriteSucceeded = {},
                    onCredentialRejected = { null },
                    isOffTailnet = isOffTailnet,
                )
            }
        }
        settle()
    }

    // ── Task screen ─────────────────────────────────────────────────────────

    private fun showTasks(state: VaultUiState, isOffTailnet: Boolean = false) {
        compose.runOnUiThread {
            controller.get().setContent {
                VogelVaultTheme {
                    LazyColumn(Modifier.fillMaxSize()) {
                        item {
                            TaskListsScreen(
                                state = state,
                                todos = listOf(todo),
                                onWriteSucceeded = {},
                                zoneId = ZoneOffset.UTC,
                                nowMillis = { now },
                                isOffTailnet = isOffTailnet,
                            )
                        }
                    }
                }
            }
        }
        settle()
    }

    private fun tasksState(failure: RowReadFailure?): VaultUiState {
        val base = stateWith(failure, Freshness.LIVE, now, Destination.TASKS)
        return base.copy(data = base.data.copy(todos = base.data.todos.copy(value = listOf(todo))))
    }

    @Test
    fun `task add toggle and note follow the off-tailnet state without a parameter`() {
        showTasks(tasksState(RowReadFailure.OFF_TAILNET))

        compose.onNodeWithText(string(R.string.tasks_add)).assertIsNotEnabled()
        compose.onNodeWithContentDescription(string(R.string.todo_mark_complete_named, todo.title))
            .assertIsNotEnabled()
        compose.onNodeWithText("Saving needs a Tailscale connection.").assertExists()
    }

    @Test
    fun `task controls follow the explicit off-tailnet parameter`() {
        showTasks(tasksState(null), isOffTailnet = true)

        compose.onNodeWithText(string(R.string.tasks_add)).assertIsNotEnabled()
        compose.onNodeWithContentDescription(string(R.string.todo_mark_complete_named, todo.title))
            .assertIsNotEnabled()
        compose.onNodeWithText("Saving needs a Tailscale connection.").assertExists()
    }

    @Test
    fun `task controls stay enabled on the tailnet`() {
        showTasks(tasksState(null))

        compose.onNodeWithText(string(R.string.tasks_add)).assertIsEnabled()
        compose.onNodeWithContentDescription(string(R.string.todo_mark_complete_named, todo.title))
            .assertIsEnabled()
        assertTrue(
            compose.onAllNodesWithText("Saving needs a Tailscale connection.").fetchSemanticsNodes().isEmpty(),
        )
    }

    @Test
    fun `transaction editor locks every write control off tailnet`() {
        val transaction = Transaction(
            id = "off-tailnet-transaction",
            date = "2027-01-15",
            merchant = "Neighborhood Market",
            amount = 1_250L,
            category = "Groceries",
            owner = FamilyMember.VICTOR,
            updatedAtMs = 1_800_000_000_000L,
        )
        controller.get().setContent {
            VogelVaultTheme {
                CompositionLocalProvider(LocalOffTailnetWrites provides true) {
                    TransactionDetailScreen(
                        transaction = transaction,
                        actions = object : TransactionActions {
                            override suspend fun save(
                                original: Transaction,
                                draft: TransactionDraft,
                            ): TransactionActionResult = TransactionActionResult.Success

                            override suspend fun delete(transaction: Transaction): TransactionActionResult =
                                TransactionActionResult.Success
                        },
                        onClose = {},
                        onChanged = {},
                    )
                }
            }
        }
        settle()
        compose.onNodeWithText("Edit").performClick()
        settle()
        compose.onNodeWithText("Saving needs a Tailscale connection.").assertExists()
        compose.onNodeWithText("Neighborhood Market").assertIsNotEnabled()
    }
}
