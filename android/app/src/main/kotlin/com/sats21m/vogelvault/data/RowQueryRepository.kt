package com.sats21m.vogelvault.data

import com.sats21m.vogelvault.domain.BtcAccount
import com.sats21m.vogelvault.domain.BtcTransfer
import com.sats21m.vogelvault.domain.BtcBuy
import com.sats21m.vogelvault.domain.FamilyMember
import com.sats21m.vogelvault.domain.TodoItem
import com.sats21m.vogelvault.domain.Transaction
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.math.BigInteger

/** Public table counts used to verify a complete backfill. */
data class RowCounts(
    val transactions: Long,
    val todos: Long,
    val btcBuys: Long,
    val btcBillPays: Long,
    val btcAccounts: Long,
    val income: Long,
    val balanceDocuments: Long,
    val budgetDocuments: Long,
    val btcBalanceDocuments: Long,
    val financeDocuments: Long,
)

/** One server page, fenced to the owner-domain revision read in that query. */
data class PagedRows<T>(
    val contractVersion: Int,
    val owner: FamilyMember,
    val rows: List<T>,
    val nextCursor: String?,
    val isDone: Boolean,
    val domainRevision: Double,
)

data class OwnerRevision(
    val owner: FamilyMember,
    val revision: Double,
    val domains: Map<String, Double>,
    val updatedAtMs: Double,
)

data class OwnerRevisions(
    val contractVersion: Int,
    val viewer: FamilyMember,
    val owners: List<OwnerRevision>,
)

/** Row/document API, deliberately separate from the legacy whole-file repository. */
interface RowQueryRepository {
    suspend fun probeOwnerRevisions(viewer: FamilyMember): ConvexResult<OwnerRevisions> = ConvexResult.Disabled
    suspend fun listTransactions(
        viewer: FamilyMember,
        month: String? = null,
        limit: Int? = null,
    ): ConvexResult<RowSnapshot<Transaction>>

    suspend fun listTodos(
        viewer: FamilyMember,
        done: Boolean? = null,
        limit: Int? = null,
    ): ConvexResult<RowSnapshot<TodoItem>>

    suspend fun listIncome(
        viewer: FamilyMember,
        month: String? = null,
        limit: Int? = null,
    ): ConvexResult<RowSnapshot<IncomeRow>>

    suspend fun listBtcTransfers(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        month: String? = null,
        limit: Int? = null,
    ): ConvexResult<RowSnapshot<BtcTransfer>>

    suspend fun listBtcBuys(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        month: String? = null,
        limit: Int? = null,
    ): ConvexResult<RowSnapshot<BtcBuy>>

    suspend fun listBtcBillPays(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        month: String? = null,
        limit: Int? = null,
    ): ConvexResult<RowSnapshot<BtcBillPayRow>>

    suspend fun listBtcAccounts(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        limit: Int? = null,
    ): ConvexResult<RowSnapshot<BtcAccount>>

    suspend fun getBudgetDocument(
        viewer: FamilyMember,
        scope: BudgetQueryScope,
    ): ConvexResult<BudgetDocumentSnapshot>

    suspend fun getBtcSnapshotMetadata(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
    ): ConvexResult<RowSnapshot<BtcSnapshotMetadataRow>>

    suspend fun listBtcBalanceDocuments(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
    ): ConvexResult<RowSnapshot<BtcBalanceDocumentRow>>

    suspend fun rowCounts(): ConvexResult<RowCounts>
}

