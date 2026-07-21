package io.knowledgebase.ai

import io.ktor.client.HttpClient
import io.ktor.client.request.headers
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.plugins.timeout
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod

class KtorAiHttpTransport(
    private val client: HttpClient,
) : AiHttpTransport {
    override suspend fun execute(request: AiHttpRequest): AiHttpResponse {
        val response = client.request(request.url) {
            method = HttpMethod.parse(request.method)
            headers {
                request.headers.forEach { (name, value) -> append(name, value) }
            }
            request.timeoutMillis?.let { timeoutMillis ->
                timeout {
                    requestTimeoutMillis = timeoutMillis
                    socketTimeoutMillis = timeoutMillis
                    connectTimeoutMillis = timeoutMillis.coerceAtMost(10_000)
                }
            }
            setBody(request.body)
        }
        return AiHttpResponse(
            status = response.status.value,
            body = response.bodyAsText(),
            headers = response.headers.entries().associate { it.key to it.value.joinToString(",") },
        )
    }
}
