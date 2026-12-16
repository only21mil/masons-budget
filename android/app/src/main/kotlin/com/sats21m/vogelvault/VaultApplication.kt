package com.sats21m.vogelvault

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.CheckResult
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.CreationExtras
import com.sats21m.vogelvault.data.DeviceCapabilities
import com.sats21m.vogelvault.data.DeviceCapability
import com.sats21m.vogelvault.data.ConvexConfig
import com.sats21m.vogelvault.data.ConvexDeviceMutationClient
import com.sats21m.vogelvault.data.ConvexReadBootstrapRepository
import com.sats21m.vogelvault.data.ConvexResult
import com.sats21m.vogelvault.data.BudgetCategoryDeletionGateway
import com.sats21m.vogelvault.data.BudgetPlanCarryGateway
import com.sats21m.vogelvault.data.FinanceQueryRepositories
import com.sats21m.vogelvault.data.MutableConvexConfigSource
import com.sats21m.vogelvault.data.RecoveringFinanceReadSource
import com.sats21m.vogelvault.data.RowQueryRepositories
import com.sats21m.vogelvault.data.SecureConvexConfigSource
import com.sats21m.vogelvault.data.SecureConvexDeviceCredentialSource
import com.sats21m.vogelvault.data.ReadBootstrapStatus
import com.sats21m.vogelvault.data.cache.CachedRowDataSource
import com.sats21m.vogelvault.data.cache.LedgerCachePurger
import com.sats21m.vogelvault.data.cache.VaultCacheDao
import com.sats21m.vogelvault.data.cache.VaultDatabase
import com.sats21m.vogelvault.domain.FamilyMember
import com.sats21m.vogelvault.ui.BtcBillPayMutationGateway
import com.sats21m.vogelvault.ui.BtcBuyIncomeMutationGateway
import com.sats21m.vogelvault.ui.ConvexTransactionActions
import com.sats21m.vogelvault.ui.BtcTransferMutationGateway
import com.sats21m.vogelvault.ui.PaymentSourceStore
import com.sats21m.vogelvault.ui.TransactionDeviceMutationGateway
import com.sats21m.vogelvault.ui.TodoMutationGateway
import com.sats21m.vogelvault.ui.VaultViewModel
import java.io.IOException
import java.util.UUID
import java.util.logging.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex

/**
 * Application-owned identity leases for drafts awaiting a definitive server
 * acceptance, one pending id per caller-provided lease scope. Ambiguous retries
 * deliberately reuse the scope's id so Convex supersedes the same row instead
 * of inserting another one. When backed by preferences, leases survive process
 * death. Each lease scope keeps pending ids independent across surfaces and
 * profiles. Pre-scope Bitcoin-buy markers are deliberately ignored because
 * their missing surface and profile identity makes safe ownership impossible.
 *
 * The scope is usually the server's natural source-file idempotency domain, but
 * Bitcoin buys need a narrower explicit scope because standalone and
 * income-linked writes can share a source file and adult profiles share the
 * canonical Victor owner. Callers must use the same scope for acquisition and
 * compare-and-clear release.
 */
internal class TransactionDraftIdStore(
    private val preferences: SharedPreferences? = null,
) {
    private val lock = Any()
    private val pendingIdsByScope =
        preferences
            ?.all
            ?.mapNotNull { (scope, value) ->
                (value as? String)?.let { pendingId -> scope to pendingId }
            }
            ?.toMap()
            ?.toMutableMap()
            ?: mutableMapOf()

    fun currentId(scope: String, newId: () -> String = { "android-${UUID.randomUUID()}" }): String = synchronized(lock) {
        pendingIdsByScope[scope]
            ?: newId().also { pendingId ->
                if (preferences != null) {
                    check(preferences.edit().putString(scope, pendingId).commit()) {
                        "pending draft id could not be persisted"
                    }
                }
                pendingIdsByScope[scope] = pendingId
            }
    }

    /**
     * Compare-and-clear within one scope: releases the scope's pending id only
     * when it is still the id that was accepted.
     *
     * A blind clear loses a race. Two overlapping requests can carry the same
     * id X (dismiss, reopen, retry before the first returns) and Convex accepts
     * both idempotently. The first Ok clears X, the user starts the next
     * operation and takes Y, then the delayed second Ok arrives — a blind clear
     * would drop Y even though nothing accepted it, and the operation after
     * that would mint a third id and duplicate the row. Scoping the clear stops
     * the cross-profile variant: an acceptance under one sourceFile can never
     * release another sourceFile's lease, even for an equal id.
     */
    @CheckResult
    fun rotateAfterAcceptance(scope: String, acceptedId: String): Boolean =
        synchronized(lock) {
            if (pendingIdsByScope[scope] != acceptedId) return@synchronized true
            val removed = preferences?.edit()?.remove(scope)?.commit() ?: true
            if (removed) {
                pendingIdsByScope.remove(scope)
            }
            removed
        }
}

