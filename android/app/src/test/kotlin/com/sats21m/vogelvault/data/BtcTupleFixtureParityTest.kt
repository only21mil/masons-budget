package com.sats21m.vogelvault.data

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class BtcTupleFixtureParityTest {
    @Test
    fun `every shared BTC tuple case matches Android`() {
        val fixture = findFixture("btc-tuple-cases.json")
        val cases = Json.parseToJsonElement(fixture.readText()) as JsonArray
        cases.forEach { element ->
            val row = element.jsonObject
            val kind = row.getValue("kind").jsonPrimitive.content
            val expected = row.getValue("expect").jsonPrimitive.boolean
            val result = btcTupleConsistent(
                sats = row.getValue("sats").jsonPrimitive.content.toLong(),
                priceCents = row.getValue("priceCents").jsonPrimitive.content.toLong(),
                usdCents = row.getValue("usdCents").jsonPrimitive.content.toLong(),
                toleranceBps = row.getValue("bps").jsonPrimitive.content.toLong(),
            )
            assertEquals(expected, result, "$kind ${row.getValue("id").jsonPrimitive.content}")
        }
    }

    private fun findFixture(name: String): File {
        var directory = File(requireNotNull(System.getProperty("user.dir"))).absoluteFile
        while (true) {
            val candidate = File(directory, "shared/domain/fixtures/$name")
            if (candidate.isFile) return candidate
            directory = directory.parentFile ?: error("fixture not found: $name")
        }
    }
}
