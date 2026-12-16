package com.sats21m.vogelvault.data.cache

import com.sats21m.vogelvault.data.ConvexResult
import com.sats21m.vogelvault.data.ConvexFailure
import com.sats21m.vogelvault.data.BtcBillPayRow
import com.sats21m.vogelvault.data.BtcBalanceDocumentRow
import com.sats21m.vogelvault.data.BtcSnapshotMetadataRow
import com.sats21m.vogelvault.data.BudgetDocumentSnapshot
import com.sats21m.vogelvault.data.BudgetQueryScope
import com.sats21m.vogelvault.data.ConvexConfig
import com.sats21m.vogelvault.data.ConvexConfigSource
import com.sats21m.vogelvault.data.IncomeRow
import com.sats21m.vogelvault.data.RowQueryRepository
import com.sats21m.vogelvault.data.OwnerRevisions
import com.sats21m.vogelvault.data.RowReadModelLoader
import com.sats21m.vogelvault.data.RowSnapshot
import com.sats21m.vogelvault.data.RowVisibilityScope
import com.sats21m.vogelvault.domain.BtcAccount
import com.sats21m.vogelvault.domain.BtcTransfer
import com.sats21m.vogelvault.domain.BtcBuy
import com.sats21m.vogelvault.domain.Custody
import com.sats21m.vogelvault.domain.FamilyMember
import com.sats21m.vogelvault.domain.FiatValuation
import com.sats21m.vogelvault.domain.Freshness
import com.sats21m.vogelvault.domain.ReadModel
import com.sats21m.vogelvault.domain.Slice
import com.sats21m.vogelvault.domain.TodoItem
import com.sats21m.vogelvault.domain.Transaction
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers

data class CachedReadModel(
    val data: ReadModel,
    val staleAuthorization: Boolean,
)

data class LoadedReadModel(
    val data: ReadModel,
    val unauthorized: Boolean,
    val ownerRevisions: OwnerRevisions? = null,
)

/**
 * What the view model reads rows through: one live load per refresh plus a
 * cached observation that may serve as a stale fallback.
 */
interface RowDataSource {
    suspend fun probeOwnerRevisions(viewer: FamilyMember): ConvexResult<OwnerRevisions>

    fun observe(viewer: FamilyMember): Flow<CachedReadModel>

    suspend fun load(viewer: FamilyMember): LoadedReadModel
}

private class CacheBatch {
    var transactions: List<TransactionCacheRow>? = null
    var todos: List<TodoCacheRow>? = null
    var btcBuys: List<BtcBuyCacheRow>? = null
    var btcAccounts: List<BtcAccountCacheRow>? = null
    var completeTransactions = false
    var completeTodos = false
    var completeBtcBuys = false
    var completeBtcAccounts = false

    fun complete(): Boolean =
        completeTransactions && completeTodos && completeBtcBuys && completeBtcAccounts &&
            transactions != null && todos != null && btcBuys != null && btcAccounts != null
}

/**
 * Composes the direct row loader with stale-tolerant Room snapshots.
 *
 * The loader receives the original Convex results and therefore remains the
 * live source of truth. Its repository decorator stores each complete success
 * and invalidates the matching Room generation on authorization rejection.
 * Room observations are always marked stale because they are only a fallback,
 * never proof that a network read just succeeded.
 *
 * A null [dao] means the encrypted cache could not be opened. The source then
 * stays a live, uncached remote reader: loads run through [RowReadModelLoader]
 * exactly as before but are never persisted, and [observe] reports the cache as
 * unavailable instead of leaving every slice in `LOADING`.
 */