object DisabledRowQueryRepository : RowQueryRepository {
    override suspend fun listTransactions(
        viewer: FamilyMember,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<Transaction>> = ConvexResult.Disabled

    override suspend fun listTodos(
        viewer: FamilyMember,
        done: Boolean?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<TodoItem>> = ConvexResult.Disabled

    override suspend fun listIncome(
        viewer: FamilyMember,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<IncomeRow>> = ConvexResult.Disabled

    override suspend fun listBtcTransfers(
        viewer: FamilyMember, scope: RowVisibilityScope, month: String?, limit: Int?,
    ): ConvexResult<RowSnapshot<BtcTransfer>> = ConvexResult.Disabled

    override suspend fun listBtcBuys(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<BtcBuy>> = ConvexResult.Disabled

    override suspend fun listBtcBillPays(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<BtcBillPayRow>> = ConvexResult.Disabled

    override suspend fun listBtcAccounts(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        limit: Int?,
    ): ConvexResult<RowSnapshot<BtcAccount>> = ConvexResult.Disabled

    override suspend fun getBudgetDocument(
        viewer: FamilyMember,
        scope: BudgetQueryScope,
    ): ConvexResult<BudgetDocumentSnapshot> = ConvexResult.Disabled

    override suspend fun getBtcSnapshotMetadata(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
    ): ConvexResult<RowSnapshot<BtcSnapshotMetadataRow>> = ConvexResult.Disabled

    override suspend fun listBtcBalanceDocuments(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
    ): ConvexResult<RowSnapshot<BtcBalanceDocumentRow>> = ConvexResult.Disabled

    override suspend fun rowCounts(): ConvexResult<RowCounts> = ConvexResult.Disabled
}

internal class ConvexRowQueryRepository(
    private val client: ConvexQueryClient,
) : RowQueryRepository {
    override suspend fun probeOwnerRevisions(viewer: FamilyMember): ConvexResult<OwnerRevisions> =
        client.query(ConvexQuery.GetOwnerRevisions(viewer)).decodeOwnerRevisions()
    override suspend fun listTransactions(
        viewer: FamilyMember,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<Transaction>> = pageRows(
        viewer = viewer,
        owners = ownersFor(viewer, RowVisibilityScope.VISIBLE),
        month = month,
        limit = limit,
        query = { owner, cursor, size -> ConvexPagedQuery.Transactions(viewer, owner, cursor, size) },
        decode = PublicTransactionDto::decode,
        map = PublicTransactionDto::toDomain,
        comparator = transactionComparator(),
    )

    override suspend fun listTodos(
        viewer: FamilyMember,
        done: Boolean?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<TodoItem>> {
        suspend fun page(doneValue: Boolean) = pageRows(
            viewer = viewer,
            owners = listOf(viewer),
            month = null,
            limit = limit,
            query = { owner, cursor, size -> ConvexPagedQuery.Todos(viewer, owner, doneValue, cursor, size) },
            decode = PublicTodoDto::decode,
            map = PublicTodoDto::toDomain,
            comparator = todoComparator(),
        )
        if (done != null) return page(done)
        return coroutineScope {
            val openDeferred = async { page(false) }
            val closedDeferred = async { page(true) }
            val open = openDeferred.await()
            val closed = closedDeferred.await()
            if (open !is ConvexResult.Ok) return@coroutineScope open
            if (closed !is ConvexResult.Ok) return@coroutineScope closed
            val rows = (open.value.rows + closed.value.rows)
                .sortedWith(compareByDescending<TodoItem> { it.updatedAtMs }.thenByDescending { it.id })
            ConvexResult.Ok(RowSnapshot(limit?.let(rows::take) ?: rows, complete = true))
        }
    }

    override suspend fun listIncome(
        viewer: FamilyMember,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<IncomeRow>> = pageRows(
        viewer, ownersFor(viewer, RowVisibilityScope.VISIBLE), month, limit,
        { owner, cursor, size -> ConvexPagedQuery.Income(viewer, owner, cursor, size) },
        PublicIncomeDto::decode, PublicIncomeDto::toRow,
        incomeComparator(),
    )

    override suspend fun listBtcTransfers(
        viewer: FamilyMember, scope: RowVisibilityScope, month: String?, limit: Int?,
    ): ConvexResult<RowSnapshot<BtcTransfer>> = pageRows(
        viewer, ownersFor(viewer, scope), month, limit,
        { owner, cursor, size -> ConvexPagedQuery.BtcTransfers(viewer, owner, scope, cursor, size) },
        PublicBtcTransferDto::decode, { it },
        transferComparator(),
    )

    override suspend fun listBtcBuys(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<BtcBuy>> = pageRows(
        viewer, ownersFor(viewer, scope), month, limit,
        { owner, cursor, size -> ConvexPagedQuery.BtcBuys(viewer, owner, scope, cursor, size) },
        PublicBtcBuyDto::decode, PublicBtcBuyDto::toDomain,
        buyComparator(),
    )

    override suspend fun listBtcBillPays(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<BtcBillPayRow>> = pageRows(
        viewer, ownersFor(viewer, scope), month, limit,
        { owner, cursor, size -> ConvexPagedQuery.BtcBillPays(viewer, owner, scope, cursor, size) },
        PublicBtcBillPayDto::decode, PublicBtcBillPayDto::toRow,
        billPayComparator(),
    )

    override suspend fun listBtcAccounts(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        limit: Int?,
    ): ConvexResult<RowSnapshot<BtcAccount>> = pageRows(
        viewer, ownersFor(viewer, scope), null, limit,
        { owner, cursor, size -> ConvexPagedQuery.BtcAccounts(viewer, owner, scope, cursor, size) },
        PublicBtcAccountDto::decode, PublicBtcAccountDto::toDomain,
        accountComparator(),
    )

    override suspend fun getBudgetDocument(
        viewer: FamilyMember,
        scope: BudgetQueryScope,
    ): ConvexResult<BudgetDocumentSnapshot> =
        client.query(ConvexQuery.GetBudgetDocument(viewer, scope)).decode { value ->
            PublicBudgetDocumentDto.decode(value.parsed)
        }

    override suspend fun getBtcSnapshotMetadata(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
    ): ConvexResult<RowSnapshot<BtcSnapshotMetadataRow>> =
        client.query(ConvexQuery.GetBtcSnapshotMetadata(viewer, scope)).decode { value ->
            val envelope = PublicBtcSnapshotMetadataDto.decode(value.parsed) ?: return@decode null
            RowSnapshot(envelope.rows, envelope.complete)
        }

    override suspend fun listBtcBalanceDocuments(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
    ): ConvexResult<RowSnapshot<BtcBalanceDocumentRow>> =
        client.query(ConvexQuery.ListBtcBalanceDocuments(viewer, scope)).decodeRows(
            decode = PublicBtcBalanceDocumentDto::decode,
            map = { it },
        )

    override suspend fun rowCounts(): ConvexResult<RowCounts> =
        ConvexResult.Failed(ConvexFailure.ServerRejected(code = "ROW_COUNTS_REMOVED"))

    private suspend fun <Dto, Result> pageRows(
        viewer: FamilyMember,
        owners: List<FamilyMember>,
        month: String?,
        limit: Int?,
        query: (FamilyMember, String?, Int) -> ConvexPagedQuery,
        decode: (JsonElement) -> Dto?,
        map: (Dto) -> Result,
        comparator: Comparator<Result>,
    ): ConvexResult<RowSnapshot<Result>> {
        require(month == null || MONTH.matches(month)) { "month must be yyyy-MM" }
        repeat(3) { _ ->
            val revisions = client.query(ConvexQuery.GetOwnerRevisions(viewer)).decodeOwnerRevisions()
            if (revisions !is ConvexResult.Ok) return revisions.asFailure()
            val selectedOwners = owners.filter { owner -> revisions.value.owners.any { it.owner == owner } }
            val result = mutableListOf<Result>()
            var restart = false
            for (owner in selectedOwners) {
                var cursor: String? = null
                var pages = 0
                var pageFence: Double? = null
                var pageDone = false
                do {
                    if (++pages > MAX_PAGES) {
                        return ConvexResult.Failed(ConvexFailure.ServerRejected(code = "MALFORMED_PAYLOAD"))
                    }
                    val pageResult = client.query(query(owner, cursor, PAGE_SIZE)).decodePagedRows(decode, map)
                    if (pageResult !is ConvexResult.Ok) return pageResult.asFailure()
                    if (pageFence == null) pageFence = pageResult.value.domainRevision
                    else if (pageResult.value.domainRevision != pageFence) {
                        restart = true
                        break
                    }
                    result += pageResult.value.rows
                    cursor = pageResult.value.nextCursor
                    pageDone = pageResult.value.isDone
                } while (!pageDone)
                if (restart) break
            }
            if (!restart) {
                val filtered = month?.let { m -> result.filter { rowMonth(it) == m } } ?: result
                val sorted = filtered.sortedWith(comparator)
                val bounded = limit?.let { sorted.take(it) } ?: sorted
                return ConvexResult.Ok(RowSnapshot(bounded, complete = true))
            }
        }
        return ConvexResult.Failed(ConvexFailure.ServerRejected(code = "REVISION_RESTART_EXHAUSTED"))
    }
}

object RowQueryRepositories {
    fun disabled(): RowQueryRepository = DisabledRowQueryRepository

    fun convex(
        configSource: ConvexConfigSource,
        http: HttpPoster = UrlConnectionHttpPoster(),
    ): RowQueryRepository = ConvexRowQueryRepository(ConvexQueryClient(configSource, http))
}

private fun <Dto, Result> ConvexResult<ConvexValue>.decodeRows(
    decode: (JsonElement) -> Dto?,
    map: (Dto) -> Result,
): ConvexResult<RowSnapshot<Result>> = decode { value ->
    val envelope = value.parsed.decodeRowEnvelope(decode) ?: return@decode null
    RowSnapshot(envelope.rows.map(map), envelope.complete)
}

private const val PAGE_SIZE = 250
private const val MAX_PAGES = 200
private val MONTH = Regex("\\d{4}-(0[1-9]|1[0-2])")

/** Natural string ordering used by the Linux and Swift clients for same-day IDs. */
internal fun naturalCompare(left: String, right: String): Int {
    val leftParts = Regex("\\d+|\\D+").findAll(left).map { it.value }.toList()
    val rightParts = Regex("\\d+|\\D+").findAll(right).map { it.value }.toList()
    val length = maxOf(leftParts.size, rightParts.size)
    for (index in 0 until length) {
        val a = leftParts.getOrNull(index) ?: return -1
        val b = rightParts.getOrNull(index) ?: return 1
        val numericA = a.all(Char::isDigit)
        val numericB = b.all(Char::isDigit)
        val result = if (numericA && numericB) {
            BigInteger(a).compareTo(BigInteger(b))
        } else if (a == b) {
            0
        } else {
            a.compareTo(b)
        }
        if (result != 0) return result
    }
    return 0
}

private fun descendingNatural(left: String, right: String): Int = naturalCompare(right, left)

private fun transactionComparator(): Comparator<Transaction> = Comparator { left, right ->
    descendingNatural(left.date, right.date).takeIf { it != 0 }
        ?: descendingNatural(left.id, right.id).takeIf { it != 0 }
        ?: descendingNatural(left.owner.key, right.owner.key)
}

private fun incomeComparator(): Comparator<IncomeRow> = Comparator { left, right ->
    descendingNatural(left.date, right.date).takeIf { it != 0 }
        ?: descendingNatural(left.id, right.id).takeIf { it != 0 }
        ?: descendingNatural(left.owner.key, right.owner.key)
}

private fun transferComparator(): Comparator<BtcTransfer> = Comparator { left, right ->
    descendingNatural(left.date, right.date).takeIf { it != 0 }
        ?: descendingNatural(left.id, right.id).takeIf { it != 0 }
        ?: descendingNatural(left.owner.key, right.owner.key)
}

private fun buyComparator(): Comparator<BtcBuy> = Comparator { left, right ->
    descendingNatural(left.date, right.date).takeIf { it != 0 }
        ?: descendingNatural(left.id, right.id).takeIf { it != 0 }
        ?: descendingNatural(left.owner.key, right.owner.key)
}

private fun billPayComparator(): Comparator<BtcBillPayRow> = Comparator { left, right ->
    descendingNatural(left.date, right.date).takeIf { it != 0 }
        ?: descendingNatural(left.id, right.id).takeIf { it != 0 }
        ?: descendingNatural(left.owner.key, right.owner.key)
}

private fun todoComparator(): Comparator<TodoItem> = Comparator { left, right ->
    right.updatedAtMs.compareTo(left.updatedAtMs).takeIf { it != 0 }
        ?: descendingNatural(left.id, right.id).takeIf { it != 0 }
        ?: descendingNatural(left.owner.key, right.owner.key)
}

private fun accountComparator(): Comparator<BtcAccount> = Comparator { left, right ->
    naturalCompare(left.owner.key, right.owner.key).takeIf { it != 0 }
        ?: naturalCompare(left.key, right.key)
}

private fun ownersFor(viewer: FamilyMember, scope: RowVisibilityScope): List<FamilyMember> =
    FamilyMember.entries.filter { owner ->
        when (scope) {
            RowVisibilityScope.VISIBLE -> viewer.canSee(owner)
            RowVisibilityScope.NET_WORTH -> viewer.sharesNetWorth(owner)
        }
    }

private fun rowMonth(row: Any?): String? = when (row) {
    is Transaction -> row.date.take(7)
    is IncomeRow -> row.month
    is BtcTransfer -> row.date.take(7)
    is BtcBuy -> row.date.take(7)
    is BtcBillPayRow -> row.month
    else -> null
}

private fun <Dto, Result> ConvexResult<ConvexValue>.decodePagedRows(
    decode: (JsonElement) -> Dto?,
    map: (Dto) -> Result,
): ConvexResult<PagedRows<Result>> = decode { value ->
    val obj = value.parsed as? JsonObject ?: return@decode null
    val contractVersion = obj.requiredLong("contractVersion")?.toInt() ?: return@decode null
    if (contractVersion != 1) return@decode null
    val owner = FamilyMember.fromKeyOrNull(obj.stringValue("owner")) ?: return@decode null
    val encodedRows = obj["rows"] as? JsonArray ?: return@decode null
    val rows = encodedRows.map { decode(it) ?: return@decode null }.map(map)
    val next = when (val raw = obj["nextCursor"]) {
        null, JsonNull -> null
        is JsonPrimitive -> raw.contentOrNull
        else -> return@decode null
    }
    val isDone = (obj["isDone"] as? JsonPrimitive)?.booleanOrNull ?: return@decode null
    val revision = (obj["domainRevision"] as? JsonPrimitive)?.doubleOrNull ?: return@decode null
    if (!revision.isFinite() || revision < 0.0) return@decode null
    PagedRows(contractVersion, owner, rows, next, isDone, revision)
}

private fun JsonObject.stringValue(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun <T> ConvexResult<*>.asFailure(): ConvexResult<T> = when (this) {
    is ConvexResult.Failed -> this
    ConvexResult.Disabled -> ConvexResult.Disabled
    ConvexResult.NotConfigured -> ConvexResult.NotConfigured
    ConvexResult.Unauthorized -> ConvexResult.Unauthorized
    ConvexResult.Missing -> ConvexResult.Missing
    is ConvexResult.Ok<*> -> ConvexResult.Failed(ConvexFailure.MalformedResponse)
}

private fun ConvexResult<ConvexValue>.decodeOwnerRevisions(): ConvexResult<OwnerRevisions> = decode { value ->
    val obj = value.parsed as? JsonObject ?: return@decode null
    val version = obj.requiredLong("contractVersion")?.toInt() ?: return@decode null
    if (version != 1) return@decode null
    val viewer = FamilyMember.fromKeyOrNull(obj.stringValue("viewer")) ?: return@decode null
    val owners = (obj["owners"] as? JsonArray)?.map { element ->
        val ownerObj = element as? JsonObject ?: return@map null
        val owner = FamilyMember.fromKeyOrNull(ownerObj.stringValue("owner")) ?: return@map null
        val revision = (ownerObj["revision"] as? JsonPrimitive)?.doubleOrNull ?: return@map null
        val updated = (ownerObj["updatedAtMs"] as? JsonPrimitive)?.doubleOrNull ?: return@map null
        val domains = (ownerObj["domains"] as? JsonObject)?.mapNotNull { (key, value) ->
            (value as? JsonPrimitive)?.doubleOrNull?.let { key to it }
        }?.toMap() ?: return@map null
        OwnerRevision(owner, revision, domains, updated)
    } ?: return@decode null
    if (owners.any { it == null }) return@decode null
    OwnerRevisions(version, viewer, owners.filterNotNull())
}
