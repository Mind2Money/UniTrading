package com.unitrading.app

import io.ktor.client.engine.HttpClientEngineBase
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.callContext
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.*
import io.ktor.util.date.GMTDate
import io.ktor.utils.io.ByteReadChannel

internal data class HyperpropTestResponse(val body: String, val status: HttpStatusCode, val headers: Headers)
internal fun respond(body: String, status: HttpStatusCode, headers: Headers = Headers.Empty) = HyperpropTestResponse(body, status, headers)

/** A closed, in-memory HTTP engine: tests cannot reach a real trading account. */
@OptIn(io.ktor.utils.io.InternalAPI::class)
internal class HyperpropTestEngine(private val handler: suspend (HttpRequestData) -> HyperpropTestResponse) : HttpClientEngineBase("hyperprop-test") {
    override val config = HttpClientEngineConfig()
    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val response = handler(data)
        return HttpResponseData(response.status, GMTDate(), response.headers, HttpProtocolVersion.HTTP_1_1,
            ByteReadChannel(response.body.encodeToByteArray()), callContext())
    }
}
