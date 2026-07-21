package io.knowledgebase.security

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class AccessControlTest {
    private val accessControl = DefaultAccessControl()

    @Test
    fun `anonymous users can read public evidence`() {
        assertTrue(accessControl.isAllowed(RequestPrincipal.Anonymous, AccessPolicy.public(), Permission.READ))
    }

    @Test
    fun `group membership grants restricted access and explicit denial wins`() {
        val policy = AccessPolicy(
            entries = listOf(
                AclEntry(AclEffect.ALLOW, PrincipalKind.GROUP, "engineering"),
                AclEntry(AclEffect.DENY, PrincipalKind.USER, "suspended-user"),
            ),
        )

        assertTrue(
            accessControl.isAllowed(
                RequestPrincipal(userId = "alice", groupIds = setOf("engineering")),
                policy,
                Permission.READ,
            ),
        )
        assertFalse(
            accessControl.isAllowed(
                RequestPrincipal(userId = "suspended-user", groupIds = setOf("engineering")),
                policy,
                Permission.READ,
            ),
        )
    }

    @Test
    fun `all inherited policies must allow access`() {
        val principal = RequestPrincipal(userId = "alice", groupIds = setOf("engineering"))
        assertFalse(
            accessControl.isAllowed(
                principal,
                listOf(
                    AccessPolicy.restricted(groups = setOf("engineering")),
                    AccessPolicy.restricted(groups = setOf("leadership")),
                ),
            ),
        )
    }

    @Test
    fun `external administrator role honors denial and grants no implicit read`() {
        val administrator = RequestPrincipal(
            userId = "administrator",
            roleIds = setOf("knowledge-admin"),
        )
        val explicitlyDenied = AccessPolicy(
            entries = listOf(
                AclEntry(AclEffect.ALLOW, PrincipalKind.ROLE, "knowledge-admin"),
                AclEntry(AclEffect.DENY, PrincipalKind.USER, "administrator"),
            ),
        )

        assertFalse(accessControl.isAllowed(administrator, explicitlyDenied, Permission.READ))
        assertFalse(
            accessControl.isAllowed(
                administrator,
                AccessPolicy.restricted(users = setOf("evidence-owner")),
                Permission.READ,
            ),
        )
    }

    @Test
    fun `only process issued maintenance principal bypasses policies`() {
        val maintenance = systemMaintenancePrincipal("access-test")
        val serialized = Json.encodeToString(maintenance)
        val roundTripped = Json.decodeFromString<RequestPrincipal>(serialized)
        val spoofed = RequestPrincipal(
            serviceId = maintenance.serviceId,
            roleIds = setOf("knowledge-admin"),
        )

        assertTrue(accessControl.isAllowed(maintenance, AccessPolicy.denyAll(), Permission.READ))
        assertFalse(accessControl.isAllowed(maintenance.copy(), AccessPolicy.denyAll(), Permission.READ))
        assertFalse(accessControl.isAllowed(roundTripped, AccessPolicy.denyAll(), Permission.READ))
        assertFalse(accessControl.isAllowed(spoofed, AccessPolicy.denyAll(), Permission.READ))
    }
}