class CachedRowDataSource(
    private val remote: RowQueryRepository,
    private val dao: VaultCacheDao?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val configSource: ConvexConfigSource? = null,
    private val onUnauthorized: (ConvexConfig) -> Boolean = { false },
    private val onReadTokenInvalid: (ConvexConfig) -> Boolean = { false },
    private val credentialEpoch: () -> Long = { 0L },
    private val credentialEpochState: StateFlow<Long>? = null,
    private val ledgerMutex: Mutex = Mutex(),
) : RowDataSource {
    /** False when Room could not be opened and reads are served uncached. */
    internal val cacheAvailable: Boolean
        get() = dao != null

    override suspend fun probeOwnerRevisions(viewer: FamilyMember): ConvexResult<OwnerRevisions> =
        remote.probeOwnerRevisions(viewer)

    override fun observe(viewer: FamilyMember): Flow<CachedReadModel> {
        val dao = dao
            ?: return flowOf(
                CachedReadModel(
                    data = unavailableReadModel(CACHE_UNAVAILABLE),
                    staleAuthorization = false,
                ),
            )
        return observeRoom(dao, viewer)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeRoom(dao: VaultCacheDao, viewer: FamilyMember): Flow<CachedReadModel> {
        val transactionsKey = CacheQueryKeys.transactions(viewer.key)
        val todosKey = CacheQueryKeys.todos(viewer.key)
        val btcBuysKey = CacheQueryKeys.btcBuys(viewer.key, RowVisibilityScope.VISIBLE.cacheKey)
        val btcAccountsKey = CacheQueryKeys.btcAccounts(viewer.key, RowVisibilityScope.VISIBLE.cacheKey)

        val transactions =
            combine(
                dao.observeTransactions(transactionsKey),
                dao.observeSnapshotState(transactionsKey),
            ) { rows, snapshot ->
                cachedSlice(rows.map { it.toDomain() }, snapshot, "Convex rows · transactions")
            }
        val todos =
            combine(dao.observeTodos(todosKey), dao.observeSnapshotState(todosKey)) { rows, snapshot ->
                cachedSlice(rows.map { it.toDomain() }, snapshot, "Convex rows · todos")
            }
        val btcBuys =
            combine(dao.observeBtcBuys(btcBuysKey), dao.observeSnapshotState(btcBuysKey)) { rows, snapshot ->
                cachedSlice(rows.map { it.toDomain() }, snapshot, "Convex rows · bitcoin buys")
            }
        val btcAccounts =
            combine(
                dao.observeBtcAccounts(btcAccountsKey),
                dao.observeSnapshotState(btcAccountsKey),
            ) { rows, snapshot ->
                cachedSlice(rows.map { it.toDomain() }, snapshot, "Convex rows · bitcoin accounts")
            }

        val epochs = credentialEpochState ?: MutableStateFlow(credentialEpoch())
        return epochs.flatMapLatest { epoch ->
            val generation = dao.observeLatestGeneration(viewer.key, epoch)
            combine(transactions, todos, btcBuys, btcAccounts, generation) { tx, task, buys, accounts, committed ->
            if (committed == null) {
                return@combine CachedReadModel(
                    data = unavailableReadModel(NO_GENERATION),
                    staleAuthorization = false,
                )
            }
            val slices = listOf(tx, task, buys, accounts)
            CachedReadModel(
                data =
                    ReadModel(
                        transactions = tx.slice,
                        budget = Slice(Freshness.EMPTY, null, null, "Convex rows · budget not cached"),
                        btcAccounts = accounts.slice,
                        btcBuys = buys.slice,
                        todos = task.slice,
                        // Snapshot metadata/price is outside the Room cache landed in #58.
                        btcPriceCents = 0L,
                    ),
                staleAuthorization = slices.any { it.unauthorized },
            )
            }
        }
    }

    override suspend fun load(viewer: FamilyMember): LoadedReadModel {
        val startEpoch = credentialEpoch()
        val first = loadOnce(viewer)
        return if (first.retryWithFallback) {
            val retryEpoch = credentialEpoch()
            val retry = loadOnce(viewer)
            commitIfCurrent(viewer, retryEpoch, retry)
            retry.loaded
        } else {
            commitIfCurrent(viewer, startEpoch, first)
            first.loaded
        }
    }

    private suspend fun commitIfCurrent(viewer: FamilyMember, startEpoch: Long, attempt: LoadAttempt) {
        val dao = dao ?: return
        if (attempt.loaded.unauthorized || !attempt.loaded.data.isCompleteCacheGeneration() || !attempt.batch.complete()) return
        ledgerMutex.withLock {
            if (credentialEpoch() != startEpoch) return@withLock
            try {
                withContext(Dispatchers.IO) {
                    dao.commitCachedRows(
                        viewerKey = viewer.key,
                        credentialEpoch = startEpoch,
                        committedAtMs = clock(),
                        transactions = requireNotNull(attempt.batch.transactions),
                        todos = requireNotNull(attempt.batch.todos),
                        btcBuys = requireNotNull(attempt.batch.btcBuys),
                        btcAccounts = requireNotNull(attempt.batch.btcAccounts),
                    )
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                // The live read already succeeded and stays authoritative. A
                // cache that cannot be written (for example an SQLCipher key
                // mismatch) only loses the offline fallback, never the read.
                cacheLog.warning("Ledger cache commit skipped: ${error.javaClass.simpleName}")
            }
        }
    }

    private suspend fun loadOnce(viewer: FamilyMember): LoadAttempt {
        val unauthorized = AtomicBoolean(false)
        val readTokenInvalid = AtomicBoolean(false)
        val rejectionHandled = AtomicBoolean(false)
        val retryWithFallback = AtomicBoolean(false)
        val batch = CacheBatch()
        val requestConfig = configSource?.current()
        val cachingRepository =
            CachingRowQueryRepository(
                remote = remote,
                dao = dao,
                batch = batch,
                clock = clock,
                onUnauthorized = {
                    unauthorized.set(true)
                    if (requestConfig != null && rejectionHandled.compareAndSet(false, true)) {
                        retryWithFallback.set(onUnauthorized(requestConfig))
                    }
                },
                onReadTokenInvalid = {
                    unauthorized.set(true)
                    readTokenInvalid.set(true)
                    if (requestConfig != null && rejectionHandled.compareAndSet(false, true)) {
                        retryWithFallback.set(onReadTokenInvalid(requestConfig))
                    }
                },
            )
        val revisioned = RowReadModelLoader(cachingRepository, clock).loadWithOwnerRevisions(viewer)
        val data = revisioned.model
        val currentConfig = configSource?.current()
        val recoveredConcurrently =
            (unauthorized.get() || readTokenInvalid.get()) &&
                requestConfig != null &&
                currentConfig?.allowsRemoteRead == true &&
                !currentConfig.hasSameReadConfigurationAs(requestConfig)
        return LoadAttempt(
            loaded = LoadedReadModel(data, unauthorized.get(), revisioned.ownerRevisions),
            retryWithFallback = retryWithFallback.get() || recoveredConcurrently,
            batch = batch,
        )
    }
}

private fun ReadModel.isCompleteCacheGeneration(): Boolean =
    listOf(
        // Only these projections are persisted by VaultCacheDao. Budget,
        // income, balance, bill-pay, and transfer reads remain live-only, so
        // their disabled/error state must not prevent publishing a complete
        // Room generation for the cacheable ledger rows.
        transactions, btcAccounts, btcBuys, todos,
    ).all { it.status == Freshness.LIVE || it.status == Freshness.EMPTY }

private const val NO_GENERATION = "unavailable"
private const val CACHE_UNAVAILABLE = "cache unavailable"

private val cacheLog: Logger = Logger.getLogger(CachedRowDataSource::class.java.name)

private fun unavailableReadModel(reason: String): ReadModel {
    fun <T> unavailable(value: T, source: String) =
        Slice(Freshness.EMPTY, value, null, "$source · $reason")
    return ReadModel(
        transactions = unavailable(emptyList(), "Convex rows · transactions"),
        budget = unavailable(null, "Convex rows · budget"),
        btcAccounts = unavailable(emptyList(), "Convex rows · bitcoin accounts"),
        btcBuys = unavailable(emptyList(), "Convex rows · bitcoin buys"),
        todos = unavailable(emptyList(), "Convex rows · todos"),
        btcPriceCents = 0L,
        income = unavailable(emptyList(), "Convex rows · income"),
        btcBalance = unavailable(null, "Convex rows · bitcoin balance"),
        btcBillPays = unavailable(emptyList(), "Convex rows · bitcoin bill pays"),
        btcTransfers = unavailable(emptyList(), "Convex rows · bitcoin transfers"),
    )
}

private data class LoadAttempt(
    val loaded: LoadedReadModel,
    val retryWithFallback: Boolean,
    val batch: CacheBatch,
)

private class CachingRowQueryRepository(
    private val remote: RowQueryRepository,
    private val dao: VaultCacheDao?,
    private val batch: CacheBatch,
    private val clock: () -> Long,
    private val onUnauthorized: () -> Unit,
    private val onReadTokenInvalid: () -> Unit,
) : RowQueryRepository {

    override suspend fun listTransactions(
        viewer: FamilyMember,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<Transaction>> {
        val result = remote.listTransactions(viewer, month, limit)
        val key = CacheQueryKeys.transactions(viewer.key)
        when (result) {
            is ConvexResult.Ok -> {
                batch.transactions = result.value.rows.map {
                            TransactionCacheRow(
                                sourceFile = it.owner.key,
                                transactionId = it.id,
                                owner = it.owner,
                                date = it.date,
                                month = it.date.take(7),
                                merchant = it.merchant,
                                amountCents = it.amount,
                                category = it.category,
                                card = it.card,
                                note = it.note,
                                amountSats = it.amountSats,
                                bitcoinAccountKey = it.bitcoinAccountKey,
                                updatedAtMs = it.updatedAtMs,
                            )
                        }
                batch.completeTransactions = result.value.complete
            }
            ConvexResult.Unauthorized -> markUnauthorized(key)
            is ConvexResult.Failed -> if (result.failure == ConvexFailure.ReadTokenInvalid) {
                onReadTokenInvalid()
                markUnauthorizedSafely(key)
            }
            else -> Unit
        }
        return result
    }

    override suspend fun listTodos(
        viewer: FamilyMember,
        done: Boolean?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<TodoItem>> {
        val result = remote.listTodos(viewer, done, limit)
        val key = CacheQueryKeys.todos(viewer.key)
        when (result) {
            is ConvexResult.Ok -> {
                batch.todos = result.value.rows.map {
                            TodoCacheRow(
                                todoId = it.id,
                                owner = it.owner,
                                title = it.title,
                                done = it.done,
                                flagged = it.flagged,
                                lane = it.lane,
                                project = it.project,
                                area = it.area,
                                due = it.due,
                                notes = it.notes,
                                priority = it.priority,
                                createdAt = it.createdAt,
                                updatedAt = it.updatedAt,
                                completedAt = it.completedAt,
                                updatedAtMs = it.updatedAtMs,
                                sourceFile = "todos",
                            )
                        }
                batch.completeTodos = result.value.complete
            }
            ConvexResult.Unauthorized -> markUnauthorized(key)
            is ConvexResult.Failed -> if (result.failure == ConvexFailure.ReadTokenInvalid) {
                onReadTokenInvalid()
                markUnauthorizedSafely(key)
            }
            else -> Unit
        }
        return result
    }

    override suspend fun listIncome(
        viewer: FamilyMember,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<IncomeRow>> =
        reportUnauthorized(remote.listIncome(viewer, month, limit))

    override suspend fun listBtcBuys(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<BtcBuy>> {
        val result = remote.listBtcBuys(viewer, scope, month, limit)
        val key = CacheQueryKeys.btcBuys(viewer.key, scope.cacheKey)
        when (result) {
            is ConvexResult.Ok -> {
                batch.btcBuys = result.value.rows.map {
                            BtcBuyCacheRow(
                                sourceFile = it.owner.key,
                                buyId = it.id,
                                owner = it.owner,
                                date = it.date,
                                month = it.date.take(7),
                                source = it.source,
                                sats = it.sats,
                                priceUsdCents = it.priceUsdCents,
                                usdCents = it.usdCents,
                                feeUsdCents = it.feeUsdCents,
                                costBasisStatus = it.costBasisStatus,
                                // The row's server revision, matching the
                                // transaction rows' semantics — never a
                                // fetch-local timestamp.
                                updatedAtMs = it.updatedAtMs,
                            )
                        }
                batch.completeBtcBuys = result.value.complete
            }
            ConvexResult.Unauthorized -> markUnauthorized(key)
            is ConvexResult.Failed -> if (result.failure == ConvexFailure.ReadTokenInvalid) {
                onReadTokenInvalid()
                markUnauthorizedSafely(key)
            }
            else -> Unit
        }
        return result
    }

    override suspend fun listBtcAccounts(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        limit: Int?,
    ): ConvexResult<RowSnapshot<BtcAccount>> {
        val result = remote.listBtcAccounts(viewer, scope, limit)
        val key = CacheQueryKeys.btcAccounts(viewer.key, scope.cacheKey)
        when (result) {
            is ConvexResult.Ok -> {
                batch.btcAccounts = result.value.rows.map {
                            BtcAccountCacheRow(
                                owner = it.owner,
                                accountKey = it.key,
                                label = it.label,
                                custody = it.custody.key,
                                sats = it.sats,
                                fiatCents = it.fiatCents,
                                fiatAvailable = it.fiatValuation != null,
                                fiatPriceCents = it.fiatValuation?.priceCents,
                                fiatQuotedAt = it.fiatValuation?.quotedAt,
                                fiatSource = it.fiatValuation?.source,
                                fiatConfidence = it.fiatValuation?.confidence,
                                asOf = "",
                                schemaVersion = 0L,
                                sourceFile = it.owner.key,
                                updatedAtMs = clock(),
                            )
                        }
                batch.completeBtcAccounts = result.value.complete
            }
            ConvexResult.Unauthorized -> markUnauthorized(key)
            is ConvexResult.Failed -> if (result.failure == ConvexFailure.ReadTokenInvalid) {
                onReadTokenInvalid()
                markUnauthorizedSafely(key)
            }
            else -> Unit
        }
        return result
    }

    override suspend fun listBtcTransfers(
        viewer: FamilyMember, scope: RowVisibilityScope, month: String?, limit: Int?,
    ): ConvexResult<RowSnapshot<BtcTransfer>> =
        reportUnauthorized(remote.listBtcTransfers(viewer, scope, month, limit))

    override suspend fun listBtcBillPays(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<BtcBillPayRow>> =
        reportUnauthorized(remote.listBtcBillPays(viewer, scope, month, limit))

    override suspend fun getBudgetDocument(
        viewer: FamilyMember,
        scope: BudgetQueryScope,
    ): ConvexResult<BudgetDocumentSnapshot> =
        reportUnauthorized(remote.getBudgetDocument(viewer, scope))

    override suspend fun getBtcSnapshotMetadata(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
    ): ConvexResult<RowSnapshot<BtcSnapshotMetadataRow>> =
        reportUnauthorized(remote.getBtcSnapshotMetadata(viewer, scope))

    override suspend fun listBtcBalanceDocuments(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
    ): ConvexResult<RowSnapshot<BtcBalanceDocumentRow>> =
        reportUnauthorized(remote.listBtcBalanceDocuments(viewer, scope))

    private suspend fun markUnauthorized(queryKey: String) {
        onUnauthorized()
        markUnauthorizedSafely(queryKey)
    }

    private suspend fun markUnauthorizedSafely(queryKey: String) {
        try {
            dao?.markUnauthorized(queryKey, clock())
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            cacheLog.warning(
                "Ledger cache authorization marker skipped: ${error.javaClass.simpleName}",
            )
        }
    }

    private fun <T> reportUnauthorized(result: ConvexResult<T>): ConvexResult<T> {
        if (result === ConvexResult.Unauthorized) onUnauthorized()
        if (result is ConvexResult.Failed && result.failure == ConvexFailure.ReadTokenInvalid) {
            onReadTokenInvalid()
        }
        return result
    }
}

private val RowVisibilityScope.cacheKey: String
    get() =
        when (this) {
            RowVisibilityScope.VISIBLE -> "visible"
            RowVisibilityScope.NET_WORTH -> "netWorth"
        }

private fun RowSnapshot<*>.expectedCount(): Long? = if (complete) rows.size.toLong() else null

private data class CachedSlice<T>(
    val slice: Slice<List<T>>,
    val unauthorized: Boolean,
)

private fun <T> cachedSlice(
    rows: List<T>,
    snapshot: QuerySnapshotEntity?,
    source: String,
): CachedSlice<T> {
    val unauthorized =
        snapshot?.authorization == SnapshotAuthorization.UNAUTHORIZED ||
            snapshot?.freshness == SnapshotFreshness.STALE_AUTH
    val freshness =
        when {
            snapshot == null -> Freshness.EMPTY
            else -> Freshness.STALE
        }
    return CachedSlice(
        slice = Slice(freshness, rows, snapshot?.activatedAtMs, "$source · cached"),
        unauthorized = unauthorized,
    )
}

private fun CachedTransactionEntity.toDomain() =
    Transaction(
        id = transactionId,
        date = date,
        merchant = merchant,
        amount = amountCents,
        category = category,
        card = card,
        note = note,
        owner = owner,
        amountSats = amountSats,
        bitcoinAccountKey = bitcoinAccountKey,
        updatedAtMs = updatedAtMs,
    )

private fun CachedTodoEntity.toDomain() =
    TodoItem(
        id = todoId,
        title = title,
        done = done,
        project = project,
        area = area,
        due = due,
        flagged = flagged,
        owner = owner,
        lane = lane,
        notes = notes,
        priority = priority,
        createdAt = createdAt,
        updatedAt = updatedAt,
        completedAt = completedAt,
        updatedAtMs = updatedAtMs,
    )

private fun CachedBtcBuyEntity.toDomain() =
    BtcBuy(
        buyId,
        date,
        source,
        sats,
        priceUsdCents,
        usdCents,
        costBasisStatus,
        owner,
        feeUsdCents,
        updatedAtMs = updatedAtMs,
    )

private fun CachedBtcAccountEntity.toDomain() =
    BtcAccount(
        accountKey,
        label,
        requireNotNull(Custody.entries.firstOrNull { it.key == custody }) {
            "Unknown cached custody: $custody"
        },
        sats,
        fiatCents,
        owner,
        fiatValuation = if (fiatAvailable) {
            FiatValuation(
                cents = fiatCents,
                priceCents = fiatPriceCents,
                quotedAt = fiatQuotedAt,
                source = fiatSource,
                confidence = fiatConfidence,
            )
        } else {
            null
        },
    )
