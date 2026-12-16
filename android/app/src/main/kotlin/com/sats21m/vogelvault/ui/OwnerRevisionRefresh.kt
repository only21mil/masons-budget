package com.sats21m.vogelvault.ui

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

internal const val OWNER_REVISION_POLL_MILLIS = 60_000L

internal class OwnerRevisionTracker {
    private var previous: com.sats21m.vogelvault.data.OwnerRevisions? = null

    fun update(current: com.sats21m.vogelvault.data.OwnerRevisions): Boolean {
        val changed = previous?.let { ownerRevisionsAdvanced(it, current) } ?: false
        previous = current
        return changed
    }

    fun seed(current: com.sats21m.vogelvault.data.OwnerRevisions) {
        previous = current
    }

    fun clear() {
        previous = null
    }
}

/** Probe immediately on resume, then once per minute while the STARTED scope lives. */
internal suspend fun pollOwnerRevisionsPeriodically(
    intervalMillis: Long = OWNER_REVISION_POLL_MILLIS,
    poll: suspend () -> Unit,
    wait: suspend (Long) -> Unit = { delay(it) },
) {
    require(intervalMillis > 0L)
    while (currentCoroutineContext().isActive) {
        poll()
        wait(intervalMillis)
    }
}
