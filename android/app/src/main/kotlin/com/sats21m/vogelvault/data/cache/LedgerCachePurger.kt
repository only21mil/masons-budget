package com.sats21m.vogelvault.data.cache

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Orders ledger-cache purges ahead of every later cache commit.
 *
 * Purges and [CachedRowDataSource] commits share one [ledgerMutex], and a
 * coroutine mutex grants the lock first come, first served. [launch] starts the
 * purge `UNDISPATCHED`, so before it returns the purge either holds the mutex
 * or is already queued for it. The caller publishes configuration and then the
 * new credential epoch only after this queueing point, so any load that reads
 * the new epoch,
 * including the fallback retry after a rejected read token, queues its commit
 * behind this purge and can never be wiped by it.
 */
internal class LedgerCachePurger(
    private val ledgerMutex: Mutex,
    private val currentEpoch: () -> Long,
    private val clear: suspend () -> Unit,
) {
    private val latestRequestedEpoch = AtomicLong(Long.MIN_VALUE)

    /** Requests a purge for [epoch] and queues it on the ledger mutex before returning. */
    fun launch(
        scope: CoroutineScope,
        epoch: Long,
        purge: suspend (expectedEpoch: Long) -> Unit = { this.purge(it) },
    ): Job {
        latestRequestedEpoch.accumulateAndGet(epoch, ::maxOf)
        return scope.launch(start = CoroutineStart.UNDISPATCHED) { purge(epoch) }
    }

    /**
     * Clears the cache under the ledger mutex.
     *
     * A purge requested for [expectedEpoch] is skipped only when the credential
     * epoch has since moved on and a newer purge was requested; that newer purge
     * is queued behind this one and clears instead. [latestRequestedEpoch] also
     * keeps an undispatched purge from skipping itself while an old epoch is
     * still visible and a later request has already superseded it. An epoch
     * advance without a purge (for example a fresh bootstrap) never cancels a
     * pending purge, so a reset cannot leave the old ledger behind. A null epoch
     * always clears.
     */
    suspend fun purge(expectedEpoch: Long?) {
        ledgerMutex.withLock {
            val superseded = expectedEpoch != null &&
                currentEpoch() != expectedEpoch &&
                latestRequestedEpoch.get() > expectedEpoch
            if (!superseded) clear()
        }
    }
}
