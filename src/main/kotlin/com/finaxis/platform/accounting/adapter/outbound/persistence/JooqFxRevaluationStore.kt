package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.revaluation.FxRevaluationLineRecord
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationRunFilter
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationRunRecord
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationScope
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationStore
import com.finaxis.platform.accounting.application.revaluation.NewFxRevaluationLine
import com.finaxis.platform.accounting.application.revaluation.NewFxRevaluationRun
import com.finaxis.platform.accounting.application.revaluation.RevaluableAccount
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.FX_REVALUATION_LINE
import com.finaxis.platform.jooq.tables.references.FX_REVALUATION_RUN
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.OffsetDateTime
import java.util.UUID
import com.finaxis.platform.jooq.tables.records.FxRevaluationLineRecord as LineRow
import com.finaxis.platform.jooq.tables.records.FxRevaluationRunRecord as RunRow

/**
 * The adapter behind [FxRevaluationStore] (`V54`, ADR 0055). Every statement carries the tenant
 * predicate. The run and line tables are append-only for the application role (`SELECT, INSERT`),
 * so nothing here updates or deletes one.
 */
@Component
class JooqFxRevaluationStore(
    private val dsl: DSLContext,
    private val clock: Clock,
) : FxRevaluationStore,
    FxRevaluationScope {
    override fun monetaryForeignAccounts(
        organisationId: UUID,
        functionalCurrency: String,
    ): List<RevaluableAccount> =
        dsl
            .select(GL_ACCOUNT.ID, GL_ACCOUNT.ACCOUNT_CODE, GL_ACCOUNT.CURRENCY_CODE)
            .from(GL_ACCOUNT)
            .where(GL_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(
                GL_ACCOUNT.STATUS.`in`(
                    GlAccountStatus.ACTIVE.name,
                    GlAccountStatus.INACTIVE.name,
                ),
            ).and(GL_ACCOUNT.IS_MONETARY.isTrue)
            .and(GL_ACCOUNT.CURRENCY_CODE.ne(functionalCurrency))
            .orderBy(GL_ACCOUNT.ACCOUNT_CODE)
            .fetch()
            .map {
                RevaluableAccount(
                    accountId = it.get(GL_ACCOUNT.ID).requireValue(),
                    accountCode = it.get(GL_ACCOUNT.ACCOUNT_CODE).requireValue(),
                    currencyCode = it.get(GL_ACCOUNT.CURRENCY_CODE).requireValue(),
                )
            }

    override fun branchIds(organisationId: UUID): List<UUID> =
        dsl
            .select(BRANCH.ID)
            .from(BRANCH)
            .where(BRANCH.ORGANISATION_ID.eq(organisationId))
            .orderBy(BRANCH.ID)
            .fetch()
            .map { it.get(BRANCH.ID).requireValue() }

    private fun nextRunNumber(
        organisationId: UUID,
        fiscalPeriodId: UUID,
    ): Int =
        (
            dsl
                .select(DSL.max(FX_REVALUATION_RUN.RUN_NUMBER))
                .from(FX_REVALUATION_RUN)
                .where(FX_REVALUATION_RUN.ORGANISATION_ID.eq(organisationId))
                .and(FX_REVALUATION_RUN.FISCAL_PERIOD_ID.eq(fiscalPeriodId))
                .fetchOne(0, Int::class.java) ?: 0
        ) + 1

    override fun insertRun(run: NewFxRevaluationRun): FxRevaluationRunRecord {
        requireActiveTransaction("Recording a revaluation run")
        val number = nextRunNumber(run.organisationId, run.fiscalPeriodId)
        return dsl
            .insertInto(FX_REVALUATION_RUN)
            .set(FX_REVALUATION_RUN.ORGANISATION_ID, run.organisationId)
            .set(FX_REVALUATION_RUN.FISCAL_PERIOD_ID, run.fiscalPeriodId)
            .set(FX_REVALUATION_RUN.RUN_NUMBER, number)
            .set(FX_REVALUATION_RUN.REVALUATION_DATE, run.revaluationDate)
            .set(FX_REVALUATION_RUN.FUNCTIONAL_CURRENCY_CODE, run.functionalCurrencyCode)
            .set(FX_REVALUATION_RUN.LINES_CONSIDERED, run.linesConsidered)
            .set(FX_REVALUATION_RUN.LINES_ADJUSTED, run.linesAdjusted)
            .set(FX_REVALUATION_RUN.JOURNALS_POSTED, run.journalsPosted)
            .set(FX_REVALUATION_RUN.CREATED_AT, OffsetDateTime.now(clock))
            .set(FX_REVALUATION_RUN.CREATED_BY, run.createdBy)
            .returning()
            .fetchSingle()
            .let(::toRun)
    }

    override fun insertLines(lines: List<NewFxRevaluationLine>) {
        requireActiveTransaction("Recording the lines of a revaluation run")
        val now = OffsetDateTime.now(clock)
        lines.forEach { new ->
            val line = new.line
            val rate = checkNotNull(line.rate) { "a recorded line has its closing rate" }
            dsl
                .insertInto(FX_REVALUATION_LINE)
                .set(FX_REVALUATION_LINE.ORGANISATION_ID, new.organisationId)
                .set(FX_REVALUATION_LINE.RUN_ID, new.runId)
                .set(FX_REVALUATION_LINE.GL_ACCOUNT_ID, line.position.accountId)
                .set(FX_REVALUATION_LINE.BRANCH_ID, line.position.branchId)
                .set(FX_REVALUATION_LINE.CURRENCY_CODE, line.position.currencyCode)
                .set(FX_REVALUATION_LINE.FOREIGN_BALANCE, line.position.foreignBalance)
                .set(FX_REVALUATION_LINE.FUNCTIONAL_BALANCE, line.position.functionalBalance)
                .set(FX_REVALUATION_LINE.CLOSING_RATE, rate.functionalPerUnitRate)
                .set(FX_REVALUATION_LINE.EXCHANGE_RATE_ID, rate.exchangeRateId)
                .set(FX_REVALUATION_LINE.TARGET_FUNCTIONAL, checkNotNull(line.target))
                .set(FX_REVALUATION_LINE.ADJUSTMENT_FUNCTIONAL, checkNotNull(line.adjustment))
                .set(FX_REVALUATION_LINE.JOURNAL_ENTRY_ID, new.journalEntryId)
                .set(FX_REVALUATION_LINE.CREATED_AT, now)
                .set(FX_REVALUATION_LINE.CREATED_BY, new.createdBy)
                .execute()
        }
    }

    override fun findRun(
        organisationId: UUID,
        runId: UUID,
    ): FxRevaluationRunRecord? =
        dsl
            .selectFrom(FX_REVALUATION_RUN)
            .where(FX_REVALUATION_RUN.ORGANISATION_ID.eq(organisationId))
            .and(FX_REVALUATION_RUN.ID.eq(runId))
            .fetchOne()
            ?.let(::toRun)

    override fun listRuns(
        organisationId: UUID,
        filter: FxRevaluationRunFilter,
        offset: Long,
        limit: Int,
    ): List<FxRevaluationRunRecord> =
        dsl
            .selectFrom(FX_REVALUATION_RUN)
            .where(conditions(organisationId, filter))
            .orderBy(FX_REVALUATION_RUN.CREATED_AT.desc(), FX_REVALUATION_RUN.ID.desc())
            .offset(offset)
            .limit(limit)
            .fetch()
            .map(::toRun)

    override fun countRuns(
        organisationId: UUID,
        filter: FxRevaluationRunFilter,
    ): Long = dsl.fetchCount(FX_REVALUATION_RUN, conditions(organisationId, filter)).toLong()

    override fun listLines(
        organisationId: UUID,
        runId: UUID,
        offset: Long,
        limit: Int,
    ): List<FxRevaluationLineRecord> =
        dsl
            .select(GL_ACCOUNT.ACCOUNT_CODE, FX_REVALUATION_LINE.asterisk())
            .from(FX_REVALUATION_LINE)
            .join(GL_ACCOUNT)
            .on(
                GL_ACCOUNT.ORGANISATION_ID
                    .eq(FX_REVALUATION_LINE.ORGANISATION_ID)
                    .and(GL_ACCOUNT.ID.eq(FX_REVALUATION_LINE.GL_ACCOUNT_ID)),
            ).where(FX_REVALUATION_LINE.ORGANISATION_ID.eq(organisationId))
            .and(FX_REVALUATION_LINE.RUN_ID.eq(runId))
            .orderBy(
                GL_ACCOUNT.ACCOUNT_CODE,
                FX_REVALUATION_LINE.BRANCH_KEY,
                FX_REVALUATION_LINE.ID,
            ).offset(offset)
            .limit(limit)
            .fetch()
            .map { toLine(it.into(FX_REVALUATION_LINE)) }

    override fun countLines(
        organisationId: UUID,
        runId: UUID,
    ): Long =
        dsl
            .fetchCount(
                FX_REVALUATION_LINE,
                FX_REVALUATION_LINE.ORGANISATION_ID
                    .eq(organisationId)
                    .and(FX_REVALUATION_LINE.RUN_ID.eq(runId)),
            ).toLong()

    private fun conditions(
        organisationId: UUID,
        filter: FxRevaluationRunFilter,
    ): Condition =
        listOfNotNull(
            FX_REVALUATION_RUN.ORGANISATION_ID.eq(organisationId),
            filter.fiscalPeriodId?.let { FX_REVALUATION_RUN.FISCAL_PERIOD_ID.eq(it) },
        ).reduce(Condition::and)

    private fun toRun(row: RunRow) =
        FxRevaluationRunRecord(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            fiscalPeriodId = checkNotNull(row.fiscalPeriodId),
            runNumber = checkNotNull(row.runNumber),
            revaluationDate = checkNotNull(row.revaluationDate),
            functionalCurrencyCode = checkNotNull(row.functionalCurrencyCode),
            linesConsidered = checkNotNull(row.linesConsidered),
            linesAdjusted = checkNotNull(row.linesAdjusted),
            journalsPosted = checkNotNull(row.journalsPosted),
            createdAt = checkNotNull(row.createdAt),
            createdBy = checkNotNull(row.createdBy),
        )

    private fun toLine(row: LineRow) =
        FxRevaluationLineRecord(
            id = checkNotNull(row.id),
            runId = checkNotNull(row.runId),
            accountId = checkNotNull(row.glAccountId),
            branchId = row.branchId,
            currencyCode = checkNotNull(row.currencyCode),
            foreignBalance = checkNotNull(row.foreignBalance),
            functionalBalance = checkNotNull(row.functionalBalance),
            closingRate = checkNotNull(row.closingRate),
            exchangeRateId = checkNotNull(row.exchangeRateId),
            targetFunctional = checkNotNull(row.targetFunctional),
            adjustmentFunctional = checkNotNull(row.adjustmentFunctional),
            journalEntryId = row.journalEntryId,
        )
}
