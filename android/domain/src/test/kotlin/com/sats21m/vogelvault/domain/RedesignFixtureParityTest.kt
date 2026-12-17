package com.sats21m.vogelvault.domain

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.math.BigDecimal
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

class RedesignFixtureParityTest {
    @Test
    fun `Money Out Today matches the shared fixture after sibling integration`() {
        val fixture = requireFixture("money-out-today-cases.json")
        val root = JsonParser.parseString(fixture.readText()).asJsonObject
        val date = root.string("date")
        val transactions = root.array("transactions").map { element ->
            val row = element.asJsonObject
            Transaction(
                id = row.string("id"),
                date = row.string("date"),
                merchant = row.string("id"),
                amount = row.string("amountCents").toLong(),
                category = row.string("category"),
                owner = row.owner("owner"),
            )
        }
        val billPays = root.array("billPays").map { element ->
            val row = element.asJsonObject
            BtcBillPay(
                id = row.string("id"),
                date = row.string("date"),
                merchant = row.string("id"),
                category = if (row.optionalString("budgetEffect") == "credit_card_payment") {
                    "Credit Card Payment"
                } else {
                    "Bills"
                },
                budgetEffect = BillPayBudgetEffect.fromWireOrDefault(
                    row.optionalString("budgetEffect") ?: "budget_category",
                ),
                amountUsdCents = row.string("principalCents").toLong(),
                btcSpentSats = 1L,
                feeUsdCents = row.string("feeUsdCents").toLong(),
                platform = null,
                note = null,
                owner = row.owner("owner"),
            )
        }

        root.array("cases").forEach { element ->
            val case = element.asJsonObject
            val result = deriveMoneyOutToday(
                activeProfile = case.owner("activeProfile"),
                day = date,
                transactions = transactions,
                billPays = billPays,
            )
            assertEquals(case.owner("expectedOwner"), result.owner)
            assertEquals(case.string("expectedTotalCents").toLong(), result.totalCents)
            assertEquals(
                case.array("expectedSourceIds").map { it.asString },
                result.sourceIds,
            )
        }
    }

