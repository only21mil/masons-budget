package com.sats21m.vogelvault.data

import com.sats21m.vogelvault.domain.FamilyMember

/** Failure is deliberately non-secret and stable for UI diagnostics. */
enum class PagedRowsFailure { REVISION_CHANGED, PAGE_CEILING, MALFORMED_PAYLOAD }

/** Pure cursor assembly used by every capped Android row query. */
internal object PagedRowAssembler {
    suspend fun <T> collect(
        owners: List<FamilyMember>,
        fetch: suspend (owner: FamilyMember, cursor: String?) -> PagedRows<T>,
        comparator: Comparator<T>,
        attempts: Int = 3,
        pageCeiling: Int = 200,
    ): Result<List<T>> {
        require(attempts in 1..3)
        require(pageCeiling in 1..200)
        repeat(attempts) {
            val rows = mutableListOf<T>()
            var restart = false
            for (owner in owners) {
                var cursor: String? = null
                var fence: Double? = null
                var pages = 0
                var done = false
                while (!done) {
                    if (++pages > pageCeiling) {
                        return Result.failure(IllegalStateException(PagedRowsFailure.PAGE_CEILING.name))
                    }
                    val page = runCatching { fetch(owner, cursor) }.getOrElse {
                        return Result.failure(IllegalStateException(PagedRowsFailure.MALFORMED_PAYLOAD.name))
                    }
                    if (page.owner != owner || page.contractVersion != 1 || page.domainRevision < 0.0) {
                        return Result.failure(IllegalStateException(PagedRowsFailure.MALFORMED_PAYLOAD.name))
                    }
                    if (fence == null) fence = page.domainRevision
                    else if (fence != page.domainRevision) {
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
