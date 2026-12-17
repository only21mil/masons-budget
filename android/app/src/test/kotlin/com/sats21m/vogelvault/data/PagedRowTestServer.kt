package com.sats21m.vogelvault.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** One cursor-paged request as the Android client sent it. */
internal data class PageRequest(
    val path: String,
    val viewer: String,
    val owner: String,
    val done: Boolean?,
    val cursor: String?,
    val pageSize: Int,
)

/** One synthetic page reply. */
internal data class PageReply(
    val rows: List<JsonObject>,
    val nextCursor: String?,
    val isDone: Boolean,
    val domainRevision: Double,
)

/**
 * Minimal synthetic Convex HTTP endpoint for the revision-fenced read path.
 *
 * It answers the owner-revision probe, every `*Page` query (through
 * [respondPage]), and the two unpaged documents the loader reads, so tests can
 * drive the real [ConvexRowQueryRepository] and [RowReadModelLoader].
 */
internal class PagedRowTestServer(
    private val ownerRevision: suspend (viewer: String) -> Double = { 1.0 },
    private val respondPage: (PageRequest) -> PageReply = { PageReply(emptyList(), null, true, 1.0) },
) : HttpPoster {
    private val lock = Any()
    private val requests = mutableListOf<PageRequest>()
    private var probes = 0

    val pageRequests: List<PageRequest> get() = synchronized(lock) { requests.toList() }
    val ownerRevisionProbes: Int get() = synchronized(lock) { probes }

    override suspend fun postJson(url: String, body: String): HttpTextResponse {
        val request = Json.parseToJsonElement(body).jsonObject
        val path = request.getValue("path").jsonPrimitive.content
        val args = request.getValue("args").jsonObject
        val viewer = args["viewer"]?.jsonPrimitive?.contentOrNull ?: "victor"
        return when {
            path == "tables:getOwnerRevisions" -> {
                synchronized(lock) { probes += 1 }
                val revision = ownerRevision(viewer)
                val owners = listOf("victor", "rachel", "mason", "maddox").joinToString(",") {
                    """{"owner":"$it","revision":$revision,"domains":{},"updatedAtMs":1}"""
                }
                success("""{"contractVersion":1,"viewer":"$viewer","owners":[$owners]}""")
            }
            path.endsWith("Page") -> {
                val page = PageRequest(
                    path = path,
                    viewer = viewer,
                    owner = args.getValue("owner").jsonPrimitive.content,
                    done = (args["done"] as? JsonPrimitive)?.booleanOrNull,
                    cursor = (args["cursor"] as? JsonPrimitive)?.contentOrNull,
                    pageSize = args.getValue("pageSize").jsonPrimitive.int,
                )
                synchronized(lock) { requests += page }
                val reply = respondPage(page)
                success(
                    JsonObject(
                        mapOf(
                            "contractVersion" to JsonPrimitive(1),
                            "owner" to JsonPrimitive(page.owner),
                            "rows" to JsonArray(reply.rows),
                            "nextCursor" to (reply.nextCursor?.let(::JsonPrimitive) ?: JsonNull),
                            "isDone" to JsonPrimitive(reply.isDone),
                            "domainRevision" to JsonPrimitive(reply.domainRevision),
                        ),
                    ).toString(),
                )
            }
            path == "tables:getBudgetDocument" -> success("""{"document":null,"complete":true}""")
            path == "tables:listBtcBalanceDocuments" -> success("""{"rows":[],"complete":true}""")
            else -> HttpTextResponse(404, "")
        }
    }

    private fun success(value: String): HttpTextResponse =
        HttpTextResponse(200, """{"status":"success","value":$value}""")

    companion object {
        /** Offset-cursor paging over one complete row list at a fixed revision. */
        fun offsetPage(rows: List<JsonObject>, request: PageRequest, revision: Double): PageReply {
            val start = request.cursor?.toInt() ?: 0
            val end = minOf(start + request.pageSize, rows.size)
            val done = end >= rows.size
            return PageReply(rows.subList(start, end), end.toString().takeUnless { done }, done, revision)
        }

        /** The convex_encoded_json tagged form of an int64. */
        fun convexInt64(value: Long): JsonObject {
            val bytes = ByteArray(Long.SIZE_BYTES)
            for (index in bytes.indices) {
                bytes[index] = ((value ushr (index * 8)) and 0xff).toByte()
            }
            return JsonObject(
                mapOf("\$integer" to JsonPrimitive(java.util.Base64.getEncoder().encodeToString(bytes))),
            )
        }

        fun repository(server: PagedRowTestServer): RowQueryRepository =
            RowQueryRepositories.convex(
                configSource = MutableConvexConfigSource(
                    ConvexConfig(HOUSEHOLD_DEPLOYMENT_URL, testToken(), remoteReadEnabled = true),
                ),
                http = server,
            )
    }
}