    @Test
    fun `budget spend and money out match every profile in the shared parity fixture`() {
        val root = JsonParser.parseString(requireFixture("budget-moneyout-parity-cases.json").readText()).asJsonObject
        assertEquals(1, root.get("contractVersion").asInt)
        val month = root.string("month")
        val transactions = root.array("transactions").map { element ->
            val row = element.asJsonObject
            Transaction(
                id = row.string("id"),
                date = row.string("date"),
                merchant = row.string("id"),
                amount = row.string("amountCents").toLong(),
                category = row.string("category"),
                owner = row.owner("owner"),
            )
        }
        val billPays = root.array("billPays").map { element ->
            val row = element.asJsonObject
            BtcBillPay(
                id = row.string("id"),
                date = row.string("date"),
                merchant = row.string("id"),
                category = row.string("category"),
                // An absent budgetEffect is a legacy credit-card payment and counts nothing.
                budgetEffect = BillPayBudgetEffect.fromWireOrDefault(row.optionalString("budgetEffect")),
                amountUsdCents = row.string("amountUsdCents").toLong(),
                btcSpentSats = 1L,
                feeUsdCents = row.string("feeUsdCents").toLong(),
                platform = null,
                note = null,
                owner = row.owner("owner"),
            )
        }
        assertEquals(9, transactions.size)
        assertEquals(4, billPays.size)
        assertEquals(
            listOf(null, "credit_card_payment", "budget_category"),
            listOf(
                root.array("billPays").first { it.asJsonObject.string("id") == "b4" }.asJsonObject
                    .optionalString("budgetEffect"),
                root.array("billPays").first { it.asJsonObject.string("id") == "b2" }.asJsonObject
                    .optionalString("budgetEffect"),
                root.array("billPays").first { it.asJsonObject.string("id") == "b3" }.asJsonObject
                    .optionalString("budgetEffect"),
            ),
        )

        val budgets = root.getAsJsonObject("budgets")
        val adult = budgetFrom(budgets.getAsJsonObject("adult"), month)
        val mason = budgetFrom(budgets.getAsJsonObject("mason"), month)
        val expectations = root.getAsJsonObject("expect")
        assertEquals(setOf("rachel", "victor", "mason"), expectations.keySet())

        for (profile in listOf(FamilyMember.RACHEL, FamilyMember.VICTOR, FamilyMember.MASON)) {
            val label = profile.key
            val expected = expectationFor(expectations, label)
            val expectedBudget = expected.getAsJsonObject("budget")
            val scopedTransactions = transactions.budgetTransactionsFor(profile)
            val scopedBillPays = billPays.budgetBillPaysFor(profile)
            val spend = requireNotNull(
                deriveBudgetSpend(if (profile.isAdult) adult else mason, scopedTransactions, scopedBillPays),
            ) { label }

            val expectedCategories = expectedBudget.array("categories")
            assertEquals(expectedCategories.size(), spend.categories.size, "$label category count")
            expectedCategories.forEachIndexed { index, element ->
                val category = element.asJsonObject
                val actual = spend.categories[index]
                assertEquals(category.string("name"), actual.name, "$label category $index name")
                assertEquals(category.string("spent").toLong(), actual.spentCents, "$label ${actual.name} spent")
                assertEquals(category.string("remaining").toLong(), actual.remainingCents, "$label ${actual.name} remaining")
                assertEquals(category.get("isOverBudget").asBoolean, actual.isOverBudget, "$label ${actual.name} over budget")
            }
            assertEquals(expectedBudget.string("planned").toLong(), spend.plannedCents, "$label planned")
            assertEquals(expectedBudget.string("actual").toLong(), spend.actualCents, "$label actual")
            assertEquals(expectedBudget.string("remaining").toLong(), spend.remainingCents, "$label remaining")
            assertEquals(expectedBudget.string("uncategorised").toLong(), spend.uncategorisedCents, "$label uncategorised")
            assertEquals(expectedBudget.string("totalSpend").toLong(), spend.totalSpend, "$label totalSpend")
            assertEquals(expectedBudget.get("overBudgetCount").asInt, spend.overBudgetCount, "$label overBudgetCount")

            val expectedByDay = expected.getAsJsonObject("moneyOutByDay").entrySet()
                .associate { (day, cents) -> day to cents.asString.toLong() }
            val days = (scopedTransactions.map { it.date } + scopedBillPays.map { it.date })
                .filter { it.startsWith(month) }
                .distinct()
            val actualByDay = days.associateWith { day ->
                deriveMoneyOutToday(profile, day, transactions, billPays).totalCents
            }
            assertEquals(expectedByDay, actualByDay, "$label moneyOutByDay")

            val monthSum = actualByDay.values.sum()
            assertEquals(expected.string("moneyOutMonthSum").toLong(), monthSum, "$label moneyOutMonthSum")
            // The two derivations must never disagree on a month.
            assertEquals(spend.totalSpend, monthSum, "$label budget total vs money out")
        }
    }

    private fun expectationFor(expectations: JsonObject, key: String): JsonObject {
        val node = expectations.getAsJsonObject(key)
        val target = node.optionalString("sameAs") ?: return node
        val resolved = expectations.getAsJsonObject(target)
        check(resolved.optionalString("sameAs") == null) { "sameAs must name a concrete profile: $key -> $target" }
        return resolved
    }

