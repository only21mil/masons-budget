package com.sats21m.vogelvault.data

import com.sats21m.vogelvault.domain.FamilyMember
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Closed Convex query catalogue.
 *
 * Callers cannot spell an arbitrary path or smuggle an untyped argument into the
 * request. Adding a query requires a case here and a decision about every JSON
 * type its server validator accepts.
 */
internal sealed class ConvexQuery(val path: String) {
    abstract fun arguments(): JsonObject

    data object ListDataFiles : ConvexQuery("dataFiles:list") {
        override fun arguments(): JsonObject = JsonObject(emptyMap())
    }

    data object GetDataFileVersions : ConvexQuery("dataFiles:getVersions") {
        override fun arguments(): JsonObject = JsonObject(emptyMap())
    }

    data class GetDataFile(val name: String) : ConvexQuery("dataFiles:get") {
        init {
            require(name.isNotBlank()) { "data file name must not be blank" }
        }

        override fun arguments(): JsonObject = jsonArguments("name" to JsonPrimitive(name))
    }

    data class GetBudgetDocument(
        val viewer: FamilyMember,
        val scope: BudgetQueryScope,
    ) : ConvexQuery("tables:getBudgetDocument") {
        override fun arguments(): JsonObject = jsonArguments(
            "viewer" to JsonPrimitive(viewer.key),
            "scope" to JsonPrimitive(scope.wireValue),
        )
    }

    data class GetBtcSnapshotMetadata(
        val viewer: FamilyMember,
        val scope: RowVisibilityScope,
    ) : ConvexQuery("tables:getBtcSnapshotMetadata") {
        override fun arguments(): JsonObject = jsonArguments(
            "viewer" to JsonPrimitive(viewer.key),
            "scope" to JsonPrimitive(scope.wireValue),
        )
    }

    data class ListBtcBalanceDocuments(
        val viewer: FamilyMember,
        val scope: RowVisibilityScope,
    ) : ConvexQuery("tables:listBtcBalanceDocuments") {
        override fun arguments(): JsonObject = jsonArguments(
            "viewer" to JsonPrimitive(viewer.key),
            "scope" to JsonPrimitive(scope.wireValue),
        )
    }

    data class GetFinanceDocument(
        val viewer: FamilyMember,
        val scope: RowVisibilityScope,
    ) : ConvexQuery("tables:getFinanceDocument") {
        override fun arguments(): JsonObject = jsonArguments(
            "viewer" to JsonPrimitive(viewer.key),
            "scope" to JsonPrimitive(scope.wireValue),
        )
    }

    data object GetMarketQuoteSnapshot : ConvexQuery("marketQuotes:getSnapshot") {
        override fun arguments(): JsonObject = JsonObject(emptyMap())
    }

    data class GetOwnerRevisions(val viewer: FamilyMember) : ConvexQuery("tables:getOwnerRevisions") {
        override fun arguments(): JsonObject = jsonArguments("viewer" to JsonPrimitive(viewer.key))
    }

    private companion object {
        fun jsonArguments(vararg entries: Pair<String, JsonElement>): JsonObject =
            JsonObject(linkedMapOf(*entries))
    }
}

/** Cursor-paged public row query. The server validates pageSize and cursor. */
internal sealed class ConvexPagedQuery(
    path: String,
    val viewer: FamilyMember,
    val owner: FamilyMember,
    val cursor: String?,
    val pageSize: Int,
) : ConvexQuery(path) {
    init {
        require(pageSize in 1..500) { "pageSize must be between 1 and 500" }
    }

    protected fun pagedArguments(vararg extra: Pair<String, JsonElement>): JsonObject =
        JsonObject(buildMap {
            put("viewer", JsonPrimitive(viewer.key))
            put("owner", JsonPrimitive(owner.key))
            put("cursor", cursor?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull)
            put("pageSize", JsonPrimitive(pageSize))
            extra.forEach { (key, value) -> put(key, value) }
        })

    data class Transactions(
        val forViewer: FamilyMember, val forOwner: FamilyMember, val pageCursor: String?, val size: Int,
    ) : ConvexPagedQuery("tables:listTransactionsPage", forViewer, forOwner, pageCursor, size) {
        override fun arguments(): JsonObject = pagedArguments()
    }
    data class Income(
        val forViewer: FamilyMember, val forOwner: FamilyMember, val pageCursor: String?, val size: Int,
    ) : ConvexPagedQuery("tables:listIncomePage", forViewer, forOwner, pageCursor, size) {
        override fun arguments(): JsonObject = pagedArguments()
    }
    data class Todos(
        val forViewer: FamilyMember, val forOwner: FamilyMember, val doneValue: Boolean,
        val pageCursor: String?, val size: Int,
    ) : ConvexPagedQuery("tables:listTodosPage", forViewer, forOwner, pageCursor, size) {
        override fun arguments(): JsonObject = pagedArguments("done" to JsonPrimitive(doneValue))
    }
    data class BtcBuys(
        val forViewer: FamilyMember, val forOwner: FamilyMember, val scope: RowVisibilityScope,
        val pageCursor: String?, val size: Int,
    ) : ConvexPagedQuery("tables:listBtcBuysPage", forViewer, forOwner, pageCursor, size) {
        override fun arguments(): JsonObject = pagedArguments("scope" to JsonPrimitive(scope.wireValue))
    }
    data class BtcBillPays(
        val forViewer: FamilyMember, val forOwner: FamilyMember, val scope: RowVisibilityScope,
        val pageCursor: String?, val size: Int,
    ) : ConvexPagedQuery("tables:listBtcBillPaysPage", forViewer, forOwner, pageCursor, size) {
        override fun arguments(): JsonObject = pagedArguments("scope" to JsonPrimitive(scope.wireValue))
    }
    data class BtcTransfers(
        val forViewer: FamilyMember, val forOwner: FamilyMember, val scope: RowVisibilityScope,
        val pageCursor: String?, val size: Int,
    ) : ConvexPagedQuery("tables:listBtcTransfersPage", forViewer, forOwner, pageCursor, size) {
        override fun arguments(): JsonObject = pagedArguments("scope" to JsonPrimitive(scope.wireValue))
    }
    data class BtcAccounts(
        val forViewer: FamilyMember, val forOwner: FamilyMember, val scope: RowVisibilityScope,
        val pageCursor: String?, val size: Int,
    ) : ConvexPagedQuery("tables:listBtcAccountsPage", forViewer, forOwner, pageCursor, size) {
        override fun arguments(): JsonObject = pagedArguments("scope" to JsonPrimitive(scope.wireValue))
    }
}

/** Explicit wider-visible versus narrower-net-worth row scope. */
enum class RowVisibilityScope(internal val wireValue: String) {
    VISIBLE("visible"),
    NET_WORTH("netWorth"),
}

/** Budget reads have one legal scope; its type makes the literal explicit. */
enum class BudgetQueryScope(internal val wireValue: String) {
    NET_WORTH("netWorth"),
}
