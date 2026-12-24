package com.finaxis.platform.iam.application.authorization

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.iam.application.port.outbound.PermissionResolutionQueries
import com.finaxis.platform.iam.domain.MembershipStatus
import com.finaxis.platform.iam.domain.PermissionEffect
import org.slf4j.LoggerFactory
import org.springframework.cache.Cache
import org.springframework.cache.CacheManager
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

/**
 * Resolves effective membership permissions from role bundles and direct grants. An ACTIVE
 * membership always holds [BuiltInPermissions.CODES], which no direct `DENY` removes.
 *
 * The cache is shared by every instance, so an entry's key carries the membership's **generation**:
 * a random value kept in the same cache under the membership id. Removing the generation makes
 * every entry of the membership unreachable at once, whichever instance wrote it and whichever
 * branch it is for. The generation is read before the database is, so a resolve that read the
 * grants before a revocation and writes after the eviction writes under the old generation, where
 * nothing reads it.
 *
 * While the cache does not answer, every permission set is read from the database: slower, and
 * never less strict (ADR 0063, decision 15).
 */
@Service
class EffectivePermissionResolver(
    private val queries: PermissionResolutionQueries,
    private val cacheManager: CacheManager,
) {
    /**
     * Resolves and caches effective permission codes for a membership in [branchId]'s context.
     * Branch-scoped role grants only apply while that branch is selected, so the cache key must
     * include it to avoid serving another branch's permissions after a branch switch.
     */
    fun effectivePermissions(
        membershipId: UUID,
        branchId: UUID? = null,
    ): Set<String> {
        val cache = cacheManager.getCache(CACHE_NAME)
        val cacheKey =
            cache?.let {
                whileAvailable { cacheKey(membershipId, generation(it, membershipId), branchId) }
            }
        if (cache == null || cacheKey == null) return resolve(membershipId, branchId)
        val cached = whileAvailable { cache.get(cacheKey)?.get() }
        if (cached is Set<*> && cached.all { permission -> permission is String }) {
            return cached.filterIsInstance<String>().toSet()
        }

        val resolved = resolve(membershipId, branchId)
        whileAvailable { cache.put(cacheKey, resolved) }
        return resolved
    }

    /** The result of a cache call, or null when the cache does not answer. */
    private fun <T> whileAvailable(call: () -> T): T? =
        try {
            call()
        } catch (failure: DataAccessException) {
            logger.warn(
                "The permission cache is unavailable, reading the database: {}",
                failure.javaClass.simpleName,
            )
            null
        }

    /** The membership's current generation, started here when it has none. */
    private fun generation(
        cache: Cache,
        membershipId: UUID,
    ): String {
        val key = generationKey(membershipId)
        (cache.get(key)?.get() as? String)?.let { return it }
        val started = uuidV7().toString()
        return cache.putIfAbsent(key, started)?.get() as? String ?: started
    }

    private fun resolve(
        membershipId: UUID,
        branchId: UUID?,
    ): Set<String> {
        if (queries.membershipStatus(membershipId) != MembershipStatus.ACTIVE) {
            return emptySet()
        }

        val allowed = queries.rolePermissionCodes(membershipId, branchId).toMutableSet()
        val denied = mutableSetOf<String>()

        for (assignment in queries.directPermissionEffects(membershipId)) {
            when (assignment.effect) {
                PermissionEffect.ALLOW -> allowed += assignment.code
                PermissionEffect.DENY -> denied += assignment.code
            }
        }

        return allowed.minus(denied) + BuiltInPermissions.CODES
    }

    /**
     * Cache constants used by permission resolution and invalidation.
     */
    companion object {
        const val CACHE_NAME = "iam.effective-permissions"
        private val logger = LoggerFactory.getLogger(EffectivePermissionResolver::class.java)

        internal fun generationKey(membershipId: UUID): String = membershipId.toString()

        internal fun cacheKey(
            membershipId: UUID,
            generation: String,
            branchId: UUID?,
        ): String = "$membershipId:$generation:${branchId ?: "none"}"
    }
}

/**
 * Cache invalidation facade for membership permission changes.
 */
@Service
class PermissionCacheInvalidator(
    private val cacheManager: CacheManager,
) {
    /**
     * Makes every cached selection of [membershipId] unreachable, on every instance, by removing
     * the generation its entries are keyed by. Inside a transaction that changes grants, use
     * [evictMembershipAfterCompletion].
     */
    fun evictMembership(membershipId: UUID) {
        cacheManager
            .getCache(EffectivePermissionResolver.CACHE_NAME)
            ?.evictIfPresent(EffectivePermissionResolver.generationKey(membershipId))
    }

    /**
     * Evicts [membershipId] once the current transaction has completed, or at once when there is
     * none. Evicting earlier would let a request on another connection read the grants as they
     * were before the commit and cache them again. It also evicts after a rollback, because the
     * transaction may have resolved, and cached, grants that were then undone.
     *
     * A Redis failure is logged and not rethrown: the change has already committed, and the
     * entry's time-to-live bounds how long the old grants can still be served.
     */
    fun evictMembershipAfterCompletion(membershipId: UUID) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            evictOrWarn(membershipId)
            return
        }
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun afterCompletion(status: Int) = evictOrWarn(membershipId)
            },
        )
    }

    private fun evictOrWarn(membershipId: UUID) {
        try {
            evictMembership(membershipId)
        } catch (failure: DataAccessException) {
            logger.warn(
                "Could not evict the cached permissions of membership {}: {}",
                membershipId,
                failure.javaClass.simpleName,
            )
        }
    }

    /**
     * Clears the effective-permission cache. Uses `invalidate()`, which deletes synchronously and
     * makes every entry invisible at once, as a clear before serving traffic needs. The Redis
     * cache writes immediately (see `EffectivePermissionCacheConfiguration`), so no earlier write
     * can land after it. On Redis this reaches the running instance's schema version namespace
     * only; the start-up clear also sweeps the others.
     */
    fun clearAll() {
        cacheManager.getCache(EffectivePermissionResolver.CACHE_NAME)?.invalidate()
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(PermissionCacheInvalidator::class.java)
    }
}
