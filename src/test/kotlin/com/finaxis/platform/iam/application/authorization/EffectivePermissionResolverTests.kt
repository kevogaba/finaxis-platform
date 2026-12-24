package com.finaxis.platform.iam.application.authorization

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.iam.application.port.outbound.PermissionEffectAssignment
import com.finaxis.platform.iam.application.port.outbound.PermissionResolutionQueries
import com.finaxis.platform.iam.application.port.outbound.PermissionScope
import com.finaxis.platform.iam.domain.MembershipStatus
import com.finaxis.platform.iam.domain.PermissionEffect
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.springframework.cache.Cache
import org.springframework.cache.CacheManager
import org.springframework.cache.concurrent.ConcurrentMapCacheManager
import org.springframework.cache.support.NoOpCacheManager
import org.springframework.data.redis.RedisConnectionFailureException
import org.springframework.transaction.support.TransactionSynchronization.STATUS_COMMITTED
import org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class EffectivePermissionResolverTests {
    private val membershipId = uuidV7()

    @Test
    fun `user with one organisation gets role and direct allow permissions`() {
        val queries =
            FakePermissionQueries(
                membershipStatuses = mapOf(membershipId to MembershipStatus.ACTIVE),
                rolePermissions =
                    mapOf(
                        membershipId to setOf("logistics.shipment.approve"),
                    ),
                directPermissions =
                    mapOf(
                        membershipId to
                            listOf(
                                PermissionEffectAssignment(
                                    "iam.user.invite",
                                    PermissionEffect.ALLOW,
                                ),
                            ),
                    ),
            )
        val resolver = resolver(queries)

        assertEquals(
            BuiltInPermissions.CODES + setOf("logistics.shipment.approve", "iam.user.invite"),
            resolver.effectivePermissions(membershipId),
        )
    }

    @Test
    fun `same user with two organisations receives different active organisation permissions`() {
        val secondMembershipId = uuidV7()
        val resolver =
            resolver(
                FakePermissionQueries(
                    membershipStatuses =
                        mapOf(
                            membershipId to MembershipStatus.ACTIVE,
                            secondMembershipId to MembershipStatus.ACTIVE,
                        ),
                    rolePermissions =
                        mapOf(
                            membershipId to setOf("logistics.shipment.approve"),
                            secondMembershipId to setOf("accounting.journal.post"),
                        ),
                ),
            )

        assertEquals(
            BuiltInPermissions.CODES + setOf("logistics.shipment.approve"),
            resolver.effectivePermissions(membershipId),
        )
        assertEquals(
            BuiltInPermissions.CODES + setOf("accounting.journal.post"),
            resolver.effectivePermissions(secondMembershipId),
        )
    }

    @Test
    fun `permissions are read from the database while the cache does not answer`() {
        val cache = mock<Cache>()
        whenever(cache.get(any<Any>())).doThrow(RedisConnectionFailureException("down"))
        val cacheManager = mock<CacheManager>()
        whenever(cacheManager.getCache(any())).thenReturn(cache)
        val queries =
            FakePermissionQueries(
                membershipStatuses = mapOf(membershipId to MembershipStatus.ACTIVE),
                rolePermissions = mapOf(membershipId to setOf("accounting.journal.post")),
            )

        assertEquals(
            BuiltInPermissions.CODES + setOf("accounting.journal.post"),
            EffectivePermissionResolver(queries, cacheManager).effectivePermissions(membershipId),
        )
    }

    @Test
    fun `direct deny overrides role allow`() {
        val resolver =
            resolver(
                FakePermissionQueries(
                    membershipStatuses = mapOf(membershipId to MembershipStatus.ACTIVE),
                    rolePermissions = mapOf(membershipId to setOf("logistics.shipment.approve")),
                    directPermissions =
                        mapOf(
                            membershipId to
                                listOf(
                                    PermissionEffectAssignment(
                                        "logistics.shipment.approve",
                                        PermissionEffect.DENY,
                                    ),
                                ),
                        ),
                ),
            )

        assertEquals(BuiltInPermissions.CODES, resolver.effectivePermissions(membershipId))
    }

    @Test
    fun `an active membership with no grant holds the built-in codes`() {
        val resolver =
            resolver(
                FakePermissionQueries(
                    membershipStatuses = mapOf(membershipId to MembershipStatus.ACTIVE),
                ),
            )

        assertEquals(
            setOf("auth.select_organisation", "auth.select_branch", "iam.profile.read"),
            resolver.effectivePermissions(membershipId),
        )
    }

    @Test
    fun `a direct deny does not remove a built-in code`() {
        val resolver =
            resolver(
                FakePermissionQueries(
                    membershipStatuses = mapOf(membershipId to MembershipStatus.ACTIVE),
                    directPermissions =
                        mapOf(
                            membershipId to
                                BuiltInPermissions.CODES.map {
                                    PermissionEffectAssignment(it, PermissionEffect.DENY)
                                },
                        ),
                ),
            )

        assertEquals(BuiltInPermissions.CODES, resolver.effectivePermissions(membershipId))
    }

    @Test
    fun `a membership that is not active holds nothing`() {
        for (status in MembershipStatus.entries - MembershipStatus.ACTIVE) {
            val resolver =
                resolver(
                    FakePermissionQueries(
                        membershipStatuses = mapOf(membershipId to status),
                        rolePermissions =
                            mapOf(membershipId to setOf("logistics.shipment.approve")),
                        directPermissions =
                            mapOf(
                                membershipId to
                                    listOf(
                                        PermissionEffectAssignment(
                                            "iam.user.invite",
                                            PermissionEffect.ALLOW,
                                        ),
                                    ),
                            ),
                    ),
                )

            assertEquals(emptySet(), resolver.effectivePermissions(membershipId), "$status")
        }
    }

    @Test
    fun `permission cache invalidation reloads changed role and direct permissions`() {
        val approvalPermission = setOf("logistics.shipment.approve")
        val queries =
            FakePermissionQueries(
                membershipStatuses = mapOf(membershipId to MembershipStatus.ACTIVE),
                rolePermissions = mapOf(membershipId to approvalPermission),
            )
        val cacheManager = ConcurrentMapCacheManager(EffectivePermissionResolver.CACHE_NAME)
        val resolver = EffectivePermissionResolver(queries, cacheManager)
        val invalidator = PermissionCacheInvalidator(cacheManager)

        assertEquals(
            BuiltInPermissions.CODES + setOf("logistics.shipment.approve"),
            resolver.effectivePermissions(membershipId),
        )
        assertEquals(
            BuiltInPermissions.CODES + setOf("logistics.shipment.approve"),
            resolver.effectivePermissions(membershipId),
        )

        queries.rolePermissions = mapOf(membershipId to setOf("accounting.journal.post"))
        queries.directPermissions =
            mapOf(
                membershipId to
                    listOf(PermissionEffectAssignment("iam.user.invite", PermissionEffect.ALLOW)),
            )
        invalidator.evictMembership(membershipId)

        assertEquals(
            BuiltInPermissions.CODES + setOf("accounting.journal.post", "iam.user.invite"),
            resolver.effectivePermissions(membershipId),
        )

        queries.rolePermissions = mapOf(membershipId to setOf("iam.user.invite"))
        invalidator.clearAll()

        assertEquals(
            BuiltInPermissions.CODES + "iam.user.invite",
            resolver.effectivePermissions(membershipId),
        )
    }

    @Test
    fun `permission cache invalidator tolerates missing cache`() {
        val invalidator = PermissionCacheInvalidator(NoOpCacheManager())

        invalidator.evictMembership(uuidV7())
        invalidator.clearAll()
    }

    @Test
    fun `an eviction reaches every branch another instance cached`() {
        val branchId = uuidV7()
        val queries = activeWith("branch.approve")
        val shared = ConcurrentMapCacheManager(EffectivePermissionResolver.CACHE_NAME)
        val otherInstance = EffectivePermissionResolver(queries, shared)
        listOf(null, branchId).forEach { otherInstance.effectivePermissions(membershipId, it) }

        queries.rolePermissions = emptyMap()
        PermissionCacheInvalidator(shared).evictMembership(membershipId)

        listOf(null, branchId).forEach {
            assertEquals(
                BuiltInPermissions.CODES,
                otherInstance.effectivePermissions(membershipId, it),
            )
        }
    }

    @Test
    fun `a resolve in flight during an eviction cannot bring the old permissions back`() {
        val queries = activeWith("branch.approve")
        val shared = ConcurrentMapCacheManager(EffectivePermissionResolver.CACHE_NAME)
        val resolver = EffectivePermissionResolver(queries, shared)
        // Runs after the grants are read and before they are cached.
        queries.afterRead = {
            queries.afterRead = {}
            queries.rolePermissions = emptyMap()
            PermissionCacheInvalidator(shared).evictMembership(membershipId)
        }

        resolver.effectivePermissions(membershipId)

        assertEquals(BuiltInPermissions.CODES, resolver.effectivePermissions(membershipId))
    }

    @Test
    fun `an eviction inside a transaction waits for it to complete`() {
        val queries = activeWith("branch.approve")
        val shared = ConcurrentMapCacheManager(EffectivePermissionResolver.CACHE_NAME)
        val resolver = EffectivePermissionResolver(queries, shared)
        val cache = checkNotNull(shared.getCache(EffectivePermissionResolver.CACHE_NAME))
        for (status in listOf(STATUS_COMMITTED, STATUS_ROLLED_BACK)) {
            resolver.effectivePermissions(membershipId)
            TransactionSynchronizationManager.initSynchronization()
            try {
                PermissionCacheInvalidator(shared).evictMembershipAfterCompletion(membershipId)
                assertNotNull(cache.get(membershipId.toString()), "evicted before completion")
                TransactionSynchronizationManager
                    .getSynchronizations()
                    .forEach { it.afterCompletion(status) }
            } finally {
                TransactionSynchronizationManager.clearSynchronization()
            }
            assertNull(cache.get(membershipId.toString()), "still cached after status $status")
        }
    }

    @Test
    fun `an unreachable cache does not fail a change that has committed`() {
        val cache = mock<Cache>()
        whenever(cache.evictIfPresent(any())).doThrow(RedisConnectionFailureException("down"))
        val manager = mock<CacheManager>()
        whenever(manager.getCache(EffectivePermissionResolver.CACHE_NAME)).thenReturn(cache)

        PermissionCacheInvalidator(manager).evictMembershipAfterCompletion(membershipId)

        verify(cache).evictIfPresent(membershipId.toString())
    }

    private fun activeWith(code: String) =
        FakePermissionQueries(
            membershipStatuses = mapOf(membershipId to MembershipStatus.ACTIVE),
            rolePermissions = mapOf(membershipId to setOf(code)),
        )

    private fun resolver(queries: FakePermissionQueries): EffectivePermissionResolver =
        EffectivePermissionResolver(
            queries,
            ConcurrentMapCacheManager(EffectivePermissionResolver.CACHE_NAME),
        )
}

private class FakePermissionQueries(
    var membershipStatuses: Map<UUID, MembershipStatus> = emptyMap(),
    var rolePermissions: Map<UUID, Set<String>> = emptyMap(),
    var directPermissions: Map<UUID, List<PermissionEffectAssignment>> = emptyMap(),
) : PermissionResolutionQueries {
    var afterRead: () -> Unit = {}

    override fun membershipStatus(membershipId: UUID): MembershipStatus? =
        membershipStatuses[membershipId]

    override fun rolePermissionCodes(
        membershipId: UUID,
        branchId: UUID?,
    ): Set<String> = rolePermissions[membershipId].orEmpty().also { afterRead() }

    override fun directPermissionEffects(membershipId: UUID): List<PermissionEffectAssignment> =
        directPermissions[membershipId].orEmpty()

    override fun branchIdsGranting(
        membershipId: UUID,
        permissionCode: String,
    ): Set<UUID> = emptySet()

    override fun grantsByScope(membershipId: UUID): List<PermissionScope> = emptyList()

    /** Unused here: the resolver under test is the cached one, which never takes a lock. */
    override fun lockedBreakGlassGrant(
        membershipId: UUID,
        permissionCode: String,
    ) = error("the cached resolver must never reach the locking break-glass read")
}