internal sealed interface DraftIdWriteOutcome<out T> {
    data class Accepted<T>(val value: T) : DraftIdWriteOutcome<T>
    data object AcceptedLeaseResetFailed : DraftIdWriteOutcome<Nothing>
    data class Rejected<T>(val result: ConvexResult<T>) : DraftIdWriteOutcome<T>
}

internal fun <T> draftIdWriteOutcome(
    result: ConvexResult<T>,
    leaseReset: Boolean,
): DraftIdWriteOutcome<T> =
    when {
        result !is ConvexResult.Ok -> DraftIdWriteOutcome.Rejected(result)
        leaseReset -> DraftIdWriteOutcome.Accepted(result.value)
        else -> DraftIdWriteOutcome.AcceptedLeaseResetFailed
    }

internal inline fun DraftIdWriteOutcome<*>.onServerAccepted(block: () -> Unit) {
    if (this !is DraftIdWriteOutcome.Rejected) {
        block()
    }
}

/**
 * Process-scoped infrastructure and the ViewModel composition root.
 *
 * Dependencies remain lazy so a disabled/unconfigured build never opens a
 * Convex socket on startup.
 */
open class VaultApplication : Application() {
    /**
     * Process-owned work that must outlive a transient Compose surface.
     * In-flight writes keep their receipt path even when their sheet leaves
     * composition; Android process death remains the outer cancellation bound.
     */
    internal open val applicationScope: CoroutineScope by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED,
    ) {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    /** The selected payment-source wire survives Activity recreation. */
    internal open val paymentSourceStore: PaymentSourceStore by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED,
    ) {
        PaymentSourceStore(this)
    }

    internal open val deviceCapabilities: DeviceCapabilities
        get() = storedConvexConfigSource.currentDeviceCredential()?.let {
            DeviceCapabilities(it.profile, it.capabilities)
        } ?: DeviceCapabilities()

    internal open val deviceMutationClient: ConvexDeviceMutationClient by lazy {
        ConvexDeviceMutationClient(
            configSource = MutableConvexConfigSource(writeConvexConfig()),
            credentialSource = SecureConvexDeviceCredentialSource(storedConvexConfigSource),
        )
    }

    /** Capability-scoped transaction writes for the Android add surface. */
    internal open val transactionDeviceMutationGateway: TransactionDeviceMutationGateway by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED,
    ) {
        TransactionDeviceMutationGateway(
            ConvexDeviceMutationClient(
                configSource = MutableConvexConfigSource(writeConvexConfig()),
                credentialSource = SecureConvexDeviceCredentialSource(storedConvexConfigSource),
            ),
        )
    }

    internal val btcAccountDrafts by lazy {
        com.sats21m.vogelvault.data.BtcAccountDraftStore(
            getSharedPreferences("btc-account-drafts", Context.MODE_PRIVATE),
        )
    }

    /** Shared by every sheet instance until Convex confirms the pending row. */
    internal val transactionDraftIds: TransactionDraftIdStore by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED,
    ) {
        TransactionDraftIdStore(
            getSharedPreferences(TRANSACTION_DRAFT_ID_PREFERENCES, Context.MODE_PRIVATE),
        )
    }

    /**
     * The Bitcoin buy sheet carries the same duplicate-credit hazard as the
     * transaction sheet: its buy credits River, so a dismissed-then-reopened
     * resubmit after an ambiguous write must reuse one id.
     */
    internal val btcBuyDraftIds: TransactionDraftIdStore by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED,
    ) {
        TransactionDraftIdStore(
            getSharedPreferences(BTC_BUY_DRAFT_ID_PREFERENCES, Context.MODE_PRIVATE),
        )
    }

    override fun onCreate() {
        super.onCreate()
        transactionDraftIds
        btcBuyDraftIds
        btcBillPayDraftIds
        btcTransferDraftIds
        todoDraftIds
        applicationScope.launch(Dispatchers.IO) { scrubLegacyReadTokenIfPaired() }
    }

    private suspend fun scrubLegacyReadTokenIfPaired() {
        val stored = storedConvexConfigSource.current()
        val credential = stored.deviceCredential ?: return
        if (!stored.hasReadToken || credential.profile == null) return
        val probe = RowQueryRepositories.convex(convexConfigSource).probeOwnerRevisions(credential.profile)
        if (probe is ConvexResult.Ok) {
            synchronized(convexConfigLock) {
                val currentCredential = storedConvexConfigSource.currentDeviceCredential()
                if (currentCredential == credential) {
                    try {
                        storedConvexConfigSource.removeReadToken()
                        val updated = storedConvexConfigSource.current()
                        publishConfigBeforeEpoch { convexConfigSource.update(updated) }
                    } catch (error: IOException) {
                        applicationLog.warning(
                            "Legacy read-token scrub skipped: ${error.javaClass.simpleName}",
                        )
                    }
                }
            }
        }
    }

    /**
     * Task creates carry the same duplicate-row hazard as every other sheet:
     * an ambiguous create that outlived its sheet must retry the same id, or
     * the retry inserts a second server row instead of superseding the first.
     */
    internal val todoDraftIds: TransactionDraftIdStore by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED,
    ) {
        TransactionDraftIdStore(
            getSharedPreferences(TODO_DRAFT_ID_PREFERENCES, Context.MODE_PRIVATE),
        )
    }

    /** Stable retry ids for the one source-scoped Bitcoin bill-pay table. */
    internal val btcBillPayDraftIds: TransactionDraftIdStore by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED,
    ) {
        TransactionDraftIdStore(
            getSharedPreferences(BTC_BILL_PAY_DRAFT_ID_PREFERENCES, Context.MODE_PRIVATE),
        )
    }

    /**
     * The Bitcoin transfer editor has the same duplicate-post hazard as buys:
     * a lost response must retry the exact same transfer id until Convex confirms
     * the idempotent row.
     */
    internal val btcTransferDraftIds: TransactionDraftIdStore by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED,
    ) {
        TransactionDraftIdStore(
            getSharedPreferences(BTC_TRANSFER_DRAFT_ID_PREFERENCES, Context.MODE_PRIVATE),
        )
    }

    /**
     * Process-owned acceptance signal for writes that may outlive the surface
     * that started them. `replay = 1` is the recreation guarantee: an Activity
     * recreated mid-write subscribes after the acceptance and still receives
     * it, so the visible ledger refreshes instead of staying stale until an
     * unrelated reload. Refresh consumers must be idempotent — a re-subscribe
     * after any past acceptance delivers one replayed signal.
     */
    private val acceptedWriteSignals = MutableSharedFlow<Unit>(
        replay = 1,
        extraBufferCapacity = 16,
    )
    val acceptedWrites: SharedFlow<Unit> = acceptedWriteSignals

    internal open fun noteAcceptedWrite() {
        // tryEmit refuses only when the replay+buffer window is full (slow or
        // absent collectors, more buffered acceptances than slots). Dropping
        // silently would strand exactly the stale-ledger outcome the replay=1
        // contract exists to prevent, so a refused emission retries through a
        // suspending emit on the process scope: backpressure, never a loss.
        if (!acceptedWriteSignals.tryEmit(Unit)) {
            applicationScope.launch { acceptedWriteSignals.emit(Unit) }
        }
    }

    override fun onTerminate() {
        applicationScope.cancel()
        super.onTerminate()
    }

    private companion object {
        const val TRANSACTION_DRAFT_ID_PREFERENCES = "transaction_draft_ids"
        const val BTC_BUY_DRAFT_ID_PREFERENCES = "btc_buy_draft_ids"
        const val BTC_BILL_PAY_DRAFT_ID_PREFERENCES = "btc_bill_pay_draft_ids"
        const val BTC_TRANSFER_DRAFT_ID_PREFERENCES = "btc_transfer_draft_ids"
        const val TODO_DRAFT_ID_PREFERENCES = "todo_draft_ids"
    }

    val database: VaultDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        VaultDatabase.create(this)
    }

    private val ledgerMutex = Mutex()

    private val ledgerCachePurger: LedgerCachePurger by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        LedgerCachePurger(
            ledgerMutex = ledgerMutex,
            currentEpoch = { credentialEpoch.value },
            clear = ::clearLedgerTables,
        )
    }

    /**
     * Destroys the on-device Room mirror of the household ledger.
     *
     * The cached rows (transactions, merchants, notes, card values, todo text,
     * BTC buys and accounts) are bulkier and more sensitive-adjacent than the
     * credentials guarding them. Whenever the app's authorization ends — a user
     * reset or a server rejection — the cached ledger must not outlive the
     * credential, or the reset would remove the keys while leaving the data
     * they protected.
     *
     * [expectedEpoch] is the credential epoch this purge was requested for. The
     * purge is skipped only when a newer purge superseded it (see
     * [LedgerCachePurger.purge]); null always clears.
     */
    internal open suspend fun purgeLedgerCache(expectedEpoch: Long? = null) {
        ledgerCachePurger.purge(expectedEpoch)
    }

    /**
     * Clears every cache table off the main thread without crashing the process.
     *
     * A database that never opened (for example a Keystore or SQLCipher failure
     * in [VaultDatabase.create]) has no Room instance to clear, so its
     * unreadable file is deleted instead. A clear that fails on an opened
     * database is logged: the credential epoch has already advanced, so the old
     * generation can no longer be served.
     */
    private suspend fun clearLedgerTables() {
        withContext(Dispatchers.IO) {
            val opened = runCatching { database }.getOrElse { error ->
                applicationLog.warning(
                    "Ledger cache never opened (${error.javaClass.simpleName}); deleting its file",
                )
                runCatching { deleteDatabase(VaultDatabase.DATABASE_NAME) }
                return@withContext
            }
            runCatching { opened.cacheDao().clearAllCachedRows() }.onFailure { error ->
                applicationLog.warning("Ledger cache clear failed: ${error.javaClass.simpleName}")
            }
        }
    }

    private val convexConfigLock = Any()

    private val storedConvexConfigSource: SecureConvexConfigSource by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        SecureConvexConfigSource(this)
    }

    private val credentialEpochState by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        kotlinx.coroutines.flow.MutableStateFlow(storedConvexConfigSource.currentCredentialEpoch())
    }

    internal val credentialEpoch: StateFlow<Long>
        get() = credentialEpochState

    /**
     * Advances the durable and in-process credential epochs together under the
     * config lock and returns the new epoch.
     *
     * The in-process epoch never moves backward or repeats: when the durable
     * write fails it still advances past its current value.
     */
    private fun advanceCredentialEpoch(publishConfig: () -> Unit) {
        synchronized(convexConfigLock) {
            advanceCredentialEpochInOrder(
                currentEpoch = { credentialEpochState.value },
                persistEpoch = storedConvexConfigSource::persistCredentialEpoch,
                enqueuePurge = { epoch ->
                    ledgerCachePurger.launch(applicationScope, epoch) { purgeLedgerCache(it) }
                },
                publishConfig = publishConfig,
                publishEpoch = { epoch -> credentialEpochState.value = epoch },
                onPersistFailure = { convexConfigSource.update(ConvexConfig()) },
            )
        }
    }

    /**
     * Publishes configuration through the credential-transition cache fence.
     * The fence performs exactly four steps in order: persist, enqueuePurge,
     * publishConfig, publishEpoch. This prevents concurrent loads from pairing
     * a new epoch with old state.
     */
    internal open fun publishConfigBeforeEpoch(publishConfig: () -> Unit) {
        advanceCredentialEpoch(publishConfig)
    }

    /**
     * A valid manually entered credential is restored from encrypted storage.
     * Fresh installs and unusable stored state remain disabled until Settings
     * saves a credential.
     */
    val convexConfigSource: MutableConvexConfigSource by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        MutableConvexConfigSource(
            initial = initialConvexConfig(storedConvexConfigSource.current()),
        )
    }

    /** One non-secret source of truth for this process's effective read access. */
    internal open val effectiveReadReady: StateFlow<Boolean>
        get() = convexConfigSource.allowsRemoteRead

    private val readBootstrapRepository: ConvexReadBootstrapRepository by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED,
    ) {
        ConvexReadBootstrapRepository(
            stored = storedConvexConfigSource,
            effective = convexConfigSource,
            storageLock = convexConfigLock,
            publishEffectiveConfig = ::publishConfigBeforeEpoch,
        )
    }

    /** Presence only; the generated bootstrap value never crosses into UI state. */
    internal open fun hasBundledReadBootstrap(): Boolean =
        bundledReadBootstrapPair().isNotEmpty()

    /** Claims and stores the generated one-time bootstrap without returning a secret. */
    internal open suspend fun connectBundledReadBootstrap(): ReadBootstrapStatus =
        readBootstrapRepository.connect(
            bundledPair = bundledReadBootstrapPair(),
        )

    internal open fun boundProfile(): FamilyMember? =
        synchronized(convexConfigLock) { storedConvexConfigSource.currentDeviceCredential()?.profile }

    /**
     * Row reads always have a source. When the encrypted cache cannot be opened
     * the source falls back to live, uncached remote reads (never persisted)
     * instead of stranding every row slice in `LOADING`.
     */
    private val rowDataSource: CachedRowDataSource by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        CachedRowDataSource(
            remote = RowQueryRepositories.convex(convexConfigSource),
            dao = openLedgerCacheDao(),
            configSource = convexConfigSource,
            onUnauthorized = ::recoverRejectedConvexConfig,
            onReadTokenInvalid = ::recoverRejectedReadToken,
            credentialEpoch = { credentialEpoch.value },
            credentialEpochState = credentialEpoch,
            ledgerMutex = ledgerMutex,
        )
    }

    /** The Room DAO, or null with a non-secret diagnostic when the cache cannot open. */
    private fun openLedgerCacheDao(): VaultCacheDao? =
        runCatching { database.cacheDao() }.getOrElse { error ->
            applicationLog.warning(
                "Offline ledger cache unavailable (${error.javaClass.simpleName}); serving uncached reads",
            )
            null
        }

    internal val transactionActions by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ConvexTransactionActions(deviceMutationClient)
    }

    /** Capability-scoped todo writes using the paired-device credential. */
    internal open val todoMutationGateway: TodoMutationGateway by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        TodoMutationGateway(
            ConvexDeviceMutationClient(
                configSource = MutableConvexConfigSource(writeConvexConfig()),
                credentialSource = SecureConvexDeviceCredentialSource(storedConvexConfigSource),
            ),
        )
    }

    internal open val ledgerClock: java.time.Clock get() = java.time.Clock.systemDefaultZone()

    /** Current-month budget deletion stays behind the paired-device capability. */
    internal open val budgetCategoryDeletionGateway: BudgetCategoryDeletionGateway by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED,
    ) {
        BudgetCategoryDeletionGateway(
            client = ConvexDeviceMutationClient(
                configSource = MutableConvexConfigSource(writeConvexConfig()),
                credentialSource = SecureConvexDeviceCredentialSource(storedConvexConfigSource),
            ),
            // UI month pickers cannot supply or override this value. Convex
            // repeats the current-month check against its own clock.
            trustedCurrentMonth = { com.sats21m.vogelvault.ui.ledgerCurrentMonth(ledgerClock) },
        )
    }

    /** Copying the budget plan forward stays behind the same budget capability. */
    internal open val budgetPlanCarryGateway: BudgetPlanCarryGateway by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED,
    ) {
        BudgetPlanCarryGateway(
            client = ConvexDeviceMutationClient(
                configSource = MutableConvexConfigSource(writeConvexConfig()),
                credentialSource = SecureConvexDeviceCredentialSource(storedConvexConfigSource),
            ),
            trustedCurrentMonth = { com.sats21m.vogelvault.ui.ledgerCurrentMonth(ledgerClock) },
        )
    }

    /** Capability-scoped Bitcoin bill-pay writes use the paired-device credential. */
    internal open val btcBillPayMutationGateway: BtcBillPayMutationGateway by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED,
    ) {
        BtcBillPayMutationGateway(
            ConvexDeviceMutationClient(
                configSource = MutableConvexConfigSource(writeConvexConfig()),
                credentialSource = SecureConvexDeviceCredentialSource(storedConvexConfigSource),
            ),
        )
    }

    /** Atomic adult-household Bitcoin-buy plus linked-income writes. */
    internal open val btcBuyIncomeMutationGateway: BtcBuyIncomeMutationGateway by lazy(
        LazyThreadSafetyMode.SYNCHRONIZED,
    ) {
        BtcBuyIncomeMutationGateway(
            ConvexDeviceMutationClient(
                configSource = MutableConvexConfigSource(writeConvexConfig()),
                credentialSource = SecureConvexDeviceCredentialSource(storedConvexConfigSource),
            ),
        )
    }

    /** Capability-scoped Bitcoin transfer writes. */
    internal open val btcTransferMutationGateway: BtcTransferMutationGateway by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        BtcTransferMutationGateway(
            ConvexDeviceMutationClient(
                configSource = MutableConvexConfigSource(writeConvexConfig()),
                credentialSource = SecureConvexDeviceCredentialSource(storedConvexConfigSource),
            ),
        )
    }

    /** Whether a backend-bound capability-scoped todo credential exists. */
    internal open fun hasTodoWriteCredential(): Boolean =
        synchronized(convexConfigLock) {
            val credential = storedConvexConfigSource.currentDeviceCredential() ?: return@synchronized false
            DeviceCapability.TODOS.wire in credential.capabilities
        }

    /** Revokes this device before removing its local connection. Failed requests retain access for retry. */
    internal open suspend fun unpairMobileDevice(): Boolean {
        val client = ConvexDeviceMutationClient(
            configSource = MutableConvexConfigSource(writeConvexConfig()),
            credentialSource = SecureConvexDeviceCredentialSource(storedConvexConfigSource),
        )
        val result = client.mutate(com.sats21m.vogelvault.data.ConvexMutation.RevokeMobileDevice)
        if (result !is ConvexResult.Ok) return false
        return removeStoredConvexCredential()
    }

    /** Whether the selected profile matches the persisted backend binding. */
    internal open fun hasTodoWriteCredential(profile: FamilyMember): Boolean =
        synchronized(convexConfigLock) {
            deviceCapabilities.allows(profile, com.sats21m.vogelvault.data.DeviceCapability.TODOS)
        }

    internal open fun removeTodoWriteCredential(): Result<Unit> =
        synchronized(convexConfigLock) {
            runCatching {
                try {
                    storedConvexConfigSource.clearDeviceCredential()
                    check(!storedConvexConfigSource.hasDeviceCredential()) {
                        "the removed todo device credential was still readable"
                    }
                } catch (error: IOException) {
                    // A failed durable clear must still close the in-memory
                    // read path and advance the cache fence.
                    runCatching {
                        publishConfigBeforeEpoch { convexConfigSource.update(ConvexConfig()) }
                    }
                    throw error
                }
                publishConfigBeforeEpoch {
                    convexConfigSource.update(storedConvexConfigSource.current())
                }
            }
        }

    val viewModelFactory: ViewModelProvider.Factory =
        object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(
                modelClass: Class<T>,
                extras: CreationExtras,
            ): T {
                require(modelClass == VaultViewModel::class.java) { "Unknown ViewModel: ${modelClass.name}" }
                @Suppress("UNCHECKED_CAST")
                return VaultViewModel(
                    rowSource = rowDataSource,
                    financeSource = RecoveringFinanceReadSource(
                        remoteForConfig = { config -> FinanceQueryRepositories.convex(config) },
                        configSource = convexConfigSource,
                        onUnauthorized = ::recoverRejectedConvexConfig,
                        onReadTokenInvalid = ::recoverRejectedReadToken,
                    ),
                    effectiveReadReady = effectiveReadReady,
                    enableRemote = ::enableRemoteRows,
                    boundProfileProvider = ::boundProfile,
                ) as T
            }
        }

    private fun enableRemoteRows(readToken: String) {
        synchronized(convexConfigLock) {
            val next =
                ConvexConfig(
                    deploymentUrl = PRODUCTION_DEPLOYMENT,
                    readToken = readToken,
                    deviceCredential = storedConvexConfigSource.currentDeviceCredential(),
                    remoteReadEnabled = true,
                )
            storedConvexConfigSource.update(next)
            publishConfigBeforeEpoch { convexConfigSource.update(next) }
        }
    }

    /**
     * Reset removes both grants created by device bootstrap enrollment.
     * Clearing the device credential first prevents retained todo access if the
     * later read-config commit fails. Repeating reset on empty storage succeeds.
     *
     * The reset contract removes the household's data, not only the credentials
     * that could read it: a successful reset also purges the encrypted ledger
     * cache so the ledger does not outlive its keys on device.
     */
    internal open fun removeStoredConvexCredential(): Boolean =
        synchronized(convexConfigLock) {
            val reset =
                resetStoredConvexBootstrap(
                    stored = storedConvexConfigSource,
                    effective = convexConfigSource,
                    publishEffectiveConfig = ::publishConfigBeforeEpoch,
                )
            reset
        }

    private fun recoverRejectedConvexConfig(rejected: ConvexConfig): Boolean =
        synchronized(convexConfigLock) {
            recoverRejectedStoredConvexConfig(
                rejected = rejected,
                stored = storedConvexConfigSource,
                effective = convexConfigSource,
                publishEffectiveConfig = ::publishConfigBeforeEpoch,
            )
        }

    private fun recoverRejectedReadToken(rejected: ConvexConfig): Boolean =
        synchronized(convexConfigLock) {
            if (!rejected.hasReadToken) return@synchronized false
            try {
                val current = storedConvexConfigSource.current()
                if (!current.hasSameReadConfigurationAs(rejected)) return@synchronized false
                storedConvexConfigSource.removeReadToken()
                val updated = storedConvexConfigSource.current()
                // When a device credential survives, the caller retries at the
                // advanced epoch. The purge is already queued on the ledger
                // mutex when this returns, so it runs before that retry's
                // commit and cannot wipe it.
                publishConfigBeforeEpoch { convexConfigSource.update(updated) }
                updated.allowsRemoteRead
            } catch (_: IOException) {
                if (convexConfigSource.current().hasSameCredentialAs(rejected)) {
                    runCatching { publishConfigBeforeEpoch { convexConfigSource.update(ConvexConfig()) } }
                }
                false
            }
        }
}

