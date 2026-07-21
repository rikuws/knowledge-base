package io.knowledgebase.security

import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
enum class Permission {
    READ,
    MANAGE,
}

@Serializable
enum class AclEffect {
    ALLOW,
    DENY,
}

@Serializable
enum class PrincipalKind {
    USER,
    GROUP,
    ROLE,
    SERVICE,
    EVERYONE,
}

/**
 * A single permission rule. Denials always take precedence over allowances.
 * EVERYONE entries use `*` as their subject id.
 */
@Serializable
data class AclEntry(
    val effect: AclEffect,
    val principalKind: PrincipalKind,
    val principalId: String,
    val permission: Permission = Permission.READ,
) {
    init {
        require(principalId.isNotBlank()) { "ACL principal id must not be blank" }
        if (principalKind == PrincipalKind.EVERYONE) {
            require(principalId == EVERYONE_ID) { "EVERYONE ACL entries must use '$EVERYONE_ID'" }
        }
    }

    companion object {
        const val EVERYONE_ID: String = "*"
    }
}

/**
 * Access policy copied from the source system. `inheritFromSource` tells the
 * ingestion layer to additionally enforce the source policy for this object.
 */
@Serializable
data class AccessPolicy(
    val entries: List<AclEntry> = listOf(publicReadEntry()),
    val inheritFromSource: Boolean = true,
) {
    companion object {
        fun public(): AccessPolicy = AccessPolicy()

        fun restricted(
            users: Set<String> = emptySet(),
            groups: Set<String> = emptySet(),
            roles: Set<String> = emptySet(),
            services: Set<String> = emptySet(),
            inheritFromSource: Boolean = true,
        ): AccessPolicy = AccessPolicy(
            entries = buildList {
                users.sorted().forEach { add(AclEntry(AclEffect.ALLOW, PrincipalKind.USER, it)) }
                groups.sorted().forEach { add(AclEntry(AclEffect.ALLOW, PrincipalKind.GROUP, it)) }
                roles.sorted().forEach { add(AclEntry(AclEffect.ALLOW, PrincipalKind.ROLE, it)) }
                services.sorted().forEach { add(AclEntry(AclEffect.ALLOW, PrincipalKind.SERVICE, it)) }
            },
            inheritFromSource = inheritFromSource,
        )

        fun denyAll(inheritFromSource: Boolean = true): AccessPolicy = AccessPolicy(
            entries = listOf(AclEntry(AclEffect.DENY, PrincipalKind.EVERYONE, AclEntry.EVERYONE_ID)),
            inheritFromSource = inheritFromSource,
        )

        private fun publicReadEntry(): AclEntry =
            AclEntry(AclEffect.ALLOW, PrincipalKind.EVERYONE, AclEntry.EVERYONE_ID)
    }
}

/** Authenticated identity and its expanded memberships at request time. */
@Serializable
data class RequestPrincipal(
    val userId: String? = null,
    val groupIds: Set<String> = emptySet(),
    val roleIds: Set<String> = emptySet(),
    val serviceId: String? = null,
) {
    @Transient
    private var systemMaintenance: Boolean = false

    val isAnonymous: Boolean
        get() = userId == null && serviceId == null

    internal val hasSystemMaintenanceAccess: Boolean
        get() = systemMaintenance

    companion object {
        val Anonymous: RequestPrincipal = RequestPrincipal()

        internal fun systemMaintenance(component: String): RequestPrincipal {
            require(component.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*"))) {
                "System maintenance component must be lowercase kebab-case"
            }
            return RequestPrincipal(serviceId = "knowledge-maintenance:$component").also {
                it.systemMaintenance = true
            }
        }
    }
}

/**
 * Process-local capability for bounded repository maintenance. It is internal,
 * omitted from serialization, and cannot be derived from identity headers.
 */
internal fun systemMaintenancePrincipal(component: String): RequestPrincipal =
    RequestPrincipal.systemMaintenance(component)

/**
 * Opaque cache revision for the complete request-time authorization context.
 * The canonical input is length-prefixed so memberships cannot collide, and
 * only its SHA-256 digest is exposed to clients.
 */
fun RequestPrincipal.contextRevision(): String {
    val fields = buildList {
        add("kind" to when {
            userId != null && serviceId != null -> "user+service"
            userId != null -> "user"
            serviceId != null -> "service"
            else -> "anonymous"
        })
        userId?.let { add("user" to it) }
        serviceId?.let { add("service" to it) }
        groupIds.sorted().forEach { add("group" to it) }
        roleIds.sorted().forEach { add("role" to it) }
    }
    val canonical = buildString {
        fields.forEach { (name, value) ->
            append(name.length).append(':').append(name)
            append(value.length).append(':').append(value)
        }
    }
    return MessageDigest.getInstance("SHA-256")
        .digest(canonical.toByteArray(Charsets.UTF_8))
        .joinToString(separator = "") { byte -> "%02x".format(byte) }
}

fun interface AccessControl {
    fun isAllowed(
        principal: RequestPrincipal,
        policy: AccessPolicy,
        permission: Permission,
    ): Boolean
}

/**
 * Pure ACL evaluator suitable for use before any candidate reaches ranking.
 * Role names have no implicit power. Only a process-local maintenance
 * capability can bypass policies, and request/header principals cannot carry it.
 */
class DefaultAccessControl : AccessControl {
    override fun isAllowed(
        principal: RequestPrincipal,
        policy: AccessPolicy,
        permission: Permission,
    ): Boolean {
        if (principal.hasSystemMaintenanceAccess) return true

        val matching = policy.entries.filter { entry ->
            entry.permission == permission && entry.matches(principal)
        }
        if (matching.any { it.effect == AclEffect.DENY }) return false
        return matching.any { it.effect == AclEffect.ALLOW }
    }

    fun isExplicitlyDenied(
        principal: RequestPrincipal,
        policy: AccessPolicy,
        permission: Permission,
    ): Boolean = policy.entries.any { entry ->
        entry.permission == permission &&
            entry.effect == AclEffect.DENY &&
            entry.matches(principal)
    }

    /** All applicable policies must permit access; this prevents ACL widening. */
    fun isAllowed(
        principal: RequestPrincipal,
        policies: Iterable<AccessPolicy>,
        permission: Permission = Permission.READ,
    ): Boolean = policies.all { isAllowed(principal, it, permission) }

    private fun AclEntry.matches(principal: RequestPrincipal): Boolean = when (principalKind) {
        PrincipalKind.EVERYONE -> true
        PrincipalKind.USER -> principal.userId == principalId
        PrincipalKind.GROUP -> principalId in principal.groupIds
        PrincipalKind.ROLE -> principalId in principal.roleIds
        PrincipalKind.SERVICE -> principal.serviceId == principalId
    }
}
