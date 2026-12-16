package com.sats21m.vogelvault.data

import com.sats21m.vogelvault.data.PagedRowTestServer.Companion.convexInt64
import com.sats21m.vogelvault.data.PagedRowTestServer.Companion.offsetPage
import com.sats21m.vogelvault.domain.FamilyMember
import com.sats21m.vogelvault.domain.Freshness
import com.sats21m.vogelvault.domain.Transaction
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Runs the shared multi-owner over-cap ledger (more than 2,000 rows per table)
 * through the real Convex row repository, cursor assembler, and read-model
 * loader. Only the HTTP transport is synthetic; every page is decoded by the
 * production DTOs and fenced by the production revision logic.
 */
class OverCapLedgerFixtureTest {
    private val fixture: JsonObject by lazy {
        Json.parseToJsonElement(findFixture("over-cap-ledger.json").readText()).jsonObject
    }

    private fun table(name: String): List<JsonObject> =
        fixture.getValue(name).jsonArray.map { it.jsonObject }

    @Test
    fun `multi-owner over-cap transactions page through the real repository`() = runBlocking {
        val source = table("transactions")
        assertTrue(source.size > 2_000)
        assertTrue(source.map { it.text("owner") }.toSet().size > 1)
        val server = serverFor(mapOf("tables:listTransactionsPage" to source.map(::transactionWire)))

        val result = PagedRowTestServer.repository(server).listTransactions(FamilyMember.VICTOR)

        val snapshot = assertIs<ConvexResult.Ok<RowSnapshot<Transaction>>>(result).value
        assertTrue(snapshot.complete)
        assertEquals(source.size, snapshot.rows.size)
        assertEquals(source.map { it.text("txId") }.toSet(), snapshot.rows.map { it.id }.toSet())
        assertEquals(
            source.groupingBy { it.text("owner") }.eachCount(),
            snapshot.rows.groupingBy { it.owner.key }.eachCount(),
        )
        assertEquals(source.sumOf { it.text("amountCents").toLong() }, snapshot.rows.sumOf { it.amount })
        // Deterministic cross-owner order: newest date first, then id descending.
        snapshot.rows.zipWithNext().forEach { (newer, older) ->
            assertTrue(
                newer.date > older.date ||
                    (newer.date == older.date && naturalCompare(newer.id, older.id) > 0),
                "out of order: ${newer.id} before ${older.id}",
            )
        }
        // Every owner is read in full 250-row pages at one fenced revision.
        val pagesByOwner = server.pageRequests.groupingBy { it.owner }.eachCount()
        val expectedPages = FamilyMember.entries.associate { owner ->
            val count = source.count { it.text("owner") == owner.key }
            owner.key to maxOf(1, (count + PAGE_SIZE - 1) / PAGE_SIZE)
        }
        assertEquals(expectedPages, pagesByOwner)
        assertTrue(server.pageRequests.all { it.pageSize == PAGE_SIZE })
    }

    @Test
    fun `over-cap fixture loads every paged projection live through the read-model loader`() = runBlocking {
        val tables = mapOf(
            "tables:listTransactionsPage" to table("transactions").map(::transactionWire),
            "tables:listIncomePage" to table("income").map(::incomeWire),
            "tables:listTodosPage" to table("todos").map(::todoWire),
            "tables:listBtcBuysPage" to table("btcBuys").map(::buyWire),
            "tables:listBtcBillPaysPage" to table("btcBillPays").map(::billPayWire),
            "tables:listBtcTransfersPage" to table("btcTransfers").map(::transferWire),
            "tables:listBtcAccountsPage" to table("btcAccounts").map(::accountWire),
        )
        val server = serverFor(tables)

        val loaded = RowReadModelLoader(PagedRowTestServer.repository(server), nowMillis = { 1L })
            .loadWithOwnerRevisions(FamilyMember.VICTOR)
        val model = loaded.model

        assertEquals(emptySet(), model.rowReadDiagnostics)
        for (slice in listOf(
            model.transactions, model.income, model.todos, model.btcBuys,
            model.btcBillPays, model.btcTransfers, model.btcAccounts,
        )) {
            assertEquals(Freshness.LIVE, slice.status, slice.source)
        }
        assertEquals(table("transactions").size, model.transactions.value.size)
        assertEquals(table("income").size, model.income.value.size)
        assertEquals(table("btcBuys").size, model.btcBuys.value.size)
        assertEquals(table("btcBillPays").size, model.btcBillPays.value.size)
        assertEquals(table("btcTransfers").size, model.btcTransfers.value.size)
        assertEquals(table("btcAccounts").size, model.btcAccounts.value.size)
        // Todos are owner-scoped: Victor reads only his own, across both partitions.
        val victorTodos = table("todos").filter { it.text("owner") == "victor" }
        assertTrue(victorTodos.size > 2_000)
        assertEquals(victorTodos.size, model.todos.value.size)
        assertEquals(
            victorTodos.associate { it.text("todoId") to it.getValue("done").jsonPrimitive.boolean },
            model.todos.value.associate { it.id to it.done },
        )
        val todoPartitions = server.pageRequests.filter { it.path == "tables:listTodosPage" }
            .groupingBy { it.done }.eachCount()
        assertEquals(setOf(false, true), todoPartitions.keys)
        // One owner-revision probe serves every projection in the load.
        assertEquals(1, server.ownerRevisionProbes)
        assertEquals(FamilyMember.VICTOR, loaded.ownerRevisions?.viewer)
    }

