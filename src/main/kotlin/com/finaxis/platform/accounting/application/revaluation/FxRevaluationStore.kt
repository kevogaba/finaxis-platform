package com.finaxis.platform.accounting.application.revaluation

import java.util.UUID

/**
 * What a revaluation considers: the accounts and the branches whose positions it reads (`V54`, ADR
 * 0055). Served by
 * [com.finaxis.platform.accounting.adapter.outbound.persistence.JooqFxRevaluationStore].
 */
interface FxRevaluationScope {
    /**
     * The tenant's `ACTIVE` or `INACTIVE` (a deactivated account still holds, and must still be
     * revalued at, a position an earlier period end carried), monetary accounts whose currency is
     * not [functionalCurrency]: the accounts a revaluation considers. Bounded by the chart, as the
     * reporting reads of it are.
     */
    fun monetaryForeignAccounts(
        organisationId: UUID,
        functionalCurrency: String,
    ): List<RevaluableAccount>

    /**
     * Every branch of the tenant, whatever its state: a closed branch can still carry a position
     * that has to be revalued. Bounded by the tenant's branch count.
     */
    fun branchIds(organisationId: UUID): List<UUID>
}

/**
 * The persistence port of period-end revaluation (`V54`, ADR 0055). Reads are tenant-scoped by
 * parameter and bounded; the two inserts require an active transaction. The production adapter is
 * [com.finaxis.platform.accounting.adapter.outbound.persistence.JooqFxRevaluationStore].
 */
interface FxRevaluationStore {
    /** Records a run; its lines follow in the same transaction. */
    fun insertRun(run: NewFxRevaluationRun): FxRevaluationRunRecord

    /** Records the considered positions of a run. */
    fun insertLines(lines: List<NewFxRevaluationLine>)

    /** One run of the tenant, or null. */
    fun findRun(
        organisationId: UUID,
        runId: UUID,
    ): FxRevaluationRunRecord?

    /** Up to [limit] runs of the tenant matching [filter], newest first. */
    fun listRuns(
        organisationId: UUID,
        filter: FxRevaluationRunFilter,
        offset: Long,
        limit: Int,
    ): List<FxRevaluationRunRecord>

    /** How many runs of the tenant match [filter]. */
    fun countRuns(
        organisationId: UUID,
        filter: FxRevaluationRunFilter,
    ): Long

    /** Up to [limit] lines of a run, by account code and branch. */
    fun listLines(
        organisationId: UUID,
        runId: UUID,
        offset: Long,
        limit: Int,
    ): List<FxRevaluationLineRecord>

    /** How many lines a run has. */
    fun countLines(
        organisationId: UUID,
        runId: UUID,
    ): Long
}
