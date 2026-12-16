package com.sats21m.vogelvault.data.cache

import com.sats21m.vogelvault.advanceCredentialEpochInOrder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class LedgerCachePurgerTest {
    @Test
    fun `failed epoch persistence closes config and still queues purge`() {
        val events = mutableListOf<String>()
        assertFailsWith<IOException> {
            advanceCredentialEpochInOrder(
                currentEpoch = { 4L },
                persistEpoch = { throw IOException("commit failed") },
                enqueuePurge = { events += "purge" },
                publishConfig = { events += "new-config" },
                publishEpoch = { events += "epoch-$it" },
                onPersistFailure = { events += "closed" },
            )
        }
        assertEquals(listOf("purge", "closed", "epoch-5"), events)
    }

    @Test
    fun `epoch advance publishes persist purge config and epoch in order`() {
        val events = mutableListOf<String>()
        var reads = 0
        var persisted: Long? = null
        var published: Long? = null

        val next = advanceCredentialEpochInOrder(
            currentEpoch = {
                reads += 1
                7L
            },
            persistEpoch = {
                persisted = it
                events += "persist"
            },
            enqueuePurge = {
                check(persisted == 8L)
                events += "purge-queued"
            },
            publishConfig = {
                events += "config-published"
            },
            publishEpoch = {
                published = it
                events += "epoch-published"
            },
        )

        assertEquals(1, reads)
        assertEquals(8L, next)
        assertEquals(8L, persisted)
        assertEquals(8L, published)
        assertEquals(
            listOf("persist", "purge-queued", "config-published", "epoch-published"),
            events,
        )
    }

    @Test
    fun `a queued purge runs before the fallback retry commit at the advanced epoch`() = runBlocking {
        val events = Collections.synchronizedList(mutableListOf<String>())
        val mutex = Mutex()
        var epoch = 1L
        val purger = LedgerCachePurger(mutex, currentEpoch = { epoch }, clear = { events += "purge" })
        // The purge scope's only thread is blocked, as a busy main thread
        // would be: the purge can only order itself by queueing on the mutex.
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        executor.execute { release.await(10, TimeUnit.SECONDS) }
        val purgeScope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
        try {
            mutex.lock() // an older-epoch commit is still in flight
            val purge = purger.launch(purgeScope, epoch = 2L)
            epoch = 2L // the epoch publishes after the purge is queued
            // The retry reads epoch 2 and queues its commit after the purge request.
            val retry = launch(start = CoroutineStart.UNDISPATCHED) {
                mutex.withLock { if (epoch == 2L) events += "retry-commit" }
            }
            mutex.unlock()
            release.countDown()
            purge.join()
            retry.join()

            assertEquals(listOf("purge", "retry-commit"), events.toList())
        } finally {
            purgeScope.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun `a purge superseded by a newer purge is skipped`() = runBlocking {
        val events = mutableListOf<Long>()
        var epoch = 1L
        val purger = LedgerCachePurger(Mutex(), currentEpoch = { epoch }, clear = { events += epoch })
        val idle = CoroutineScope(SupervisorJob())
        try {
            // Request both purges without running them, then run them in order.
            purger.launch(idle, epoch = 1L) { }
            purger.launch(idle, epoch = 2L) { }
            epoch = 2L

            purger.purge(expectedEpoch = 1L)
            purger.purge(expectedEpoch = 2L)

            assertEquals(listOf(2L), events)
        } finally {
            idle.cancel()
        }
    }

    @Test
    fun `an epoch advance without a newer purge never cancels a pending purge`() = runBlocking {
        var cleared = 0
        var epoch = 1L
        val purger = LedgerCachePurger(Mutex(), currentEpoch = { epoch }, clear = { cleared += 1 })
        val idle = CoroutineScope(SupervisorJob())
        try {
            purger.launch(idle, epoch = 1L) { }
            epoch = 2L // an epoch advance without a newer purge request

            purger.purge(expectedEpoch = 1L)
            purger.purge(expectedEpoch = null)

            assertEquals(2, cleared)
        } finally {
            idle.cancel()
        }
    }
}
