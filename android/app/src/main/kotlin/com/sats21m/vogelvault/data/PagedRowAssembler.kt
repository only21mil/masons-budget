package com.sats21m.vogelvault.data

import com.sats21m.vogelvault.domain.FamilyMember
import kotlin.coroutines.cancellation.CancellationException

/** Failure is deliberately non-secret and stable for UI diagnostics. */
enum class PagedRowsFailure { REVISION_CHANGED, PAGE_CEILING, MALFORMED_PAYLOAD }

internal class PagedRowsFetchException(val result: ConvexResult<*>) : RuntimeException()

/**
 * Pins several paged reads to one domain revision.
 *
 * The first accepted page sets the revision. A fence is single-use: callers
 * that restart after a drift must create a fresh fence, or every retry would
 * stay pinned to the superseded revision.
 */
internal class PagedRowsRevisionFence {
    private var revision: Double? = null

    fun accepts(next: Double): Boolean {
        if (revision == null) revision = next
        return revision == next
    }
}

/** Shared page budget for logically related partitions of one read. */
internal class PagedRowsPageCounter(private val ceiling: Int) {
    private var pages = 0

    fun take(): Boolean = ++pages <= ceiling
}

/** Pure cursor assembly used by every capped Android row query. */
internal object PagedRowAssembler {
    suspend fun <T> collect(
        owners: List<FamilyMember>,
        fetch: suspend (owner: FamilyMember, cursor: String?) -> PagedRows<T>,
        comparator: Comparator<T>,
        attempts: Int = 3,
        pageCeiling: Int = 200,
        revisionFence: PagedRowsRevisionFence? = null,
        pageCounter: PagedRowsPageCounter? = null,
    ): Result<List<T>> {
        require(attempts in 1..3)
        require(pageCeiling in 1..200)
        repeat(attempts) {
            val rows = mutableListOf<T>()
            var restart = false
            for (owner in owners) {
                val ownerCounter = pageCounter ?: PagedRowsPageCounter(pageCeiling)
                var cursor: String? = null
                var fence: Double? = null
                var done = false
                while (!done) {
                    val withinCeiling = ownerCounter.take()
                    if (!withinCeiling) {
                        return Result.failure(IllegalStateException(PagedRowsFailure.PAGE_CEILING.name))
                    }
                    val page = try {
                        fetch(owner, cursor)
                    } catch (cancellation: CancellationException) {
                        throw cancellation
                    } catch (error: PagedRowsFetchException) {
                        return Result.failure(error)
                    } catch (_: Throwable) {
                        return Result.failure(IllegalStateException(PagedRowsFailure.MALFORMED_PAYLOAD.name))
                    }
                    if (page.owner != owner || page.contractVersion != 1 || page.domainRevision < 0.0) {
                        return Result.failure(IllegalStateException(PagedRowsFailure.MALFORMED_PAYLOAD.name))
                    }
                    // A page is either the last one (no cursor) or has a next
                    // cursor; either contradiction is a malformed page.
                    if (page.isDone != (page.nextCursor == null)) {
                        return Result.failure(IllegalStateException(PagedRowsFailure.MALFORMED_PAYLOAD.name))
                    }
                    if (fence == null) {
                        fence = page.domainRevision
                    } else if (fence != page.domainRevision) {
                        restart = true
                        break
                    }
                    if (revisionFence != null && !revisionFence.accepts(page.domainRevision)) {
                        restart = true
                        break
                    }
                    rows += page.rows
                    cursor = page.nextCursor
                    done = page.isDone
                }
                if (restart) break
            }
            if (!restart) return Result.success(rows.sortedWith(comparator))
        }
        return Result.failure(IllegalStateException(PagedRowsFailure.REVISION_CHANGED.name))
    }
}