private val applicationLog: Logger = Logger.getLogger(VaultApplication::class.java.name)

// Public routing configuration, not a credential.
internal const val PRODUCTION_DEPLOYMENT = com.sats21m.vogelvault.data.HOUSEHOLD_DEPLOYMENT_URL

internal fun bundledReadBootstrapPair(): String =
    BuildConfig.CONVEX_READ_BOOTSTRAP_PAIR

internal fun initialConvexConfig(stored: ConvexConfig): ConvexConfig =
    stored.takeIf(ConvexConfig::allowsRemoteRead) ?: ConvexConfig()

/**
 * Advances one credential epoch in the order required by the cache fence.
 * Reading [currentEpoch] happens before persistence so lazy in-memory state
 * cannot be incremented twice. The exact sequence is persist, queue the purge,
 * publish configuration, then publish the epoch.
 */
internal fun advanceCredentialEpochInOrder(
    currentEpoch: () -> Long,
    persistEpoch: (Long) -> Unit,
    enqueuePurge: (Long) -> Unit,
    publishConfig: () -> Unit,
    publishEpoch: (Long) -> Unit,
    onPersistFailure: () -> Unit = {},
): Long {
    val next = Math.addExact(currentEpoch(), 1L)
    try {
        persistEpoch(next)
    } catch (error: Exception) {
        enqueuePurge(next)
        onPersistFailure()
        publishEpoch(next)
        throw error
    }
    enqueuePurge(next)
    publishConfig()
    publishEpoch(next)
    return next
}

