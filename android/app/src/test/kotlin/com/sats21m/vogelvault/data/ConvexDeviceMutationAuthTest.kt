package com.sats21m.vogelvault.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking

class ConvexDeviceMutationAuthTest {
    private val credential = ConvexDeviceCredential("device", "t".repeat(43))
    private val config = MutableConvexConfigSource(
        ConvexConfig(
            deploymentUrl = "https://mutation-test.convex.cloud",
            deviceCredential = credential,
            remoteReadEnabled = true,
        ),
    )

    @Test
    fun `bare 401 is an http failure`() = runBlocking {
        assertEquals(ConvexResult.Failed(ConvexFailure.Http(401)), client(401, "").mutate(ConvexMutation.RevokeMobileDevice))
    }

    @Test
    fun `bare 403 is an http failure`() = runBlocking {
        assertEquals(ConvexResult.Failed(ConvexFailure.Http(403)), client(403, "").mutate(ConvexMutation.RevokeMobileDevice))
    }

    @Test
    fun `structured device unauthorized remains credential unauthorized`() = runBlocking {
        val body = """{"status":"error","errorData":{"code":"DEVICE_UNAUTHORIZED"}}"""
        assertEquals(ConvexResult.Unauthorized, client(200, body).mutate(ConvexMutation.RevokeMobileDevice))
    }

    private fun client(code: Int, responseBody: String) = ConvexDeviceMutationClient(
        configSource = config,
        credentialSource = ConvexDeviceCredentialSource { credential },
        http = object : HttpPoster {
            override suspend fun postJson(url: String, body: String): HttpTextResponse =
                HttpTextResponse(code, responseBody)
        },
    )
}
