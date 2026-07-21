package io.knowledgebase.connectors

/**
 * Read-only source adapter. One connector instance may expose multiple logical
 * sources, for example one source per Slack channel or Confluence space.
 */
interface SourceConnector {
    val connectorType: String

    suspend fun discoverSources(): List<SourceDescriptor>

    suspend fun ingest(
        source: SourceDescriptor,
        checkpoint: ConnectorCheckpoint = ConnectorCheckpoint(),
    ): ConnectorBatch
}

/**
 * Content-free categories that may be emitted in operational telemetry. They
 * intentionally describe only the failure class, never an upstream response,
 * endpoint, source identity, or credential reference.
 */
enum class ConnectorFailureStatusClass(val safeValue: String) {
    AUTHENTICATION("authentication"),
    AUTHORIZATION("authorization"),
    RATE_LIMIT("rate_limit"),
    REDIRECT("redirect"),
    CLIENT_ERROR("client_error"),
    SERVER_ERROR("server_error"),
    PROTOCOL_ERROR("protocol_error"),
    TIMEOUT("timeout"),
    TRANSPORT_ERROR("transport_error"),
    INVALID_RESPONSE("invalid_response"),
}

/** Allowlisted, low-cardinality failure codes safe for content-free logs. */
enum class ConnectorFailureCode(
    val safeValue: String,
    val statusClass: ConnectorFailureStatusClass,
) {
    HTTP_AUTHENTICATION("connector.http.authentication", ConnectorFailureStatusClass.AUTHENTICATION),
    HTTP_AUTHORIZATION("connector.http.authorization", ConnectorFailureStatusClass.AUTHORIZATION),
    HTTP_RATE_LIMIT("connector.http.rate_limit", ConnectorFailureStatusClass.RATE_LIMIT),
    HTTP_REDIRECT("connector.http.redirect", ConnectorFailureStatusClass.REDIRECT),
    HTTP_CLIENT_ERROR("connector.http.client_error", ConnectorFailureStatusClass.CLIENT_ERROR),
    HTTP_SERVER_ERROR("connector.http.server_error", ConnectorFailureStatusClass.SERVER_ERROR),
    HTTP_PROTOCOL_ERROR("connector.http.protocol_error", ConnectorFailureStatusClass.PROTOCOL_ERROR),
    TRANSPORT_TIMEOUT("connector.transport.timeout", ConnectorFailureStatusClass.TIMEOUT),
    TRANSPORT_UNAVAILABLE("connector.transport.unavailable", ConnectorFailureStatusClass.TRANSPORT_ERROR),
    RESPONSE_INVALID("connector.response.invalid", ConnectorFailureStatusClass.INVALID_RESPONSE),
}

class ConnectorException(
    message: String,
    cause: Throwable? = null,
    val failureCode: ConnectorFailureCode? = null,
) : RuntimeException(message, cause) {
    val failureStatusClass: ConnectorFailureStatusClass?
        get() = failureCode?.statusClass
}