/**
 * Stops a server-rejected stored credential from winning startup precedence.
 *
 * The compare-and-clear protects a newer manual entry from a late response to
 * an older request. A rejected active credential always leaves this process
 * disabled; there is no build-time credential to retry.
 */
internal fun recoverRejectedStoredConvexConfig(
    rejected: ConvexConfig,
    stored: SecureConvexConfigSource,
    effective: MutableConvexConfigSource,
    publishEffectiveConfig: (() -> Unit) -> Unit = { publish -> publish() },
): Boolean {
    if (rejected.usesDeviceRead) {
        var storedMatched = false
        return try {
            storedMatched = stored.current().hasSameCredentialAs(rejected)
            if (!storedMatched) {
                if (effective.current().hasSameCredentialAs(rejected)) {
                    publishEffectiveConfig { effective.update(ConvexConfig()) }
                }
                return false
            }
            stored.clearDeviceCredential()
            publishEffectiveConfig { effective.update(stored.current()) }
            false
        } catch (_: IOException) {
            if (storedMatched || effective.current().hasSameCredentialAs(rejected)) {
                runCatching { publishEffectiveConfig {
                    if (effective.current().hasSameCredentialAs(rejected)) {
                        effective.update(ConvexConfig())
                    }
                } }.onFailure { effective.update(ConvexConfig()) }
            }
            false
        }
    }
    val cleared =
        try {
            stored.clearIfCurrent(rejected)
        } catch (_: IOException) {
            // A failed synchronous SharedPreferences commit must not escape a
            // viewModelScope coroutine. The durable credential may need another
            // removal attempt after restart, but this process still fails
            // closed instead of retrying a rejected credential.
            if (effective.current().hasSameCredentialAs(rejected)) {
                runCatching { publishEffectiveConfig { effective.update(ConvexConfig()) } }
                    .onFailure { effective.update(ConvexConfig()) }
            }
            return false
        }
    if (cleared) {
        if (effective.current().hasSameCredentialAs(rejected)) {
            runCatching { publishEffectiveConfig { effective.update(ConvexConfig()) } }
                .onFailure { effective.update(ConvexConfig()) }
        }
        return false
    }

    if (effective.current().hasSameCredentialAs(rejected)) {
        val currentStored = stored.current()
        val replacement = currentStored.takeIf {
            it.allowsRemoteRead && !it.hasSameCredentialAs(rejected)
        } ?: ConvexConfig()
        runCatching { publishEffectiveConfig { effective.update(replacement) } }
            .onFailure { effective.update(ConvexConfig()) }
    }
    return false
}

