package com.sats21m.vogelvault.data.cache

import com.sats21m.vogelvault.data.ConvexResult
import com.sats21m.vogelvault.data.ConvexFailure
import com.sats21m.vogelvault.data.BtcBillPayRow
import com.sats21m.vogelvault.data.BtcBalanceDocumentRow
import com.sats21m.vogelvault.data.BtcSnapshotMetadataRow
import com.sats21m.vogelvault.data.BudgetDocumentRow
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
import com.sats21m.vogelvault.data.toDomain
import com.sats21m.vogelvault.domain.BtcAccount
import com.sats21m.vogelvault.domain.BtcBalance
import com.sats21m.vogelvault.domain.BtcBillPay
import com.sats21m.vogelvault.domain.BtcTransfer
import com.sats21m.vogelvault.domain.BtcBuy
import com.sats21m.vogelvault.domain.Budget
import com.sats21m.vogelvault.domain.Custody
import com.sats21m.vogelvault.domain.FamilyMember
import com.sats21m.vogelvault.domain.FiatValuation
import com.sats21m.vogelvault.domain.Freshness
import com.sats21m.vogelvault.domain.ReadModel
import com.sats21m.vogelvault.domain.Slice
import com.sats21m.vogelvault.domain.TodoItem
import com.sats21m.vogelvault.domain.Transaction
import com.sats21m.vogelvault.domain.IncomeEntry
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.filterNotNull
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
    var budget: BudgetCacheRow? = null
    var income: List<IncomeCacheRow>? = null
    var btcBillPays: List<BtcBillPayCacheRow>? = null
    var btcTransfers: List<BtcTransferCacheRow>? = null
    var btcBalance: BtcBalanceCacheRow? = null
    var completeTransactions = false
    var completeTodos = false
    var completeBtcBuys = false
    var completeBtcAccounts = false
    var completeBudget = false
    var completeIncome = false
    var completeBtcBillPays = false
    var completeBtcTransfers = false
    var completeBtcBalance = false

    fun complete(): Boolean =
        completeTransactions && completeTodos && completeBtcBuys && completeBtcAccounts &&
            completeBudget && completeIncome && completeBtcBillPays && completeBtcTransfers &&
            completeBtcBalance && transactions != null && todos != null && btcBuys != null &&
            btcAccounts != null && budget != null && income != null && btcBillPays != null &&
            btcTransfers != null && btcBalance != null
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
        val budgetKey = CacheQueryKeys.budget(viewer.key, BudgetQueryScope.NET_WORTH.wireValue)
        val incomeKey = CacheQueryKeys.income(viewer.key)
        val btcBillPaysKey = CacheQueryKeys.btcBillPays(viewer.key, RowVisibilityScope.VISIBLE.cacheKey)
        val btcTransfersKey = CacheQueryKeys.btcTransfers(viewer.key, RowVisibilityScope.VISIBLE.cacheKey)
        val btcBalanceKey = CacheQueryKeys.btcBalance(viewer.key, RowVisibilityScope.NET_WORTH.cacheKey)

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
        val budget = combine(dao.observeBudget(budgetKey), dao.observeSnapshotState(budgetKey)) { row, snapshot ->
            cachedValue(CachePayloadCodec.decodeBudget(row?.payload), snapshot, "Convex rows · budget")
        }
        val income = combine(dao.observeIncome(incomeKey), dao.observeSnapshotState(incomeKey)) { rows, snapshot ->
            cachedSlice(rows.mapNotNull { CachePayloadCodec.decodeIncome(it.payload) }, snapshot, "Convex rows · income")
        }
        val btcBillPays = combine(dao.observeBtcBillPays(btcBillPaysKey), dao.observeSnapshotState(btcBillPaysKey)) { rows, snapshot ->
            cachedSlice(rows.mapNotNull { CachePayloadCodec.decodeBillPay(it.payload) }, snapshot, "Convex rows · bitcoin bill pays")
        }
        val btcTransfers = combine(dao.observeBtcTransfers(btcTransfersKey), dao.observeSnapshotState(btcTransfersKey)) { rows, snapshot ->
            cachedSlice(rows.mapNotNull { CachePayloadCodec.decodeTransfer(it.payload) }, snapshot, "Convex rows · bitcoin transfers")
        }
        val btcBalance = combine(dao.observeBtcBalance(btcBalanceKey), dao.observeSnapshotState(btcBalanceKey)) { row, snapshot ->
            cachedValue(CachePayloadCodec.decodeBalance(row?.payload), snapshot, "Convex rows · bitcoin balance")
        }

        val epochs = credentialEpochState ?: MutableStateFlow(credentialEpoch())
        return epochs.flatMapLatest { epoch ->
            val generation = dao.observeLatestGeneration(viewer.key, epoch)
            @Suppress("UNCHECKED_CAST")
            val slices: List<Flow<Any?>> = listOf(
                transactions, todos, btcBuys, btcAccounts, budget, income,
                btcBillPays, btcTransfers, btcBalance, generation,
            ).map { it as Flow<Any?> }
            combine(slices) { values ->
            val tx = values[0] as CachedSlice<Transaction>
            val task = values[1] as CachedSlice<TodoItem>
            val buys = values[2] as CachedSlice<BtcBuy>
            val accounts = values[3] as CachedSlice<BtcAccount>
            val budgetSlice = values[4] as CachedValue<Budget?>
            val incomeSlice = values[5] as CachedSlice<IncomeEntry>
            val billPaySlice = values[6] as CachedSlice<BtcBillPay>
            val transferSlice = values[7] as CachedSlice<BtcTransfer>
            val balanceSlice = values[8] as CachedValue<BtcBalance?>
            val committed = values[9] as CacheGeneration?
            if (committed == null) {
                return@combine CachedReadModel(
                    data = unavailableReadModel(NO_GENERATION),
                    staleAuthorization = false,
                )
            }
            val trustSlices = listOf(tx, task, buys, accounts, budgetSlice, incomeSlice, billPaySlice, transferSlice, balanceSlice)
            if (!trustSlicesMatchGeneration(committed.id, trustSlices)) {
                return@combine null
            }
            val staleAuthorization = trustSlices.any {
                when (it) {
                    is CachedSlice<*> -> it.unauthorized
                    is CachedValue<*> -> it.unauthorized
                    else -> false
                }
            }
            CachedReadModel(
                data =
                    ReadModel(
                        transactions = tx.slice,
                        budget = budgetSlice.slice,
                        btcAccounts = accounts.slice,
                        btcBuys = buys.slice,
                        todos = task.slice,
                        btcPriceCents = buys.slice.value.maxByOrNull { it.date }?.priceUsdCents ?: 0L,
                        btcPriceAsOf = buys.slice.value.maxByOrNull { it.date }?.date,
                        income = incomeSlice.slice,
                        btcBalance = balanceSlice.slice,
                        btcBalanceReadOwner = viewer.ledgerOwner.takeIf {
                            balanceSlice.slice.status == Freshness.STALE ||
                                balanceSlice.slice.status == Freshness.EMPTY
                        },
                        btcBillPays = billPaySlice.slice,
                        btcTransfers = transferSlice.slice,
                    ),
                staleAuthorization = staleAuthorization,
            )
            }.filterNotNull()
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
                        budget = requireNotNull(attempt.batch.budget),
                        income = requireNotNull(attempt.batch.income),
                        btcBillPays = requireNotNull(attempt.batch.btcBillPays),
                        btcTransfers = requireNotNull(attempt.batch.btcTransfers),
                        btcBalance = requireNotNull(attempt.batch.btcBalance),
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
        transactions, budget, income, todos, btcBuys, btcAccounts, btcBillPays, btcTransfers, btcBalance,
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
                                spendAmount = it.spendAmount,
                                displaySpendAmount = it.displaySpendAmount,
                                hasOppositeSpendSign = it.hasOppositeSpendSign,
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
    ): ConvexResult<RowSnapshot<IncomeRow>> {
        val result = remote.listIncome(viewer, month, limit)
        when (result) {
            is ConvexResult.Ok -> {
                batch.income = result.value.rows.map { IncomeCacheRow(it.toDomain(), clock()) }
                batch.completeIncome = result.value.complete
            }
            ConvexResult.Unauthorized -> markUnauthorized(CacheQueryKeys.income(viewer.key))
            is ConvexResult.Failed -> if (result.failure == ConvexFailure.ReadTokenInvalid) {
                onReadTokenInvalid(); markUnauthorizedSafely(CacheQueryKeys.income(viewer.key))
            }
            else -> Unit
        }
        return result
    }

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
    ): ConvexResult<RowSnapshot<BtcTransfer>> {
        val result = remote.listBtcTransfers(viewer, scope, month, limit)
        when (result) {
            is ConvexResult.Ok -> {
                batch.btcTransfers = result.value.rows.map { BtcTransferCacheRow(it, clock()) }
                batch.completeBtcTransfers = result.value.complete
            }
            ConvexResult.Unauthorized -> markUnauthorized(CacheQueryKeys.btcTransfers(viewer.key, scope.cacheKey))
            is ConvexResult.Failed -> if (result.failure == ConvexFailure.ReadTokenInvalid) {
                onReadTokenInvalid(); markUnauthorizedSafely(CacheQueryKeys.btcTransfers(viewer.key, scope.cacheKey))
            }
            else -> Unit
        }
        return result
    }

    override suspend fun listBtcBillPays(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<BtcBillPayRow>> {
        val result = remote.listBtcBillPays(viewer, scope, month, limit)
        when (result) {
            is ConvexResult.Ok -> {
                batch.btcBillPays = result.value.rows.map { BtcBillPayCacheRow(it.toDomain(), clock()) }
                batch.completeBtcBillPays = result.value.complete
            }
            ConvexResult.Unauthorized -> markUnauthorized(CacheQueryKeys.btcBillPays(viewer.key, scope.cacheKey))
            is ConvexResult.Failed -> if (result.failure == ConvexFailure.ReadTokenInvalid) {
                onReadTokenInvalid(); markUnauthorizedSafely(CacheQueryKeys.btcBillPays(viewer.key, scope.cacheKey))
            }
            else -> Unit
        }
        return result
    }

    override suspend fun getBudgetDocument(
        viewer: FamilyMember,
        scope: BudgetQueryScope,
    ): ConvexResult<BudgetDocumentSnapshot> {
        val result = remote.getBudgetDocument(viewer, scope)
        when (result) {
            is ConvexResult.Ok -> {
                batch.budget = BudgetCacheRow(result.value.document?.toDomain(), clock())
                batch.completeBudget = result.value.complete
            }
            ConvexResult.Unauthorized -> markUnauthorized(CacheQueryKeys.budget(viewer.key, scope.wireValue))
            is ConvexResult.Failed -> if (result.failure == ConvexFailure.ReadTokenInvalid) {
                onReadTokenInvalid(); markUnauthorizedSafely(CacheQueryKeys.budget(viewer.key, scope.wireValue))
            }
            else -> Unit
        }
        return result
    }

    override suspend fun getBtcSnapshotMetadata(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
    ): ConvexResult<RowSnapshot<BtcSnapshotMetadataRow>> =
        reportUnauthorized(remote.getBtcSnapshotMetadata(viewer, scope))

    override suspend fun listBtcBalanceDocuments(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
    ): ConvexResult<RowSnapshot<BtcBalanceDocumentRow>> {
        val result = remote.listBtcBalanceDocuments(viewer, scope)
        when (result) {
            is ConvexResult.Ok -> {
                val value = result.value.rows.singleOrNull()?.toDomain()
                batch.btcBalance = BtcBalanceCacheRow(value, clock())
                batch.completeBtcBalance = result.value.complete && result.value.rows.size <= 1
            }
            ConvexResult.Unauthorized -> markUnauthorized(CacheQueryKeys.btcBalance(viewer.key, scope.cacheKey))
            is ConvexResult.Failed -> if (result.failure == ConvexFailure.ReadTokenInvalid) {
                onReadTokenInvalid(); markUnauthorizedSafely(CacheQueryKeys.btcBalance(viewer.key, scope.cacheKey))
            }
            else -> Unit
        }
        return result
    }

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

private fun IncomeRow.toDomain() = IncomeEntry(
    id = id, date = date, month = month, amountCents = amountCents,
    sourceName = source, note = note, owner = owner,
)

private fun BtcBillPayRow.toDomain() = BtcBillPay(
    id = id, date = date, merchant = merchant, category = category,
    budgetEffect = budgetEffect, amountUsdCents = amountUsdCents,
    btcSpentSats = btcSpentSats, btcPriceCents = btcPriceCents,
    feeUsdCents = feeUsdCents, platform = platform, note = note,
    reference = reference, owner = owner, updatedAtMs = updatedAtMs,
)

private fun BtcBalanceDocumentRow.toDomain() = BtcBalance(
    owner = owner,
    asOf = asOf,
    accounts = accounts.map {
        BtcAccount(
            key = it.key, label = it.label, custody = it.custody,
            sats = it.sats, fiatCents = it.fiatCents, owner = owner,
            fiatValuation = it.fiatValuation,
        )
    },
    totalSats = totals.sats,
    fiatCents = totals.fiatCents,
    exchangeSats = totals.exchangeSats,
    selfCustodySats = totals.selfCustodySats,
    fiatValuation = totals.fiatValuation,
    balanceConfidence = balanceConfidence,
    updatedAtMs = updatedAtMs,
)

private data class CachedSlice<T>(
    val slice: Slice<List<T>>,
    val unauthorized: Boolean,
    val generation: Long?,
)

private data class CachedValue<T>(
    val slice: Slice<T>,
    val unauthorized: Boolean,
    val generation: Long?,
)

private fun <T> cachedValue(value: T, snapshot: QuerySnapshotEntity?, source: String): CachedValue<T> {
    val unauthorized = snapshot?.authorization == SnapshotAuthorization.UNAUTHORIZED ||
        snapshot?.freshness == SnapshotFreshness.STALE_AUTH
    val freshness = when {
        snapshot == null -> Freshness.EMPTY
        value == null -> Freshness.EMPTY
        else -> Freshness.STALE
    }
    return CachedValue(
        slice = Slice(freshness, value, snapshot?.activatedAtMs, "$source · cached"),
        unauthorized = unauthorized,
        generation = snapshot?.generation,
    )
}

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
        generation = snapshot?.generation,
    )
}

private fun trustSlicesMatchGeneration(generation: Long, slices: List<Any>): Boolean =
    slices.all {
        when (it) {
            is CachedSlice<*> -> it.generation == generation
            is CachedValue<*> -> it.generation == generation
            else -> false
        }
    }

private fun CachedTransactionEntity.toDomain() =
    Transaction(
        id = transactionId,
        date = date,
        merchant = merchant,
        amount = amountCents,
        category = category,
        card = card,
        spendAmount = spendAmount ?: if (com.sats21m.vogelvault.domain.isIncomeCategory(category)) 0L else amountCents,
        displaySpendAmount = displaySpendAmount ?: kotlin.math.abs(spendAmount ?: if (com.sats21m.vogelvault.domain.isIncomeCategory(category)) 0L else amountCents),
        canonicalHasOppositeSpendSign = hasOppositeSpendSign?.takeIf { it != (spendAmount ?: if (com.sats21m.vogelvault.domain.isIncomeCategory(category)) 0L else amountCents) < 0L },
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
