package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.AccountingCloseReadiness
import com.finaxis.platform.accounting.CloseReadinessSnapshot
import com.finaxis.platform.accounting.PeriodCloseReadinessSnapshot
import com.finaxis.platform.accounting.PostingPeriodAvailability
import com.finaxis.platform.accounting.RetainedEarningsReadiness
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.CONTROL_ACCOUNT_RECONCILIATION_RUN
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Answers [AccountingCloseReadiness] from `manual_journal`, `gl_account`,
 * `control_account_reconciliation_run` and `accounting_fiscal_period`. Every statement is
 * tenant-filtered and non-locking, so none reads another tenant's rows. The manual-journal count is
 * an index range; the reconciliation count sorts one tenant's runs (see [latestRunCounts]).
 */
@Component
class JooqAccountingCloseReadiness(
    private val dsl: DSLContext,
) : AccountingCloseReadiness {
    @Transactional(readOnly = true)
    override fun snapshot(organisationId: UUID): CloseReadinessSnapshot {
        val pending = DSL.count().filterWhere(MANUAL_JOURNAL.STATUS.eq(PENDING_APPROVAL))
        val drafts = DSL.count().filterWhere(MANUAL_JOURNAL.STATUS.eq(DRAFT))
        // idx_manual_journal_organisation_status (organisation_id, status): a range over the
        // tenant's open drafts only, never its posted history.
        val journals =
            dsl
                .select(pending, drafts)
                .from(MANUAL_JOURNAL)
                .where(MANUAL_JOURNAL.ORGANISATION_ID.eq(organisationId))
                .and(MANUAL_JOURNAL.STATUS.`in`(PENDING_APPROVAL, DRAFT))
                .fetchSingle()
        val latest = latestRunCounts(organisationId)
        return CloseReadinessSnapshot(
            pendingApprovalManualJournals = journals.value1().toLong(),
            draftManualJournals = journals.value2().toLong(),
            latestBreakRuns = latest.first,
            latestToleranceMatchedRuns = latest.second,
        )
    }

    /**
     * The pending count is `idx_manual_journal_organisation_status` again, a range over the
     * tenant's `PENDING_APPROVAL` rows, filtered by date in the same statement: a tenant has a
     * handful pending at once, so the posting date needs no index of its own.
     */
    @Transactional(readOnly = true)
    override fun periodCloseSnapshot(
        organisationId: UUID,
        startDate: LocalDate,
        endDate: LocalDate,
        businessDate: LocalDate,
    ): PeriodCloseReadinessSnapshot {
        val postsOnBusinessDate = businessDate in startDate..endDate
        val datedInPeriod = MANUAL_JOURNAL.POSTING_DATE.between(startDate, endDate)
        val countsInPeriod =
            if (postsOnBusinessDate) {
                datedInPeriod.or(MANUAL_JOURNAL.POSTING_DATE.isNull)
            } else {
                datedInPeriod
            }
        val pending =
            dsl
                .selectCount()
                .from(MANUAL_JOURNAL)
                .where(MANUAL_JOURNAL.ORGANISATION_ID.eq(organisationId))
                .and(MANUAL_JOURNAL.STATUS.eq(PENDING_APPROVAL))
                .and(countsInPeriod)
                .fetchSingle()
                .value1()
                .toLong()
        return PeriodCloseReadinessSnapshot(
            pendingApprovalManualJournals = pending,
            latestBreakRuns = latestRunCounts(organisationId).first,
        )
    }

    @Transactional(readOnly = true)
    override fun postingPeriodAvailability(
        organisationId: UUID,
        date: LocalDate,
    ): PostingPeriodAvailability =
        when (
            dsl
                .select(ACCOUNTING_FISCAL_PERIOD.STATUS)
                .from(ACCOUNTING_FISCAL_PERIOD)
                .where(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(organisationId))
                .and(ACCOUNTING_FISCAL_PERIOD.START_DATE.le(date))
                .and(ACCOUNTING_FISCAL_PERIOD.END_DATE.ge(date))
                .fetchOne(ACCOUNTING_FISCAL_PERIOD.STATUS)
        ) {
            null -> missingOrNoCalendar(organisationId)
            OPEN -> PostingPeriodAvailability.OPEN
            FUTURE -> PostingPeriodAvailability.NOT_YET_OPEN
            else -> PostingPeriodAvailability.CLOSED
        }

    /**
     * A year is due when its last day is within `YEAR_END_LEAD_DAYS` of [businessDate] (or past)
     * and its final period (the one ending on the year's last day) is not yet `CLOSED` or
     * `LOCKED`; then the designation is one existence probe. Both reads lead with the tenant
     * (`uq_accounting_fiscal_year_organisation_code`, `idx_gl_account_organisation_status`).
     */
    @Transactional(readOnly = true)
    override fun retainedEarningsReadiness(
        organisationId: UUID,
        businessDate: LocalDate,
    ): RetainedEarningsReadiness {
        val year = ACCOUNTING_FISCAL_YEAR
        val period = ACCOUNTING_FISCAL_PERIOD
        val due =
            dsl.fetchExists(
                DSL
                    .selectOne()
                    .from(year)
                    .where(year.ORGANISATION_ID.eq(organisationId))
                    .and(
                        year.END_DATE.le(
                            businessDate.plusDays(AccountingCloseReadiness.YEAR_END_LEAD_DAYS),
                        ),
                    ).andExists(
                        DSL
                            .selectOne()
                            .from(period)
                            .where(period.ORGANISATION_ID.eq(year.ORGANISATION_ID))
                            .and(period.FISCAL_YEAR_ID.eq(year.ID))
                            .and(period.END_DATE.eq(year.END_DATE))
                            .and(period.STATUS.notIn(CLOSED, LOCKED)),
                    ),
            )
        return when {
            !due -> RetainedEarningsReadiness.NOT_DUE

            dsl.fetchExists(
                GL_ACCOUNT,
                GL_ACCOUNT.ORGANISATION_ID
                    .eq(organisationId)
                    .and(GL_ACCOUNT.DESIGNATION.eq(GlAccountDesignation.RETAINED_EARNINGS.name))
                    .and(GL_ACCOUNT.STATUS.eq(GlAccountStatus.ACTIVE.name)),
            ) -> RetainedEarningsReadiness.DESIGNATED

            else -> RetainedEarningsReadiness.MISSING
        }
    }

    /**
     * No period covers the date: a gap if the tenant has any fiscal year or an approved chart of
     * accounts (a `gl_account` that is `ACTIVE` or `INACTIVE`: it has adopted accounting without a
     * calendar, #437), and `NO_CALENDAR` only if it has neither. A `DRAFT`, `PENDING_APPROVAL` or
     * `CANCELLED` account does not count: a tenant that cannot post yet has nothing to protect,
     * because postings target `ACTIVE` accounts. Existence probes over
     * `uq_accounting_fiscal_year_organisation_code` and `idx_gl_account_organisation_status`
     * (V6, `(organisation_id, status)`), both leading with the tenant; the second runs only when no
     * year exists. Nothing is locked, so a first year or account approved concurrently only starts
     * protecting the tenant from the next question.
     */
    private fun missingOrNoCalendar(organisationId: UUID): PostingPeriodAvailability =
        if (dsl.fetchExists(
                ACCOUNTING_FISCAL_YEAR,
                ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(organisationId),
            ) ||
            dsl.fetchExists(
                GL_ACCOUNT,
                GL_ACCOUNT.ORGANISATION_ID
                    .eq(organisationId)
                    .and(
                        GL_ACCOUNT.STATUS.`in`(
                            GlAccountStatus.ACTIVE.name,
                            GlAccountStatus.INACTIVE.name,
                        ),
                    ),
            )
        ) {
            PostingPeriodAvailability.MISSING
        } else {
            PostingPeriodAvailability.NO_CALENDAR
        }

    /**
     * Control accounts with a `BREAK` as the newest run of **any scope**, and those with a
     * tolerance-made `MATCHED` as the newest run of any scope (its two balances differ), as a pair,
     * in one statement.
     *
     * A scope is an account and a branch, or the whole tenant (`branch_id IS NULL`). Newest is
     * `as_of_date` then `id` (a time-ordered UUIDv7) **within a scope**, because a run only
     * supersedes a run that proved the same thing. Picking the newest run of the account whatever
     * its scope let a maker holding only `reconciliation.run` clear a tenant-wide `BREAK` from this
     * count by proving a branch the break is not in, for the same date: both sides are zero there,
     * so the run is `MATCHED`, newest, and the warning is gone (#362, RUL-12). A break therefore
     * counts until it is resolved or the same scope is proved again and matches. An account with a
     * break in several scopes is counted once.
     *
     * `DISTINCT ON (account, branch)` over the tenant's runs of control accounts: one sort of one
     * tenant's evidence, which grows by a handful of rows per account a day. A
     * `(organisation_id, gl_account_id, branch_id, as_of_date DESC, id DESC)` index would make it a
     * probe per scope if that is ever measured to matter.
     */
    private fun latestRunCounts(organisationId: UUID): Pair<Long, Long> {
        val run = CONTROL_ACCOUNT_RECONCILIATION_RUN
        val latest =
            dsl
                .select(
                    run.GL_ACCOUNT_ID.`as`(LATEST_ACCOUNT),
                    run.STATUS.`as`(LATEST_STATUS),
                    run.DIFFERENCE.`as`(LATEST_DIFFERENCE),
                ).distinctOn(run.GL_ACCOUNT_ID, run.BRANCH_ID)
                .from(run)
                .join(GL_ACCOUNT)
                .on(GL_ACCOUNT.ORGANISATION_ID.eq(run.ORGANISATION_ID))
                .and(GL_ACCOUNT.ID.eq(run.GL_ACCOUNT_ID))
                .where(run.ORGANISATION_ID.eq(organisationId))
                .and(GL_ACCOUNT.IS_CONTROL_ACCOUNT.isTrue)
                .orderBy(run.GL_ACCOUNT_ID, run.BRANCH_ID, run.AS_OF_DATE.desc(), run.ID.desc())
                .asTable(LATEST)
        val account = requireNotNull(latest.field(LATEST_ACCOUNT, UUID::class.java))
        val status = requireNotNull(latest.field(LATEST_STATUS, String::class.java))
        val difference = requireNotNull(latest.field(LATEST_DIFFERENCE, BigDecimal::class.java))
        val counts =
            dsl
                .select(
                    DSL.countDistinct(account).filterWhere(status.eq(BREAK)),
                    DSL
                        .countDistinct(account)
                        .filterWhere(status.eq(MATCHED).and(difference.ne(BigDecimal.ZERO))),
                ).from(latest)
                .fetchSingle()
        return Pair(counts.value1().toLong(), counts.value2().toLong())
    }

    private companion object {
        const val PENDING_APPROVAL = "PENDING_APPROVAL"
        const val DRAFT = "DRAFT"
        const val OPEN = "OPEN"
        const val FUTURE = "FUTURE"
        const val CLOSED = "CLOSED"
        const val LOCKED = "LOCKED"
        const val BREAK = "BREAK"
        const val MATCHED = "MATCHED"
        const val LATEST = "latest"
        const val LATEST_ACCOUNT = "gl_account_id"
        const val LATEST_STATUS = "status"
        const val LATEST_DIFFERENCE = "difference"
    }
}