    @Test
    fun `over-cap ledger matches its golden expect block for every viewer and table`() {
        val root = JsonParser.parseString(requireFixture("over-cap-ledger.json").readText()).asJsonObject
        assertEquals(1, root.get("contractVersion").asInt)
        val expect = root.getAsJsonObject("expect")
        // The golden block ships viewer-first (expect.<viewer>.<table>) and table-first
        // (expect.<table>.<viewer>) views of the same numbers.
        val viewers = setOf("victor", "rachel", "mason", "maddox")
        val tables = setOf("transactions", "income", "todos", "btcBuys", "btcBillPays", "btcTransfers", "btcAccounts")
        assertEquals(viewers + tables, expect.keySet())
        for (viewer in viewers) {
            for (table in tables) {
                assertEquals(
                    expect.getAsJsonObject(viewer).getAsJsonObject(table),
                    expect.getAsJsonObject(table).getAsJsonObject(viewer),
                    "$viewer.$table viewer-first vs table-first golden",
                )
            }
        }

        data class Rule(
            val idKey: String,
            val sortKey: String?,
            val amountKey: String?,
            val sumKey: String?,
        )
        val rules = mapOf(
            "transactions" to Rule("txId", "date", "amountCents", "sumCents"),
            "income" to Rule("incomeId", "date", "amountCents", "sumCents"),
            "todos" to Rule("todoId", "updatedAtMs", null, null),
            "btcBuys" to Rule("buyId", "date", "sats", "sumSats"),
            "btcBillPays" to Rule("billPayId", "date", "amountUsdCents", "sumCents"),
            "btcTransfers" to Rule("transferId", "date", "sats", "sumSats"),
            "btcAccounts" to Rule("key", null, "sats", "sumSats"),
        )
        // The over-cap rows are 'one household': adults see every owner, a child only itself.
        fun owners(viewer: FamilyMember, table: String): Set<String> =
            if (table == "todos") setOf(viewer.key)
            else if (viewer.isAdult) FamilyMember.entries.map { it.key }.toSet()
            else setOf(viewer.key)

        var checked = 0
        for (viewer in FamilyMember.entries) {
            for ((table, rule) in rules) {
                val rows = root.array(table).map { it.asJsonObject }.filter { it.string("owner") in owners(viewer, table) }
                // Section 6.3 order: date (updatedAtMs for todos) descending, then id descending;
                // accounts are owner ascending, then key ascending. Ids are zero-padded.
                val ordered = when {
                    table == "btcAccounts" ->
                        rows.sortedWith(compareBy({ it.string("owner") }, { it.string(rule.idKey) }))
                    table == "todos" ->
                        rows.sortedWith(
                            compareByDescending<JsonObject> { it.get("updatedAtMs").asLong }
                                .thenByDescending { it.string(rule.idKey) },
                        )
                    else ->
                        rows.sortedWith(
                            compareByDescending<JsonObject> { it.string(requireNotNull(rule.sortKey)) }
                                .thenByDescending { it.string(rule.idKey) },
                        )
                }
                val label = "${viewer.key}.$table"
                val golden = expect.getAsJsonObject(viewer.key).getAsJsonObject(table)
                assertEquals(golden.get("rowCount").asInt, ordered.size, "$label rowCount")
                assertEquals(
                    golden.get("firstId").takeUnless { it.isJsonNull }?.asString,
                    ordered.firstOrNull()?.string(rule.idKey),
                    "$label firstId",
                )
                assertEquals(
                    golden.get("lastId").takeUnless { it.isJsonNull }?.asString,
                    ordered.lastOrNull()?.string(rule.idKey),
                    "$label lastId",
                )
                if (rule.sumKey != null && rule.amountKey != null) {
                    val sum = ordered.fold(BigInteger.ZERO) { total, row ->
                        total + BigInteger(row.string(rule.amountKey))
                    }
                    assertEquals(golden.string(rule.sumKey), sum.toString(), "$label ${rule.sumKey}")
                }
                checked += 1
            }
        }
        assertEquals(FamilyMember.entries.size * rules.size, checked)
        // The fixture really crosses the 2,000-row cliff for the adult union.
        assertTrue(expect.getAsJsonObject("victor").getAsJsonObject("transactions").get("rowCount").asInt > 2_000)
    }

    private fun budgetFrom(value: JsonObject, month: String): Budget = Budget(
        month = month,
        categories = value.array("categories").map { element ->
            val category = element.asJsonObject
            BudgetCategory(category.string("name"), category.string("budgetCents").toLong(), 0L)
        },
        owner = value.owner("owner"),
    )