internal fun removeStoredConvexConfigIfPresent(
    stored: SecureConvexConfigSource,
    effective: MutableConvexConfigSource,
): Boolean {
    val currentStored = stored.current()
    if (!currentStored.allowsRemoteRead) return false

    stored.clear()
    if (effective.current().hasSameCredentialAs(currentStored)) {
        effective.update(ConvexConfig())
    }
    return true
}

internal fun resetStoredConvexBootstrap(
    stored: SecureConvexConfigSource,
    effective: MutableConvexConfigSource,
    publishEffectiveConfig: (() -> Unit) -> Unit = { publish -> publish() },
): Boolean =
    try {
        stored.clearDeviceCredential()
        check(!stored.hasDeviceCredential()) {
            "the reset todo device credential was still readable"
        }
        stored.clear()
        check(!stored.current().allowsRemoteRead) {
            "the reset read credential was still readable"
        }
        publishEffectiveConfig { effective.update(ConvexConfig()) }
        true
    } catch (_: IOException) {
        runCatching { publishEffectiveConfig { effective.update(ConvexConfig()) } }
        false
    } catch (_: IllegalStateException) {
        runCatching { publishEffectiveConfig { effective.update(ConvexConfig()) } }
        false
    }

internal fun ConvexConfig.hasSameCredentialAs(other: ConvexConfig): Boolean =
    deploymentUrl == other.deploymentUrl &&
        readTokenOrNull() == other.readTokenOrNull() &&
        deviceCredential == other.deviceCredential &&
        remoteReadEnabled == other.remoteReadEnabled

internal fun writeConvexConfig(): ConvexConfig =
    ConvexConfig(deploymentUrl = PRODUCTION_DEPLOYMENT)

/**
 * Adult and Mason source files already carry their canonical owner. Maddox has
 * no dedicated BTC-buy source, so his owner must be explicit or the row would be
 * silently tagged as adult household data.
 */
internal fun explicitBtcBuyOwner(member: FamilyMember): FamilyMember? =
    if (member == FamilyMember.MADDOX) member else null
