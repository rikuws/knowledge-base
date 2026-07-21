package io.knowledgebase.connectors

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json

data class ConnectorHttpClientConfig(
    val connectTimeoutMillis: Long = 10_000,
    val requestTimeoutMillis: Long = 30_000,
    val socketTimeoutMillis: Long = 30_000,
) {
    init {
        require(connectTimeoutMillis in 10..300_000) {
            "Connector HTTP connect timeout must be between 10 and 300000 milliseconds"
        }
        require(requestTimeoutMillis in 10..300_000) {
            "Connector HTTP request timeout must be between 10 and 300000 milliseconds"
        }
        require(socketTimeoutMillis in 10..300_000) {
            "Connector HTTP socket timeout must be between 10 and 300000 milliseconds"
        }
    }
}

object ConnectorHttpClient {
    fun create(config: ConnectorHttpClientConfig = ConnectorHttpClientConfig()): HttpClient = HttpClient(CIO) {
        expectSuccess = false
        // Connector URLs are independently host-allowlisted. Do not let an
        // upstream redirect move an authenticated request outside that host.
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = config.connectTimeoutMillis
            requestTimeoutMillis = config.requestTimeoutMillis
            socketTimeoutMillis = config.socketTimeoutMillis
        }
        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                explicitNulls = false
            })
        }
    }
}