    @Test
    fun `category deletion matches the shared fixture after sibling integration`() {
        val fixture = requireFixture("budget-category-deletion-cases.json")
        val root = JsonParser.parseString(fixture.readText()).asJsonObject

        root.array("accepted").forEach { element ->
            val case = element.asJsonObject
            val revision = case.get("baseUpdatedAtMs").checkedRevision()
            val categoryName = case.string("categoryName")
            val result = validateCurrentMonthCategoryDelete(
                activeProfile = case.owner("activeProfile"),
                currentMonth = case.string("currentMonth"),
                budget = Budget(
                    month = case.string("currentMonth"),
                    categories = listOf(BudgetCategory(categoryName, 1L, 0L)),
                    owner = case.owner("budgetOwner"),
                    updatedAtMs = requireNotNull(revision),
                ),
                sourceFile = case.string("sourceFile"),
                categoryName = categoryName,
                baseUpdatedAtMs = revision,
            )
            assertEquals(null, result.rejection, case.string("name"))
            assertEquals(case.owner("expectedOwner"), result.intent?.owner, case.string("name"))
        }

        val accepted = root.array("accepted").first().asJsonObject
        root.array("rejected").forEach { element ->
            val case = element.asJsonObject
            val replace = case.getAsJsonObject("replace") ?: JsonObject()
            val revisionElement = replace.get("baseUpdatedAtMs") ?: accepted.get("baseUpdatedAtMs")
            val revision = revisionElement.checkedRevision()
            val expected = rejection(case.string("reason"))
            if (revision == null) {
                assertEquals(CategoryDeleteRejection.INVALID_REVISION, expected, case.string("name"))
                return@forEach
            }
            val currentMonth = replace.optionalString("currentMonth") ?: accepted.string("currentMonth")
            val categoryName = replace.optionalString("categoryName") ?: accepted.string("categoryName")
            val result = validateCurrentMonthCategoryDelete(
                activeProfile = replace.optionalOwner("activeProfile") ?: accepted.owner("activeProfile"),
                currentMonth = currentMonth,
                budget = Budget(
                    month = case.optionalString("budgetMonth") ?: accepted.string("currentMonth"),
                    categories = listOf(BudgetCategory("Groceries", 1L, 0L)),
                    owner = case.optionalOwner("budgetOwner") ?: accepted.owner("budgetOwner"),
                    updatedAtMs = accepted.get("baseUpdatedAtMs").checkedRevision()!!,
                ),
                sourceFile = replace.optionalString("sourceFile") ?: accepted.string("sourceFile"),
                categoryName = categoryName,
                baseUpdatedAtMs = revision,
            )
            assertEquals(expected, result.rejection, case.string("name"))
        }
    }

    @Test
    fun `budget plan carry matches the shared fixture after sibling integration`() {
        val fixture = requireFixture("budget-plan-carry-cases.json")
        val root = JsonParser.parseString(fixture.readText()).asJsonObject
        assertEquals(1, root.get("contractVersion").asInt)

        root.array("accepted").forEach { element ->
            val case = element.asJsonObject
            val revision = requireNotNull(case.get("baseUpdatedAtMs").checkedRevision())
            val result = validateBudgetPlanCarry(
                activeProfile = case.owner("activeProfile"),
                currentMonth = case.string("currentMonth"),
                selectedMonth = case.optionalString("selectedMonth"),
                budget = Budget(
                    month = case.string("budgetMonth"),
                    categories = listOf(BudgetCategory("Groceries", 1L, 0L)),
                    owner = case.owner("budgetOwner"),
                    updatedAtMs = revision,
                ),
                baseUpdatedAtMs = revision,
            )
            assertEquals(null, result.rejection, case.string("name"))
            assertEquals(
                BudgetPlanCarryIntent(
                    owner = case.owner("expectedOwner"),
                    sourceFile = case.string("expectedSourceFile"),
                    fromMonth = case.string("expectedFromMonth"),
                    toMonth = case.string("expectedToMonth"),
                    baseUpdatedAtMs = revision,
                ),
                result.intent,
                case.string("name"),
            )
        }

        val accepted = root.array("accepted").first().asJsonObject
        val acceptedRevision = accepted.get("baseUpdatedAtMs").checkedRevision()!!
        root.array("rejected").forEach { element ->
            val case = element.asJsonObject
            val replace = case.getAsJsonObject("replace") ?: JsonObject()
            val revision = (replace.get("baseUpdatedAtMs") ?: accepted.get("baseUpdatedAtMs")).checkedRevision()
            val expected = carryRejection(case.string("reason"))
            if (revision == null) {
                assertEquals(BudgetPlanCarryRejection.INVALID_REVISION, expected, case.string("name"))
                return@forEach
            }
            val result = validateBudgetPlanCarry(
                activeProfile = replace.optionalOwner("activeProfile") ?: accepted.owner("activeProfile"),
                currentMonth = replace.optionalString("currentMonth") ?: accepted.string("currentMonth"),
                selectedMonth = replace.optionalString("selectedMonth") ?: accepted.optionalString("selectedMonth"),
                budget = Budget(
                    month = case.optionalString("budgetMonth") ?: accepted.string("budgetMonth"),
                    categories = listOf(BudgetCategory("Groceries", 1L, 0L)),
                    owner = case.optionalOwner("budgetOwner") ?: accepted.owner("budgetOwner"),
                    updatedAtMs = acceptedRevision,
                ),
                baseUpdatedAtMs = revision,
            )
            assertEquals(expected, result.rejection, case.string("name"))
        }
    }