    private fun serverFor(tables: Map<String, List<JsonObject>>): PagedRowTestServer =
        PagedRowTestServer(respondPage = { request ->
            val rows = tables[request.path].orEmpty().filter { row ->
                row.text("owner") == request.owner &&
                    (request.done == null || row.getValue("done").jsonPrimitive.boolean == request.done)
            }
            offsetPage(rows, request, revision = FIXTURE_REVISION)
        })

    private fun transactionWire(row: JsonObject): JsonObject {
        val amount = row.text("amountCents").toLong()
        return wire(
            "txId" to row.text("txId"),
            "owner" to row.text("owner"),
            "date" to row.text("date"),
            "month" to row.text("date").take(7),
            "merchant" to "Synthetic merchant",
            "amountCents" to convexInt64(amount),
            "spendAmount" to convexInt64(amount),
            "displaySpendAmount" to convexInt64(amount),
            "hasOppositeSpendSign" to false,
            "category" to row.text("category"),
            "updatedAtMs" to 1,
        )
    }

    private fun incomeWire(row: JsonObject): JsonObject = wire(
        "incomeId" to row.text("incomeId"),
        "owner" to row.text("owner"),
        "date" to row.text("date"),
        "month" to row.text("date").take(7),
        "amountCents" to convexInt64(row.text("amountCents").toLong()),
        "source" to "Synthetic payroll",
        "updatedAtMs" to 1,
    )

    private fun todoWire(row: JsonObject): JsonObject = wire(
        "todoId" to row.text("todoId"),
        "owner" to row.text("owner"),
        "title" to "Synthetic task",
        "done" to row.getValue("done").jsonPrimitive.boolean,
        "flagged" to false,
        "updatedAtMs" to row.getValue("updatedAtMs").jsonPrimitive.content.toLong(),
    )

    private fun buyWire(row: JsonObject): JsonObject = wire(
        "buyId" to row.text("buyId"),
        "owner" to row.text("owner"),
        "date" to row.text("date"),
        "month" to row.text("date").take(7),
        "source" to "Synthetic exchange",
        "sats" to convexInt64(row.text("sats").toLong()),
        "priceUsdCents" to convexInt64(6_000_000L),
        "usdCents" to convexInt64(1L),
        "updatedAtMs" to 1,
    )

    private fun billPayWire(row: JsonObject): JsonObject = wire(
        "billPayId" to row.text("billPayId"),
        "owner" to row.text("owner"),
        "date" to row.text("date"),
        "month" to row.text("date").take(7),
        "merchant" to "Synthetic utility",
        "category" to "Bills",
        "amountUsdCents" to convexInt64(row.text("amountUsdCents").toLong()),
        "btcSpentSats" to convexInt64(1_000L),
        "btcPriceCents" to convexInt64(6_000_000L),
        "feeUsdCents" to convexInt64(0L),
        "updatedAtMs" to 1,
    )

    private fun transferWire(row: JsonObject): JsonObject = wire(
        "transferId" to row.text("transferId"),
        "owner" to row.text("owner"),
        "date" to row.text("date"),
        "month" to row.text("date").take(7),
        "fromAccountKey" to "synthetic-exchange",
        "toAccountKey" to "synthetic-cold",
        "sats" to convexInt64(row.text("sats").toLong()),
        "feeSats" to convexInt64(0L),
        "updatedAtMs" to 1,
    )

    private fun accountWire(row: JsonObject): JsonObject = wire(
        "key" to row.text("key"),
        "owner" to row.text("owner"),
        "label" to row.text("key"),
        "custody" to "self_custody",
        "sats" to convexInt64(row.text("sats").toLong()),
        "fiatCents" to convexInt64(0L),
        "asOf" to "2026-07-01",
        "schemaVersion" to convexInt64(2L),
        "updatedAtMs" to 1,
    )

    private fun wire(vararg fields: Pair<String, Any>): JsonObject =
        JsonObject(
            fields.associate { (key, value) ->
                key to when (value) {
                    is JsonElement -> value
                    is String -> JsonPrimitive(value)
                    is Boolean -> JsonPrimitive(value)
                    is Number -> JsonPrimitive(value)
                    else -> error("unsupported synthetic field $key")
                }
            },
        )

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    private fun findFixture(name: String): File {
        var directory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        while (true) {
            val candidate = File(directory, "shared/domain/fixtures/$name")
            if (candidate.isFile) return candidate
            directory = directory.parentFile ?: error("fixture not found: $name")
        }
    }

    private companion object {
        const val PAGE_SIZE = 250
        const val FIXTURE_REVISION = 7.0
    }
}
