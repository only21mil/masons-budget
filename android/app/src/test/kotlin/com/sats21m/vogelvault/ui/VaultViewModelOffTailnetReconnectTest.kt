package com.sats21m.vogelvault.ui

import android.os.Looper
import com.sats21m.vogelvault.data.ConvexResult
import com.sats21m.vogelvault.data.OwnerRevision
import com.sats21m.vogelvault.data.OwnerRevisions
import com.sats21m.vogelvault.data.RowReadFailure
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VaultViewModelOffTailnetReconnectTest {
    /** A row source whose reachability the test flips; the owner revision never changes. */
    private class FlippingRows : RowDataSource {
        @Volatile var offTailnet = true
        @Volatile var loads = 0

        override suspend fun probeOwnerRevisions(viewer: FamilyMember): ConvexResult<OwnerRevisions> =
            if (offTailnet) {
                ConvexResult.Disabled
            } else {
                ConvexResult.Ok(
                    OwnerRevisions(
                        contractVersion = 1,
                        viewer = viewer,
                        owners = listOf(OwnerRevision(viewer, 7.0, emptyMap(), 1.0)),
                    ),
                )
            }

        override fun observe(viewer: FamilyMember): Flow<CachedReadModel> = emptyFlow()

        override suspend fun load(viewer: FamilyMember): LoadedReadModel {
            loads += 1
            val live = Fixtures.envelope(viewer, Freshness.LIVE)
            if (!offTailnet) return LoadedReadModel(live, unauthorized = false)
            // The same shape the row loader publishes for an unreachable tailnet host.
            val unreachable = live.copy(
                transactions = live.transactions.copy(
                    status = Freshness.STALE,
                    source = RowReadFailure.OFF_TAILNET.attachTo("Convex rows · transactions"),
                ),
            )
            return LoadedReadModel(unreachable, unauthorized = false)
        }
    }

    @Test
    fun `reconnecting clears the off-tailnet state even when no revision advanced`() {
        val rows = FlippingRows()
        val model = VaultViewModel(rowSource = rows)
        awaitState(model) { it.primaryRowReadFailure == RowReadFailure.OFF_TAILNET }
        assertTrue(model.state.value.writesUnavailableOffTailnet)
        val loadsWhileOffline = rows.loads

        runBlocking {
            // Still off Tailscale: the probe fails, nothing refreshes, writes stay unavailable.
            assertFalse(model.pollOwnerRevisionsAndRefresh())
        }
        assertEquals(loadsWhileOffline, rows.loads)
        assertTrue(model.state.value.writesUnavailableOffTailnet)

        rows.offTailnet = false
        runBlocking {
            assertTrue(
                model.pollOwnerRevisionsAndRefresh(),
                "the first successful probe after an off-tailnet read must refresh",
            )
        }
        awaitState(model) { it.primaryRowReadFailure == null }

        val state = model.state.value
        assertFalse(state.writesUnavailableOffTailnet)
        assertEquals(Freshness.LIVE, state.data.transactions.status)
        assertTrue(rows.loads > loadsWhileOffline)

        runBlocking {
            // Online with an unchanged revision is an ordinary quiet poll again.
            assertFalse(model.pollOwnerRevisionsAndRefresh())
        }
    }

    @Test
    fun `resetting a child-bound phone drops the bound profile in the same process`() {
        var bound: FamilyMember? = FamilyMember.MASON
        val effectiveReadReady = MutableStateFlow(true)
        val model = VaultViewModel(
            effectiveReadReady = effectiveReadReady,
            boundProfileProvider = { bound },
        )
        assertEquals(FamilyMember.MASON, model.state.value.boundProfile)
        assertEquals(listOf(FamilyMember.MASON), model.state.value.switchTargets)

        // Reset removes the stored credential, so the provider no longer reports a binding.
        bound = null
        effectiveReadReady.value = false
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(model.state.value.boundProfile)
        assertTrue(model.state.value.switchTargets.size > 1, "the child lock must not outlive the pairing")

        effectiveReadReady.value = true
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(model.state.value.boundProfile)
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
