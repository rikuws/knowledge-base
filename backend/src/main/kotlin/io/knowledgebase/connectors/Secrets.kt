package io.knowledgebase.connectors

import java.util.Base64
import java.net.URI
import kotlinx.serialization.Serializable

/** A name or vault locator, never the secret value itself. */
@Serializable
@JvmInline
value class SecretReference(val name: String) {
    init {
        require(name.length <= 128) { "Environment secret references must not exceed 128 characters" }
        require(name.matches(Regex("[A-Z][A-Z0-9_]*"))) {
            "Environment secret references must be uppercase variable names"
        }
    }
}

fun interface SecretProvider {
    suspend fun resolve(reference: SecretReference): String?
}

class EnvironmentSecretProvider(
    private val environment: (String) -> String? = System::getenv,
) : SecretProvider {
    override suspend fun resolve(reference: SecretReference): String? =
        environment(reference.name)?.takeIf(String::isNotBlank)
}

fun interface HttpAuthorizationProvider {
    suspend fun authorizationHeader(): String
}

class BearerSecretAuthorization(
    private val secretProvider: SecretProvider,
    private val token: SecretReference,
) : HttpAuthorizationProvider {
    override suspend fun authorizationHeader(): String =
        "Bearer ${secretProvider.required(token)}"
}

class BasicSecretAuthorization(
    private val secretProvider: SecretProvider,
    private val username: SecretReference,
    private val password: SecretReference,
) : HttpAuthorizationProvider {
    override suspend fun authorizationHeader(): String {
        val credentials = "${secretProvider.required(username)}:${secretProvider.required(password)}"
        return "Basic ${Base64.getEncoder().encodeToString(credentials.toByteArray(Charsets.UTF_8))}"
    }
}

private suspend fun SecretProvider.required(reference: SecretReference): String =
    resolve(reference) ?: throw ConnectorException("Required connector secret is unavailable: ${reference.name}")

/**
 * Validates connector endpoints without allowing a crafted hostname to mimic
 * the loopback exception. Plain HTTP is intentionally limited to 127.0.0.1
 * for local transport tests.
 */
fun requireSecureConnectorUrl(value: String, label: String): String {
    require(value.isNotBlank() && value.length <= 2_048) { "$label must be between 1 and 2048 characters" }
    val uri = runCatching { URI(value) }
        .getOrElse { throw IllegalArgumentException("$label must be a valid absolute URL", it) }
    require(uri.isAbsolute && !uri.host.isNullOrBlank()) { "$label must be a valid absolute URL" }
    require(uri.userInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
        "$label must not contain credentials, a query, or a fragment"
    }
    val secure = uri.scheme.equals("https", ignoreCase = true)
    val loopbackTest = uri.scheme.equals("http", ignoreCase = true) && uri.host == "127.0.0.1"
    require(secure || loopbackTest) { "$label must use HTTPS (loopback HTTP is allowed for tests)" }
    return value.trimEnd('/')
}
