package io.knowledgebase

import io.ktor.http.HttpHeaders
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.CallSetup
import io.ktor.server.request.path

/** Prevents permission-filtered responses from crossing identity boundaries in shared caches. */
internal val PermissionFilteredResponsePrivacy = createApplicationPlugin(
    name = "PermissionFilteredResponsePrivacy",
) {
    on(CallSetup) { call ->
        val path = call.request.path()
        if (path.isPermissionFilteredEndpoint()) {
            call.response.headers.append(HttpHeaders.CacheControl, "private, no-store", safeOnly = false)
            call.response.headers.append(
                HttpHeaders.Vary,
                IDENTITY_VARY_HEADERS.joinToString(", "),
                safeOnly = false,
            )
        }
    }
}

private fun String.isPermissionFilteredEndpoint(): Boolean =
    this == "/api" || startsWith("/api/") || this == "/mcp" || startsWith("/mcp/")

internal val IDENTITY_VARY_HEADERS = listOf(
    "X-Knowledge-Principal",
    "X-Knowledge-Service",
    "X-Knowledge-Groups",
    "X-Knowledge-Roles",
)