    private fun carryRejection(value: String): BudgetPlanCarryRejection = when (value) {
        "invalid-current-month" -> BudgetPlanCarryRejection.INVALID_CURRENT_MONTH
        "invalid-selected-month" -> BudgetPlanCarryRejection.INVALID_SELECTED_MONTH
        "unsupported-profile" -> BudgetPlanCarryRejection.UNSUPPORTED_PROFILE
        "owner-mismatch" -> BudgetPlanCarryRejection.OWNER_MISMATCH
        "invalid-plan-month" -> BudgetPlanCarryRejection.INVALID_PLAN_MONTH
        "plan-is-current" -> BudgetPlanCarryRejection.PLAN_IS_CURRENT
        "invalid-revision" -> BudgetPlanCarryRejection.INVALID_REVISION
        "revision-mismatch" -> BudgetPlanCarryRejection.REVISION_MISMATCH
        else -> error("Unknown budget plan carry rejection: $value")
    }

    private fun requireFixture(name: String): File {
        var directory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        while (true) {
            val candidate = File(directory, "shared/domain/fixtures/$name")
            if (candidate.isFile) return candidate
            directory = directory.parentFile ?: break
        }
        assumeTrue(false, "requires sibling shared fixture $name at final integration")
        error("unreachable after skipped parity assumption")
    }

    private fun JsonObject.string(key: String): String = get(key).asString
    private fun JsonObject.optionalString(key: String): String? = get(key)?.asString
    private fun JsonObject.array(key: String) = getAsJsonArray(key)
    private fun JsonObject.owner(key: String): FamilyMember =
        requireNotNull(FamilyMember.fromKeyOrNull(string(key)))
    private fun JsonObject.optionalOwner(key: String): FamilyMember? =
        optionalString(key)?.let(FamilyMember::fromKeyOrNull)

    private fun JsonElement.checkedRevision(): Long? = runCatching {
        val decimal = BigDecimal(asJsonPrimitive.asString)
        val value = decimal.longValueExact()
        value.takeIf { it in 1L..9_007_199_254_740_991L }
    }.getOrNull()

    private fun rejection(value: String): CategoryDeleteRejection = when (value) {
        "invalid-current-month" -> CategoryDeleteRejection.INVALID_CURRENT_MONTH
        "unsupported-profile" -> CategoryDeleteRejection.UNSUPPORTED_PROFILE
        "owner-mismatch" -> CategoryDeleteRejection.OWNER_MISMATCH
        "month-mismatch" -> CategoryDeleteRejection.MONTH_MISMATCH
        "source-mismatch" -> CategoryDeleteRejection.SOURCE_MISMATCH
        "invalid-category" -> CategoryDeleteRejection.INVALID_CATEGORY
        "missing-category" -> CategoryDeleteRejection.MISSING_CATEGORY
        "ambiguous-category" -> CategoryDeleteRejection.AMBIGUOUS_CATEGORY
        "invalid-revision" -> CategoryDeleteRejection.INVALID_REVISION
        "revision-mismatch" -> CategoryDeleteRejection.REVISION_MISMATCH
        else -> error("Unknown category deletion rejection: $value")
    }
}
