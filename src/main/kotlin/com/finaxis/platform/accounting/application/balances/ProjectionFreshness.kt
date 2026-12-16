package com.finaxis.platform.accounting.application.balances

import com.finaxis.platform.accounting.config.AccountingProofSweepProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

/**
 * How far behind the daily-balance projection is, across every tenant with a business date, as the
 * three numbers the sweep publishes (#451). No tenant is named: a per-tenant series would break the
 * no-organisation-label rule (ADR 0052), so the tenants themselves are read from
 * `docs/operations/sql/projection-freshness.sql`.
 *
 * A tenant is **behind** when a business date it has already left holds a journal the build has
 * not projected: a journal recorded on a business date after the projection watermark (the latest
 * business date a build settled) and before the tenant's current business date. A journal recorded
 * on the current date is not behind, because the build settles a day only once the tenant leaves
 * it, and a tenant that posts nothing has nothing to build. The lag is how many days the earliest
 * such journal's date is behind the tenant's current business date.
 *
 * @property organisations how many tenants have a business date, and so were measured.
 * @property lagging how many of them are behind by more than the configured days.
 * @property maxLagDays the largest lag over every measured tenant, `0` when none is behind.
 */
data class ProjectionFreshness(
    val organisations: Int,
    val lagging: Int,
    val maxLagDays: Int,
)

/**
 * The cross-tenant aggregate behind [ProjectionFreshness]. Permission-free: only the sweep's
 * [ProjectionFreshnessProof] may use it (`ScheduledProofRuleTests`).
 */
interface ProjectionFreshnessStore {
    /**
     * Measures every tenant that has a business date in one read-only statement: per tenant two
     * index probes (the watermark, then the earliest unprojected journal date), so the cost grows
     * with the number of tenants and never with a tenant's ledger. A tenant is `lagging` when its
     * lag exceeds [lagDays].
     */
    fun measure(lagDays: Int): ProjectionFreshness
}

/**
 * The sweep's projection-freshness step (#451): one `REPEATABLE READ` read-only transaction over
 * [ProjectionFreshnessStore], with the lag bound from
 * `finaxis.accounting.proof-sweep.projection-lag-days`.
 */
@Service
class ProjectionFreshnessProof(
    private val store: ProjectionFreshnessStore,
    private val properties: AccountingProofSweepProperties,
) {
    /** Measures how far behind the projection is, across every tenant. */
    @Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
    fun measure(): ProjectionFreshness = store.measure(properties.projectionLagDays)
}
