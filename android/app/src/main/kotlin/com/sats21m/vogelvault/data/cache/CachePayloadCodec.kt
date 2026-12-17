package com.sats21m.vogelvault.data.cache

import com.sats21m.vogelvault.domain.BtcAccount
import com.sats21m.vogelvault.domain.BtcBalance
import com.sats21m.vogelvault.domain.BtcBillPay
import com.sats21m.vogelvault.domain.BtcTransfer
import com.sats21m.vogelvault.domain.Budget
import com.sats21m.vogelvault.domain.BudgetCategory
import com.sats21m.vogelvault.domain.BudgetIncome
import com.sats21m.vogelvault.domain.BillPayBudgetEffect
import com.sats21m.vogelvault.domain.Custody
import com.sats21m.vogelvault.domain.FamilyMember
import com.sats21m.vogelvault.domain.FiatValuation
import com.sats21m.vogelvault.domain.IncomeEntry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** Secret-free JSON encoding for nested read-model projections. */
internal object CachePayloadCodec {
    private val json = Json { isLenient = false; allowSpecialFloatingPointValues = false }

    fun encodeBudget(value: Budget?): String? = value?.let {
        encode(
            obj(
                "month" to JsonPrimitive(it.month),
                "owner" to JsonPrimitive(it.owner.key),
                "strategyNote" to it.strategyNote.asJson(),
                "updatedAtMs" to JsonPrimitive(it.updatedAtMs),
                "categories" to JsonArray(it.categories.map { category ->
                    obj(
                        "name" to JsonPrimitive(category.name),
                        "budgetCents" to JsonPrimitive(category.budgetCents),
                        "spentCents" to JsonPrimitive(category.spentCents),
                        "icon" to category.icon.asJson(),
                    )
                }),
                "income" to it.income?.let { income ->
                    obj(
                        "weeklyGrossCents" to JsonPrimitive(income.weeklyGrossCents),
                        "monthlyGrossCents" to JsonPrimitive(income.monthlyGrossCents),
                        "mtdIncomeCents" to JsonPrimitive(income.mtdIncomeCents),
                        "ytdIncomeCents" to JsonPrimitive(income.ytdIncomeCents),
                        "payFrequency" to income.payFrequency.asJson(),
                    )
                }.asJson(),
            ),
        )
    }

    fun decodeBudget(payload: String?): Budget? = payload?.let {
        parse(it)?.let { obj ->
            Budget(
                month = obj.string("month") ?: return@let null,
                owner = obj.member("owner") ?: return@let null,
                categories = obj.array("categories")?.mapNotNull { category ->
                    val row = category as? JsonObject ?: return@mapNotNull null
                    BudgetCategory(
                        name = row.string("name") ?: return@mapNotNull null,
                        budgetCents = row.long("budgetCents") ?: return@mapNotNull null,
                        spentCents = row.long("spentCents") ?: return@mapNotNull null,
                        icon = row.string("icon"),
                    )
                } ?: return@let null,
                income = obj.obj("income")?.let { income ->
                    BudgetIncome(
                        weeklyGrossCents = income.long("weeklyGrossCents") ?: return@let null,
                        monthlyGrossCents = income.long("monthlyGrossCents") ?: return@let null,
                        mtdIncomeCents = income.long("mtdIncomeCents") ?: return@let null,
                        ytdIncomeCents = income.long("ytdIncomeCents") ?: return@let null,
                        payFrequency = income.string("payFrequency"),
                    )
                },
                strategyNote = obj.string("strategyNote"),
                updatedAtMs = obj.long("updatedAtMs") ?: 0L,
            )
        }
    }

    fun encodeIncome(value: IncomeEntry): String = encode(
        obj(
            "id" to JsonPrimitive(value.id), "date" to JsonPrimitive(value.date),
            "month" to JsonPrimitive(value.month), "amountCents" to JsonPrimitive(value.amountCents),
            "sourceName" to JsonPrimitive(value.sourceName), "note" to value.note.asJson(),
            "owner" to JsonPrimitive(value.owner.key),
        ),
    )

