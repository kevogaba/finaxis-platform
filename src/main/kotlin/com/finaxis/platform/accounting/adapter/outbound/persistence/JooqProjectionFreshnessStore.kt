package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.balances.ProjectionFreshness
import com.finaxis.platform.accounting.application.balances.ProjectionFreshnessStore
import com.finaxis.platform.jooq.tables.JournalEntry
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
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
 *
 * **A cold per-account repair is not a completed build.** With no watermark, an operator rebuild
 * of one account stamps its rows with the tenant's earliest journal business date
 * (`DailyBalanceProjectionService.repairStamp`), so the maximum stamp can equal a date whose
 * journals only that one account has projected. The strict comparison alone would then read every
 * journal as projected. So the journals on a watermark date that is also the tenant's earliest
 * count as unprojected when one of their lines posts to an account with no projection row at all
 * (a completed build writes a row for every account that moved, so such an account was missed).
 * That check is its own `LATERAL` with an equality bound on the watermark date, so the main
 * lookup keeps its plain, indexable lower bound and never walks history below the watermark.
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
        val after =
            DSL
                .select(DSL.min(journal.BUSINESS_DATE).`as`(AFTER))
                .from(journal)
                .where(journal.ORGANISATION_ID.eq(tenant.ORGANISATION_ID))
                .and(journal.BUSINESS_DATE.gt(DSL.coalesce(watermarkDate, NEVER)))
                .and(journal.BUSINESS_DATE.lt(tenant.CURRENT_BUSINESS_DATE))
                .asTable("after_wm")
        val afterDate = requireNotNull(after.field(AFTER, LocalDate::class.java))
        val cold = JOURNAL_ENTRY.`as`("cold")
        val coldRepair =
            DSL
                .select(DSL.min(cold.BUSINESS_DATE).`as`(COLD))
                .from(cold)
                .where(cold.ORGANISATION_ID.eq(tenant.ORGANISATION_ID))
                .and(cold.BUSINESS_DATE.eq(watermarkDate))
                .and(cold.BUSINESS_DATE.lt(tenant.CURRENT_BUSINESS_DATE))
                .and(DSL.notExists(earlierJournal(cold)))
                .and(DSL.exists(unprojectedAccountLine(cold)))
                .asTable("cold_repair")
        val coldDate = requireNotNull(coldRepair.field(COLD, LocalDate::class.java))
        val earliest = DSL.least(afterDate, coldDate)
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
                .crossJoin(DSL.lateral(after))
                .crossJoin(DSL.lateral(coldRepair))
                .fetchSingle()
        return ProjectionFreshness(
            organisations = requireNotNull(row.value1()),
            lagging = requireNotNull(row.value2()),
            maxLagDays = requireNotNull(row.value3()),
        )
    }

    /** Another journal of the tenant on an earlier business date than [journal]'s. */
    private fun earlierJournal(journal: JournalEntry) =
        DSL
            .selectOne()
            .from(JOURNAL_ENTRY)
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(journal.ORGANISATION_ID))
            .and(JOURNAL_ENTRY.BUSINESS_DATE.lt(journal.BUSINESS_DATE))

    /** A line of [journal] on an account that has no projection row in the tenant at all. */
    private fun unprojectedAccountLine(journal: JournalEntry) =
        DSL
            .selectOne()
            .from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(journal.ORGANISATION_ID))
            .and(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journal.ID))
            .and(
                DSL.notExists(
                    DSL
                        .selectOne()
                        .from(GL_ACCOUNT_DAILY_BALANCE)
                        .where(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID.eq(journal.ORGANISATION_ID))
                        .and(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID.eq(JOURNAL_LINE.GL_ACCOUNT_ID)),
                ),
            )

    private companion object {
        const val WATERMARK = "watermark"
        const val AFTER = "earliest_after_watermark"
        const val COLD = "earliest_cold_repair"
    }
}

/** Earlier than any business date, so no watermark means "every settled journal". */
private val NEVER: LocalDate = LocalDate.of(1900, 1, 1)
