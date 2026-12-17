package com.sats21m.vogelvault.data

import com.sats21m.vogelvault.domain.FamilyMember
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class PagedRowAssemblerTest {
    @Test
    fun `assembles deterministic 2150 row fixture`() = runBlocking {
        val rows = (0 until 2_150).map { "tx-%04d".format(it) }
        val result = PagedRowAssembler.collect(
            owners = listOf(FamilyMember.VICTOR),
            fetch = { owner, cursor ->
                val start = cursor?.toInt() ?: 0
                val end = minOf(start + 250, rows.size)
                PagedRows(1, owner, rows.subList(start, end), end.takeUnless { it == rows.size }?.toString(), end == rows.size, 7.0)
            },
            comparator = compareByDescending<String> { it },
        ).getOrThrow()
        assertEquals(2_150, result.size)
        assertEquals("tx-2149", result.first())
        assertEquals("tx-0000", result.last())
    }

    @Test
    fun `revision change restarts and eventually fails closed`() = runBlocking {
        var calls = 0
        val failure = PagedRowAssembler.collect(
            owners = listOf(FamilyMember.VICTOR),
            fetch = { owner, cursor ->
                calls++
                val first = cursor == null
                PagedRows(1, owner, listOf(calls), if (first) "next" else null, !first, if (first) 1.0 else 2.0)
            },
            comparator = compareBy<Int> { it },
        ).exceptionOrNull()
        assertEquals(PagedRowsFailure.REVISION_CHANGED.name, failure?.message)
    }

    @Test
    fun `two hundred page ceiling fails closed`() = runBlocking {
        val failure = PagedRowAssembler.collect(
            owners = listOf(FamilyMember.VICTOR),
            fetch = { owner, cursor ->
                val next = (cursor?.toInt() ?: 0) + 1
                PagedRows(1, owner, listOf(next), next.toString(), false, 1.0)
            },
            comparator = compareBy<Int> { it },
        ).exceptionOrNull()
        assertEquals(PagedRowsFailure.PAGE_CEILING.name, failure?.message)
    }

    @Test
    fun `done page that still carries a cursor is malformed`() = runBlocking {
        var calls = 0
        val failure = PagedRowAssembler.collect(
            owners = listOf(FamilyMember.VICTOR),
            fetch = { owner, _ ->
                calls++
                PagedRows(1, owner, listOf(calls), "dangling-cursor", true, 1.0)
            },
            comparator = compareBy<Int> { it },
        ).exceptionOrNull()
        assertEquals(PagedRowsFailure.MALFORMED_PAYLOAD.name, failure?.message)
        assertEquals(1, calls)
    }

    @Test
    fun `cancellation from a page fetch is rethrown rather than reported as malformed`() {
        assertFailsWith<CancellationException> {
            runBlocking {
                PagedRowAssembler.collect(
                    owners = listOf(FamilyMember.VICTOR),
                    fetch = { _, _ -> throw CancellationException("load cancelled") },
                    comparator = compareBy<Int> { it },
                )
            }
        }
    }

    @Test
    fun `one shared fence restarts a second partition that moved to a newer revision`() = runBlocking {
        val fence = PagedRowsRevisionFence()
        val first = PagedRowAssembler.collect(
            owners = listOf(FamilyMember.VICTOR),
            fetch = { owner, _ -> PagedRows(1, owner, listOf(1), null, true, 4.0) },
            comparator = compareBy<Int> { it },
            attempts = 1,
            revisionFence = fence,
        )
        val second = PagedRowAssembler.collect(
            owners = listOf(FamilyMember.VICTOR),
            fetch = { owner, _ -> PagedRows(1, owner, listOf(2), null, true, 5.0) },
            comparator = compareBy<Int> { it },
            attempts = 1,
            revisionFence = fence,
        )
        assertEquals(listOf(1), first.getOrThrow())
        assertEquals(PagedRowsFailure.REVISION_CHANGED.name, second.exceptionOrNull()?.message)
    }

    @Test
    fun `todo open and completed partitions share one two hundred page ceiling`() = runBlocking {
        val counter = PagedRowsPageCounter(200)

        suspend fun collectPartition(pageCount: Int): Result<List<Int>> =
            PagedRowAssembler.collect(
                owners = listOf(FamilyMember.VICTOR),
                fetch = { owner, cursor ->
                    val page = cursor?.toInt() ?: 0
                    val next = page + 1
                    PagedRows(
                        contractVersion = 1,
                        owner = owner,
                        rows = listOf(next),
                        nextCursor = next.toString().takeUnless { next == pageCount },
                        isDone = next == pageCount,
                        domainRevision = 1.0,
                    )
                },
                comparator = compareBy<Int> { it },
                attempts = 1,
                pageCounter = counter,
            )

        assertEquals(120, collectPartition(120).getOrThrow().size)
        assertEquals(PagedRowsFailure.PAGE_CEILING.name, collectPartition(81).exceptionOrNull()?.message)
    }

    @Test
    fun `default counter resets per owner`() = runBlocking {
        val result = PagedRowAssembler.collect(
            owners = listOf(FamilyMember.VICTOR, FamilyMember.MASON),
            fetch = { owner, cursor ->
                val page = cursor?.toInt() ?: 0
                val next = page + 1
                PagedRows(
                    contractVersion = 1,
                    owner = owner,
                    rows = listOf(owner.key to next),
                    nextCursor = next.toString().takeUnless { next == 150 },
                    isDone = next == 150,
                    domainRevision = 1.0,
                )
            },
            comparator = compareBy<Pair<String, Int>> { it.first }.thenBy { it.second },
            pageCounter = null,
        )

        assertEquals(300, result.getOrThrow().size)
    }

    @Test
    fun `one owner over the default page ceiling fails closed`() = runBlocking {
        val failure = PagedRowAssembler.collect(
            owners = listOf(FamilyMember.VICTOR),
            fetch = { owner, cursor ->
                val page = cursor?.toInt() ?: 0
                val next = page + 1
                PagedRows(1, owner, listOf(next), next.toString(), false, 1.0)
            },
            comparator = compareBy<Int> { it },
        ).exceptionOrNull()

        assertEquals(PagedRowsFailure.PAGE_CEILING.name, failure?.message)
    }

    @Test
    fun `default counter resets after a revision drift restart`() = runBlocking {
        var calls = 0
        var firstAttempt = true
        val result = PagedRowAssembler.collect(
            owners = listOf(FamilyMember.VICTOR),
            fetch = { owner, cursor ->
                calls++
                val page = cursor?.toInt() ?: 0
                val next = page + 1
                val driftingPage = firstAttempt && next == 151
                if (driftingPage) firstAttempt = false
                val targetPages = if (firstAttempt) 151 else 150
                PagedRows(
                    contractVersion = 1,
                    owner = owner,
                    rows = listOf(next),
                    nextCursor = next.toString().takeUnless { next == targetPages },
                    isDone = next == targetPages,
                    domainRevision = if (driftingPage) 2.0 else if (firstAttempt) 1.0 else 3.0,
                )
            },
            comparator = compareBy<Int> { it },
        )

        assertEquals(150, result.getOrThrow().size)
        assertEquals(301, calls)
    }
}