    fun decodeIncome(payload: String): IncomeEntry? = parse(payload)?.let {
        IncomeEntry(
            id = it.string("id") ?: return@let null,
            date = it.string("date") ?: return@let null,
            month = it.string("month") ?: return@let null,
            amountCents = it.long("amountCents") ?: return@let null,
            sourceName = it.string("sourceName") ?: return@let null,
            note = it.string("note"),
            owner = it.member("owner") ?: return@let null,
        )
    }

    fun encodeBillPay(value: BtcBillPay): String = encode(
        obj(
            "id" to JsonPrimitive(value.id), "date" to JsonPrimitive(value.date),
            "merchant" to JsonPrimitive(value.merchant), "category" to JsonPrimitive(value.category),
            "budgetEffect" to value.budgetEffect?.wireValue.asJson(),
            "amountUsdCents" to JsonPrimitive(value.amountUsdCents),
            "btcSpentSats" to JsonPrimitive(value.btcSpentSats),
            "btcPriceCents" to JsonPrimitive(value.btcPriceCents),
            "feeUsdCents" to JsonPrimitive(value.feeUsdCents),
            "platform" to value.platform.asJson(), "note" to value.note.asJson(),
            "reference" to value.reference.asJson(), "owner" to JsonPrimitive(value.owner.key),
            "updatedAtMs" to JsonPrimitive(value.updatedAtMs),
        ),
    )

    fun decodeBillPay(payload: String): BtcBillPay? = parse(payload)?.let {
        BtcBillPay(
            id = it.string("id") ?: return@let null,
            date = it.string("date") ?: return@let null,
            merchant = it.string("merchant") ?: return@let null,
            category = it.string("category") ?: return@let null,
            budgetEffect = BillPayBudgetEffect.fromWireOrNull(it.string("budgetEffect")),
            amountUsdCents = it.long("amountUsdCents") ?: return@let null,
            btcSpentSats = it.long("btcSpentSats") ?: return@let null,
            btcPriceCents = it.long("btcPriceCents") ?: return@let null,
            feeUsdCents = it.long("feeUsdCents") ?: return@let null,
            platform = it.string("platform"), note = it.string("note"),
            reference = it.string("reference"), owner = it.member("owner") ?: return@let null,
            updatedAtMs = it.long("updatedAtMs") ?: 0L,
        )
    }

    fun encodeTransfer(value: BtcTransfer): String = encode(
        obj(
            "id" to JsonPrimitive(value.id), "owner" to JsonPrimitive(value.owner.key),
            "date" to JsonPrimitive(value.date), "fromAccountKey" to JsonPrimitive(value.fromAccountKey),
            "toAccountKey" to JsonPrimitive(value.toAccountKey), "sats" to JsonPrimitive(value.sats),
            "feeSats" to JsonPrimitive(value.feeSats), "note" to value.note.asJson(),
            "updatedAtMs" to JsonPrimitive(value.updatedAtMs),
        ),
    )

    fun decodeTransfer(payload: String): BtcTransfer? = parse(payload)?.let {
        BtcTransfer(
            id = it.string("id") ?: return@let null, owner = it.member("owner") ?: return@let null,
            date = it.string("date") ?: return@let null,
            fromAccountKey = it.string("fromAccountKey") ?: return@let null,
            toAccountKey = it.string("toAccountKey") ?: return@let null,
            sats = it.long("sats") ?: return@let null, feeSats = it.long("feeSats") ?: return@let null,
            note = it.string("note"), updatedAtMs = it.long("updatedAtMs") ?: 0L,
        )
    }

