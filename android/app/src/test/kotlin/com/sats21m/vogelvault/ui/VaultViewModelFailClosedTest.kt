package com.sats21m.vogelvault.ui

import android.database.sqlite.SQLiteException
import android.os.Looper
import com.sats21m.vogelvault.data.ConvexResult
import com.sats21m.vogelvault.data.FinanceReadSource
import com.sats21m.vogelvault.data.LoadedFinanceRead
import com.sats21m.vogelvault.data.OwnerRevision
import com.sats21m.vogelvault.data.OwnerRevisions
import com.sats21m.vogelvault.data.RowReadDiagnostic
import com.sats21m.vogelvault.data.RowReadFailure
import com.sats21m.vogelvault.data.RowReadProjection
import com.sats21m.vogelvault.data.cache.CachedReadModel
import com.sats21m.vogelvault.data.cache.LoadedReadModel
import com.sats21m.vogelvault.data.cache.RowDataSource
import com.sats21m.vogelvault.domain.FamilyMember
import com.sats21m.vogelvault.domain.Fixtures
import com.sats21m.vogelvault.domain.Freshness
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VaultViewModelFailClosedTest {
    @Test
    fun `unreadable cache and a throwing finance read fail closed without crashing`() {
        val live = Fixtures.envelope(FamilyMember.VICTOR, Freshness.LIVE)
        val rows = object : RowDataSource {
            override suspend fun probeOwnerRevisions(viewer: FamilyMember): ConvexResult<OwnerRevisions> =
                ConvexResult.Disabled

            // A lazy SQLCipher open with the wrong key fails inside the Room flow.
            override fun observe(viewer: FamilyMember): Flow<CachedReadModel> =
                flow { throw SQLiteException("file is not a database") }

            override suspend fun load(viewer: FamilyMember): LoadedReadModel =
                LoadedReadModel(live, unauthorized = false)
        }
        val finance = object : FinanceReadSource {
            override suspend fun load(viewer: FamilyMember): LoadedFinanceRead =
                throw SQLiteException("finance cache unreadable")
        }

        val model = VaultViewModel(rowSource = rows, financeSource = finance)
        awaitState(model) {
            it.data.transactions.status != Freshness.LOADING && it.financeStatus != Freshness.LOADING
        }

        val state = model.state.value
        // Live rows still render; the unreadable cache only lost its fallback.
        assertEquals(live.transactions, state.data.transactions)
        assertEquals(live.todos, state.data.todos)
        assertEquals(Freshness.ERROR, state.financeStatus)
        assertEquals(Freshness.ERROR, state.marketQuoteStatus)
        assertNull(state.financeDocument)
        assertNull(state.marketQuotes)
        assertTrue(
            RowReadDiagnostic(RowReadProjection.FINANCE, RowReadFailure.MALFORMED_PAYLOAD) in
                state.financeReadDiagnostics,
        )
    }

    @Test
    fun `a refused profile switch keeps the owner revision baseline`() {
        var revision = 1.0
        val rows = object : RowDataSource {
            override suspend fun probeOwnerRevisions(viewer: FamilyMember): ConvexResult<OwnerRevisions> =
                ConvexResult.Ok(
                    OwnerRevisions(
                        contractVersion = 1,
                        viewer = viewer,
                        owners = listOf(OwnerRevision(viewer, revision, emptyMap(), 1.0)),
                    ),
                )

            override fun observe(viewer: FamilyMember): Flow<CachedReadModel> = emptyFlow()

            override suspend fun load(viewer: FamilyMember): LoadedReadModel =
                LoadedReadModel(Fixtures.envelope(viewer, Freshness.LIVE), unauthorized = false)
        }
        // A child-bound device can never switch profiles.
        val model = VaultViewModel(rowSource = rows, boundProfileProvider = { FamilyMember.MASON })

        runBlocking {
            assertFalse(model.pollOwnerRevisionsAndRefresh(), "the first probe only sets a baseline")
            model.switchProfile(FamilyMember.VICTOR)
            assertEquals(FamilyMember.MASON, model.state.value.activeProfile)

            revision = 2.0
            assertTrue(
                model.pollOwnerRevisionsAndRefresh(),
                "a refused switch must not discard the baseline, hiding this advance",
            )
        }
    }

    private fun awaitState(model: VaultViewModel, settled: (VaultUiState) -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!settled(model.state.value)) {
            check(System.nanoTime() < deadline) { "view model state never settled: ${model.state.value}" }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }
}
