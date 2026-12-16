package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.balances.ProjectionFreshness
import com.finaxis.platform.accounting.application.balances.ProjectionFreshnessStore
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate

/**
 * The projection-freshness aggregate (#451), in jOOQ: the operator file
 * `docs/operations/sql/projection-freshness.sql` collapsed to three numbers.
 *
 * It starts from `business_date`, one row per tenant, and reads two things per tenant through a
 * `LATERAL`: the watermark, one backward index-only probe of
 * `idx_gl_account_daily_balance_watermark`, then the earliest journal business date after it and
 * before the current business date, one forward index-only probe of
 * `idx_journal_entry_business_date`. A tenant with no projection rows is measured against a date
 * before any business date, so a tenant whose projection was never built and that has settled
 * journals is behind. Cross-tenant by design (identifiers never leave it, only counts), which is
 * why it reads `business_date` directly: the port that gives one tenant's date is per tenant.
 */
@Component
class JooqProjectionFreshnessStore(
    private val dsl: DSLContext,
) : ProjectionFreshnessStore {
    override fun measure(lagDays: Int): ProjectionFreshness {
        val tenant = BUSINESS_DATE.`as`("b")
        val balance = GL_ACCOUNT_DAILY_BALANCE.`as`("w")
        val journal = JOURNAL_ENTRY.`as`("je")
        val watermark =
            DSL
                .select(DSL.max(balance.BUILT_FOR_BUSINESS_DATE).`as`(WATERMARK))
                .from(balance)
                .where(balance.ORGANISATION_ID.eq(tenant.ORGANISATION_ID))
                .asTable("wm")
        val watermarkDate = requireNotNull(watermark.field(WATERMARK, LocalDate::class.java))
        val unprojected =
            DSL
                .select(DSL.min(journal.BUSINESS_DATE).`as`(EARLIEST))
                .from(journal)
                .where(journal.ORGANISATION_ID.eq(tenant.ORGANISATION_ID))
                .and(journal.BUSINESS_DATE.gt(DSL.coalesce(watermarkDate, NEVER)))
                .and(journal.BUSINESS_DATE.lt(tenant.CURRENT_BUSINESS_DATE))
                .asTable("unprojected")
        val earliest = requireNotNull(unprojected.field(EARLIEST, LocalDate::class.java))
        val lag =
            DSL.field("{0} - {1}", Int::class.java, tenant.CURRENT_BUSINESS_DATE, earliest)
        val row =
            dsl
                .select(
                    DSL.count(),
                    DSL.count().filterWhere(lag.gt(lagDays)),
                    DSL.coalesce(DSL.max(lag), 0),
                ).from(tenant)
                .crossJoin(DSL.lateral(watermark))
                .crossJoin(DSL.lateral(unprojected))
                .fetchSingle()
        return ProjectionFreshness(
            organisations = requireNotNull(row.value1()),
            lagging = requireNotNull(row.value2()),
            maxLagDays = requireNotNull(row.value3()),
        )
    }

    private companion object {
        const val WATERMARK = "watermark"
        const val EARLIEST = "earliest_unprojected"
    }
}

/** Earlier than any business date, so no watermark means "every settled journal". */
private val NEVER: LocalDate = LocalDate.of(1900, 1, 1)