    fun encodeBalance(value: BtcBalance?): String? = value?.let {
        encode(
            obj(
                "owner" to JsonPrimitive(it.owner.key), "asOf" to JsonPrimitive(it.asOf),
                "totalSats" to JsonPrimitive(it.totalSats), "fiatCents" to JsonPrimitive(it.fiatCents),
                "exchangeSats" to JsonPrimitive(it.exchangeSats), "selfCustodySats" to JsonPrimitive(it.selfCustodySats),
                "balanceConfidence" to it.balanceConfidence.asJson(), "updatedAtMs" to it.updatedAtMs.asJson(),
                "fiatValuation" to encodeValuation(it.fiatValuation),
                "accounts" to JsonArray(it.accounts.map { account -> encodeAccount(account) }),
            ),
        )
    }

    fun decodeBalance(payload: String?): BtcBalance? = payload?.let {
        parse(it)?.let { obj ->
            BtcBalance(
                owner = obj.member("owner") ?: return@let null,
                asOf = obj.string("asOf") ?: return@let null,
                accounts = obj.array("accounts")?.mapNotNull { account -> decodeAccount(account) }
                    ?: return@let null,
                totalSats = obj.long("totalSats") ?: return@let null,
                fiatCents = obj.long("fiatCents") ?: return@let null,
                exchangeSats = obj.long("exchangeSats") ?: return@let null,
                selfCustodySats = obj.long("selfCustodySats") ?: return@let null,
                fiatValuation = decodeValuation(obj["fiatValuation"]),
                balanceConfidence = obj.string("balanceConfidence"),
                updatedAtMs = obj.long("updatedAtMs"),
            )
        }
    }

    private fun encodeAccount(value: BtcAccount): JsonObject = obj(
        "key" to JsonPrimitive(value.key), "label" to JsonPrimitive(value.label),
        "custody" to JsonPrimitive(value.custody.key), "sats" to JsonPrimitive(value.sats),
        "fiatCents" to JsonPrimitive(value.fiatCents), "fiatValuation" to encodeValuation(value.fiatValuation),
        "owner" to JsonPrimitive(value.owner.key),
    )

    private fun decodeAccount(value: JsonElement): BtcAccount? {
        val obj = value as? JsonObject ?: return null
        return BtcAccount(
            key = obj.string("key") ?: return null, label = obj.string("label") ?: return null,
            custody = Custody.entries.firstOrNull { it.key == obj.string("custody") } ?: return null,
            sats = obj.long("sats") ?: return null, fiatCents = obj.long("fiatCents") ?: return null,
            owner = obj.member("owner") ?: return null, fiatValuation = decodeValuation(obj["fiatValuation"]),
        )
    }

    private fun encodeValuation(value: FiatValuation?): JsonElement = value?.let {
        obj(
            "cents" to JsonPrimitive(it.cents), "priceCents" to it.priceCents.asJson(),
            "quotedAt" to it.quotedAt.asJson(), "source" to it.source.asJson(), "confidence" to it.confidence.asJson(),
        )
    }.asJson()

    private fun decodeValuation(value: JsonElement?): FiatValuation? {
        val obj = value as? JsonObject ?: return null
        return FiatValuation(
            cents = obj.long("cents") ?: return null, priceCents = obj.long("priceCents"),
            quotedAt = obj.string("quotedAt"), source = obj.string("source"), confidence = obj.string("confidence"),
        )
    }

    private fun encode(value: JsonObject): String = json.encodeToString(JsonElement.serializer(), value)
    private fun parse(value: String): JsonObject? = runCatching {
        json.parseToJsonElement(value) as? JsonObject
    }.getOrNull()
    private fun obj(vararg values: Pair<String, JsonElement>): JsonObject = JsonObject(linkedMapOf(*values))
    private fun String?.asJson(): JsonElement = this?.let(::JsonPrimitive) ?: JsonNull
    private fun Long?.asJson(): JsonElement = this?.let(::JsonPrimitive) ?: JsonNull
    private fun JsonElement?.asJson(): JsonElement = this ?: JsonNull
    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
    private fun JsonObject.array(key: String): JsonArray? = this[key] as? JsonArray
    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
    private fun JsonObject.member(key: String): FamilyMember? = FamilyMember.fromKeyOrNull(string(key))
}
