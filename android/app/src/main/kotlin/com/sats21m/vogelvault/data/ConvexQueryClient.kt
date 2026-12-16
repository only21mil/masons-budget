package com.sats21m.vogelvault.data

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** One decoded Convex value plus the untouched response for the legacy blob path. */
internal class ConvexValue(val parsed: JsonElement, val rawResponseJson: String) {
    /** Redacted: the raw JSON is the family's financial data and must never be logged. */
    override fun toString(): String = "ConvexValue(bytes=${rawResponseJson.length})"
}

/**
 * Calls Convex's HTTP query API.
 *
 * The kill switch and required read token are checked before a socket opens. A
 * request path and its arguments come from [ConvexQuery], so transport call sites
 * cannot invent an untyped query. Responses are parsed as kotlinx.serialization
 * [JsonElement] trees; response-side org.json coercions never touch row data.
 */
internal class ConvexQueryClient(
    private val configSource: ConvexConfigSource,
    private val http: HttpPoster = UrlConnectionHttpPoster(),
) {

    suspend fun query(query: ConvexQuery): ConvexResult<ConvexValue> {
        val config = configSource.current()

        when (config.readiness) {
            ReadReadiness.DISABLED -> return ConvexResult.Disabled
            ReadReadiness.NO_DEPLOYMENT_URL,
            ReadReadiness.INSECURE_DEPLOYMENT_URL,
            -> return ConvexResult.NotConfigured
            ReadReadiness.NO_READ_CREDENTIAL,
            -> return ConvexResult.Unauthorized
            ReadReadiness.READY -> Unit
        }

        val endpoint = config.queryEndpoint() ?: return ConvexResult.NotConfigured
        val body = requestBody(query, config) ?: return ConvexResult.Unauthorized

        val response = try {
            http.postJson(endpoint, body)
        } catch (_: UnknownHostException) {
            return ConvexResult.Failed(ConvexFailure.OffTailnet)
        } catch (_: ConnectException) {
            return ConvexResult.Failed(ConvexFailure.OffTailnet)
        } catch (_: SocketTimeoutException) {
            return ConvexResult.Failed(ConvexFailure.OffTailnet)
        } catch (_: NoRouteToHostException) {
            return ConvexResult.Failed(ConvexFailure.OffTailnet)
        } catch (_: IOException) {
            return ConvexResult.Failed(ConvexFailure.Transport)
        } catch (_: SecurityException) {
            return ConvexResult.Failed(ConvexFailure.Transport)
        }

        return parse(response)
    }

    internal fun requestBody(query: ConvexQuery, config: ConvexConfig): String? {
        val credential = config.deviceCredential
        val args = when {
            config.usesDeviceRead && credential != null -> JsonObject(
                query.arguments() + mapOf(
                    "deviceId" to JsonPrimitive(credential.deviceId),
                    "deviceToken" to JsonPrimitive(credential.deviceToken),
                ),
            )
            config.readTokenOrNull() != null ->
                JsonObject(query.arguments() + ("token" to JsonPrimitive(config.readTokenOrNull())))
            else -> return null
        }
        val request = JsonObject(
            linkedMapOf(
                "path" to JsonPrimitive(query.path),
                "args" to args,
                "format" to JsonPrimitive(CONVEX_RESPONSE_FORMAT),
            ),
        )
        return JSON.encodeToString(JsonElement.serializer(), request)
    }

    private fun parse(response: HttpTextResponse): ConvexResult<ConvexValue> {
        if (response.code == HTTP_UNAUTHORIZED) {
            return ConvexResult.Failed(ConvexFailure.Http(HTTP_UNAUTHORIZED))
        }
        if (response.code != HTTP_OK) {
            return ConvexResult.Failed(ConvexFailure.Http(response.code))
        }

        val envelope = try {
            JSON.parseToJsonElement(response.body) as? JsonObject
        } catch (error: SerializationException) {
            null
        } ?: return ConvexResult.Failed(ConvexFailure.MalformedResponse)

        return when (envelope.string("status")) {
            "success" -> {
                val value = envelope["value"]
                if (value == null || value is JsonNull) {
                    ConvexResult.Missing
                } else {
                    ConvexResult.Ok(ConvexValue(parsed = value, rawResponseJson = response.body))
                }
            }

            "error" -> {
                // Production redacts errorMessage but preserves ConvexError data in
                // errorData. When both exist, errorData is authoritative.
                val errorData = envelope["errorData"]
                classifyErrorEnvelope(errorData, envelope["errorMessage"].stringOrNull())
            }

            else -> ConvexResult.Failed(ConvexFailure.InvalidResponse)
        }
    }

    private fun classifyErrorEnvelope(
        errorData: JsonElement?,
        errorMessage: String?,
    ): ConvexResult<Nothing> {
        val data = when (errorData) {
            is JsonObject -> errorData
            is JsonPrimitive -> errorData.contentOrNull?.let {
                runCatching { JSON.parseToJsonElement(it) as? JsonObject }.getOrNull()
            }
            else -> null
        }
        val code = data?.get("code").stringOrNull()?.uppercase()
        val message = data?.get("message").stringOrNull()
        return when (code) {
            "CONFIG_MISSING" -> ConvexResult.Failed(ConvexFailure.DeploymentMisconfigured)
            "DEVICE_UNAUTHORIZED" -> ConvexResult.Unauthorized
            "PROFILE_BINDING_REQUIRED" -> ConvexResult.Failed(ConvexFailure.ProfileBindingRequired)
            "VIEWER_NOT_ALLOWED" -> ConvexResult.Failed(ConvexFailure.ViewerNotAllowed)
            "READ_FORBIDDEN" -> ConvexResult.Failed(ConvexFailure.Forbidden)
            "READ_TOKEN_INVALID" -> if (message?.contains("is not configured", ignoreCase = true) == true) {
                ConvexResult.Failed(ConvexFailure.DeploymentMisconfigured)
            } else {
                ConvexResult.Failed(ConvexFailure.ReadTokenInvalid)
            }
            "PAGE_SIZE_INVALID", "CURSOR_INVALID", "VALIDATION_FAILED" ->
                ConvexResult.Failed(ConvexFailure.ServerRejected(code = code))
            else -> if (data == null) {
                classifyConvexError(
                    when {
                        errorData is JsonPrimitive && errorData.isString -> errorData.contentOrNull
                        errorData == null || errorData is JsonNull -> errorMessage
                        else -> null
                    },
                )
            } else {
                ConvexResult.Failed(ConvexFailure.ServerRejected(code = code))
            }
        }
    }

    private fun JsonObject.string(key: String): String? = get(key).stringOrNull()

    private fun JsonElement?.stringOrNull(): String? =
        (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_UNAUTHORIZED = 401
        const val CONVEX_RESPONSE_FORMAT = "convex_encoded_json"
        val JSON = Json {
            isLenient = false
            allowSpecialFloatingPointValues = false
        }
    }
}

/**
 * Classifies a Convex `status: "error"` envelope.
 *
 * Extracted and directly tested because ConvexResult.Unauthorized now DESTROYS
 * the stored credential — that is what stops a rejected token surviving every
 * restart. Precision is therefore load-bearing, and the deployment throws an
 * "Unauthorized: ..." ConvexError for TWO unrelated conditions:
 *
 *  - "Unauthorized: invalid read token" — the client's credential is wrong.
 *  - "Unauthorized: CONVEX_READ_TOKEN is not configured (fail-closed)." — the
 *    DEPLOYMENT is misconfigured. That is a server fault every device sees at
 *    once, so clearing credentials would wipe a perfectly good token
 *    fleet-wide the moment the backend broke: a far worse failure than the one
 *    the self-heal exists to fix.
 */
internal fun <T> classifyConvexError(message: String?): ConvexResult<T> {
    if (message?.contains("is not configured", ignoreCase = true) == true) {
        return ConvexResult.Failed(ConvexFailure.DeploymentMisconfigured)
    }
    if (message?.contains("Unauthorized: invalid read token", ignoreCase = true) == true) {
        return ConvexResult.Unauthorized
    }
    return ConvexResult.Failed(ConvexFailure.ServerRejected())
}
