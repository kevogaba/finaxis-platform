package com.finaxis.platform.iam.application.security

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.iam.FixedViewRequirements
import com.finaxis.platform.iam.application.authorization.BuiltInPermissions
import com.finaxis.platform.iam.application.authorization.EffectivePermissionResolver
import com.finaxis.platform.iam.application.port.outbound.PermissionEffectAssignment
import com.finaxis.platform.iam.application.port.outbound.PermissionResolutionQueries
import com.finaxis.platform.iam.application.port.outbound.PermissionScope
import com.finaxis.platform.iam.domain.MembershipStatus
import org.springframework.cache.concurrent.ConcurrentMapCacheManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class RequestPermissionCacheTests {
    private val membershipId = uuidV7()

    @Test
    fun `same membership and branch resolve once per request cache`() {
        val queries =
            CountingPermissionQueries(
                permissions = mapOf(PermissionKey(membershipId, null) to setOf("branch.create")),
            )
        val cache = requestCache(queries)

        assertEquals(withBuiltIn("branch.create"), cache.effectivePermissions(membershipId, null))
        assertEquals(withBuiltIn("branch.create"), cache.effectivePermissions(membershipId, null))

        assertEquals(1, queries.resolveCount(PermissionKey(membershipId, null)))
    }

    @Test
    fun `different branch keys resolve separately`() {
        val branchId = uuidV7()
        val queries =
            CountingPermissionQueries(
                permissions =
                    mapOf(
                        PermissionKey(membershipId, null) to setOf("organisation.read"),
                        PermissionKey(membershipId, branchId) to setOf("branch.create"),
                    ),
            )
        val cache = requestCache(queries)

        assertEquals(
            withBuiltIn("organisation.read"),
            cache.effectivePermissions(membershipId, null),
        )
        assertEquals(
            withBuiltIn("branch.create"),
            cache.effectivePermissions(membershipId, branchId),
        )
        assertEquals(
            withBuiltIn("branch.create"),
            cache.effectivePermissions(membershipId, branchId),
        )

        assertEquals(1, queries.resolveCount(PermissionKey(membershipId, null)))
        assertEquals(1, queries.resolveCount(PermissionKey(membershipId, branchId)))
    }

    private fun withBuiltIn(code: String): Set<String> = BuiltInPermissions.CODES + code

    private fun requestCache(queries: CountingPermissionQueries): RequestPermissionCache =
        RequestPermissionCache(
            EffectivePermissionResolver(
                queries,
                ConcurrentMapCacheManager(EffectivePermissionResolver.CACHE_NAME),
            ),
            FixedViewRequirements(),
        )
}

private data class PermissionKey(
    val membershipId: UUID,
    val branchId: UUID?,
)

private class CountingPermissionQueries(
    private val permissions: Map<PermissionKey, Set<String>>,
) : PermissionResolutionQueries {
    private val calls = mutableMapOf<PermissionKey, Int>()

    override fun membershipStatus(membershipId: UUID): MembershipStatus? = MembershipStatus.ACTIVE

    override fun rolePermissionCodes(
        membershipId: UUID,
        branchId: UUID?,
    ): Set<String> {
        val key = PermissionKey(membershipId, branchId)
        calls[key] = calls.getOrDefault(key, 0) + 1
        return permissions[key].orEmpty()
    }

    override fun directPermissionEffects(membershipId: UUID): List<PermissionEffectAssignment> =
        emptyList()

    override fun branchIdsGranting(
        membershipId: UUID,
        permissionCode: String,
    ): Set<UUID> = emptySet()

    override fun grantsByScope(membershipId: UUID): List<PermissionScope> = emptyList()

    override fun lockedBreakGlassGrant(
        membershipId: UUID,
        permissionCode: String,
    ) = false

    fun resolveCount(key: PermissionKey): Int = calls.getOrDefault(key, 0)
}
