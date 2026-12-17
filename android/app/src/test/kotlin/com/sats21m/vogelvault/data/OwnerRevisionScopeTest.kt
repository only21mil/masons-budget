package com.sats21m.vogelvault.data

import com.sats21m.vogelvault.domain.FamilyMember
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The owner-revision probe is scoped to one load through its coroutine
 * context, never to the process-wide repository. Both loads below are held
 * inside their probes at the same time, so a shared mutable scope would either
 * deadlock (one load waiting on the other's probe) or hand one load the other's
 * revisions.
 */
class OwnerRevisionScopeTest {
    @Test
    fun `overlapping loads for one viewer keep separate revision probes`() = runBlocking {
        val (server, loads) = overlappingLoads(FamilyMember.VICTOR, FamilyMember.VICTOR)

        assertEquals(2, server.ownerRevisionProbes)
        assertEquals(setOf(1.0, 2.0), loads.map { it.revisionValue() }.toSet())
        loads.forEach { assertEquals(FamilyMember.VICTOR, it.ownerRevisions?.viewer) }
    }

    @Test
    fun `overlapping loads for different viewers never share revisions`() = runBlocking {
        val (server, loads) = overlappingLoads(FamilyMember.VICTOR, FamilyMember.RACHEL)

        assertEquals(2, server.ownerRevisionProbes)
        assertEquals(
            listOf(FamilyMember.VICTOR, FamilyMember.RACHEL),
            loads.map { it.ownerRevisions?.viewer },
        )
        assertEquals(setOf(1.0, 2.0), loads.map { it.revisionValue() }.toSet())
    }

    private suspend fun overlappingLoads(
        first: FamilyMember,
        second: FamilyMember,
    ): Pair<PagedRowTestServer, List<RevisionedReadModel>> {
        val arrivals = AtomicInteger(0)
        val bothProbing = CompletableDeferred<Unit>()
        val server = PagedRowTestServer(ownerRevision = {
            val arrival = arrivals.incrementAndGet()
            if (arrival == 2) bothProbing.complete(Unit)
            withTimeout(10_000) { bothProbing.await() }
            arrival.toDouble()
        })
        val loader = RowReadModelLoader(PagedRowTestServer.repository(server), nowMillis = { 1L })
        val loads = coroutineScope {
            val a = async { loader.loadWithOwnerRevisions(first) }
            val b = async { loader.loadWithOwnerRevisions(second) }
            listOf(a.await(), b.await())
        }
        return server to loads
    }

    private fun RevisionedReadModel.revisionValue(): Double? =
        ownerRevisions?.owners?.map { it.revision }?.distinct()?.single()
}
