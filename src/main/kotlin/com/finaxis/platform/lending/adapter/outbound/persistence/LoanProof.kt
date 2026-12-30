package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.ModuleLedgerProof
import com.finaxis.platform.accounting.SubledgerAggregate
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.SubledgerProofQuery
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_ACCRUAL_RUN
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.lending.application.accounts.LoanLedgerPosting
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

private typealias Amount = Field<BigDecimal?>

/**
 * Proves one part of what members owe on their loans against its control account (#609, ADR 0069
 * N9). The aggregate sums [posted] of the movements, which have dates; the balances kept beside
 * them have none, so [positionViolations] compares those with the movements. It reads on the
 * transaction accounting calls it in, whose snapshot the proof is of.
 */
abstract class LoanProof(
    private val dsl: DSLContext,
    private val kind: ControlSubledgerKind,
    /** What a movement posted to the control account. */
    private val posted: Amount,
) : SubledgerProofProvider {
    override fun supports(kind: ControlSubledgerKind) = kind == this.kind

    override fun aggregate(query: SubledgerProofQuery): SubledgerAggregate? {
        val owed = DSL.sum(posted)
        val loans = DSL.countDistinct(LOAN_ACCOUNT.ID)
        val row =
            dsl
                .select(owed, loans)
                .from(LOAN_MOVEMENT)
                .join(LOAN_ACCOUNT)
                .on(LOAN_ACCOUNT.ORGANISATION_ID.eq(LOAN_MOVEMENT.ORGANISATION_ID))
                .and(LOAN_ACCOUNT.ID.eq(LOAN_MOVEMENT.LOAN_ACCOUNT_ID))
                .where(LOAN_MOVEMENT.ORGANISATION_ID.eq(query.organisationId))
                .and(LOAN_MOVEMENT.VALUE_DATE.le(query.asOfDate))
                .and(LOAN_ACCOUNT.CURRENCY_CODE.eq(query.currencyCode))
                .and(query.branchId?.let { LOAN_ACCOUNT.BRANCH_ID.eq(it) } ?: DSL.noCondition())
                .fetchSingle()
        // The sum of no rows is null: the scope has no positions.
        return row.get(owed)?.let {
            SubledgerAggregate(
                balance = it,
                currencyCode = query.currencyCode,
                positionCount = row.get(loans).toLong(),
            )
        }
    }

    override fun positionViolations(organisationId: UUID): Int =
        dsl.fetchCount(
            dsl
                .select(LOAN_ACCOUNT.ID)
                .from(LOAN_ACCOUNT)
                .leftJoin(LOAN_BALANCE)
                .on(LOAN_BALANCE.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
                .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(LOAN_ACCOUNT.ID))
                .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(wrong()),
        )

    /** Whether the stored position of a loan is not what happened to it. */
    protected abstract fun wrong(): Condition

    /** What the movements of the loan add up to in [part]. */
    protected fun moved(part: Amount): Amount =
        DSL.field(
            dsl
                .select(DSL.coalesce(DSL.sum(part), BigDecimal.ZERO))
                .from(LOAN_MOVEMENT)
                .where(LOAN_MOVEMENT.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
                .and(LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(LOAN_ACCOUNT.ID)),
        )
}

/** The proof of the principal, and of the fees and penalties, which no control account holds. */
@Component
class LoanPrincipalProof(
    dsl: DSLContext,
) : LoanProof(dsl, ControlSubledgerKind.LOAN_PRINCIPAL, LOAN_MOVEMENT.PRINCIPAL) {
    override val providerName = "loan-principal"

    override fun wrong(): Condition =
        LOAN_BALANCE.PRINCIPAL_OUTSTANDING
            .isDistinctFrom(moved(LOAN_MOVEMENT.PRINCIPAL))
            .or(LOAN_BALANCE.FEES_DUE.isDistinctFrom(moved(LOAN_MOVEMENT.FEES)))
            .or(LOAN_BALANCE.PENALTY_DUE.isDistinctFrom(moved(LOAN_MOVEMENT.PENALTY)))
}

/**
 * The proof of the interest that was earned and is not paid (#612, ADR 0069 N7). The ledger holds
 * what the days posted, whole minor units each, moved by what movements posted; the fractions the
 * days carry on are on no account of the ledger. Which loan earned a day's interest is on no row,
 * so the loans of a product version in a branch are compared with its days together.
 */
@Component
class LoanInterestProof(
    private val dsl: DSLContext,
) : LoanProof(
        dsl,
        ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE,
        LOAN_MOVEMENT.INTEREST,
    ) {
    override val providerName = "loan-interest"

    override fun aggregate(query: SubledgerProofQuery): SubledgerAggregate? {
        val run = LOAN_ACCRUAL_RUN
        val (posted, days) =
            dsl
                .select(
                    DSL.sum(run.CARRIED_IN.plus(run.TOTAL_ACCRUED).minus(run.CARRIED_OUT)),
                    DSL.count(),
                ).from(run)
                .join(LOAN_PRODUCT_VERSION)
                .on(LOAN_PRODUCT_VERSION.ORGANISATION_ID.eq(run.ORGANISATION_ID))
                .and(LOAN_PRODUCT_VERSION.ID.eq(run.LOAN_PRODUCT_VERSION_ID))
                .join(LOAN_PRODUCT)
                .on(LOAN_PRODUCT.ORGANISATION_ID.eq(run.ORGANISATION_ID))
                .and(LOAN_PRODUCT.ID.eq(LOAN_PRODUCT_VERSION.LOAN_PRODUCT_ID))
                .where(run.ORGANISATION_ID.eq(query.organisationId))
                // A day still being worked out has posted nothing.
                .and(run.CARRIED_OUT.isNotNull)
                .and(run.ACCRUED_ON.le(query.asOfDate))
                .and(LOAN_PRODUCT.CURRENCY_CODE.eq(query.currencyCode))
                .and(query.branchId?.let(run.BRANCH_ID::eq) ?: DSL.noCondition())
                .fetchSingle { it.value1() to it.value2() }
        val moved = super.aggregate(query)
        if (days == 0 && moved == null) return null
        return SubledgerAggregate(
            balance = (posted ?: BigDecimal.ZERO) + (moved?.balance ?: BigDecimal.ZERO),
            currencyCode = query.currencyCode,
            positionCount = days + (moved?.positionCount ?: 0),
        )
    }

    /** A loan without a balance; the interest of the others is compared by scope. */
    override fun wrong(): Condition = LOAN_BALANCE.INTEREST_ACCRUED.isNull

    /**
     * Also counts the product versions and branches whose loans do not owe what their days earned
     * and their movements moved, and those with a day left out between their first and their last.
     */
    override fun positionViolations(organisationId: UUID): Int =
        super.positionViolations(organisationId) +
            dsl.fetchCount(wrongScopes(organisationId)) +
            dsl.fetchCount(brokenDays(organisationId))

    private fun wrongScopes(organisationId: UUID) =
        dsl
            .select(VERSION, BRANCH)
            .from(
                dsl
                    .select(
                        LOAN_ACCOUNT.LOAN_PRODUCT_VERSION_ID.`as`(VERSION),
                        LOAN_ACCOUNT.BRANCH_ID.`as`(BRANCH),
                        LOAN_BALANCE.INTEREST_ACCRUED
                            .minus(LOAN_BALANCE.ACCRUED_AHEAD)
                            .`as`(DIFFERENCE),
                    ).from(LOAN_ACCOUNT)
                    .join(LOAN_BALANCE)
                    .on(LOAN_BALANCE.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
                    .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(LOAN_ACCOUNT.ID))
                    .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                    .unionAll(
                        dsl
                            .select(
                                LOAN_ACCRUAL_RUN.LOAN_PRODUCT_VERSION_ID,
                                LOAN_ACCRUAL_RUN.BRANCH_ID,
                                LOAN_ACCRUAL_RUN.TOTAL_ACCRUED.neg(),
                            ).from(LOAN_ACCRUAL_RUN)
                            .where(LOAN_ACCRUAL_RUN.ORGANISATION_ID.eq(organisationId)),
                    ).unionAll(
                        dsl
                            .select(
                                LOAN_ACCOUNT.LOAN_PRODUCT_VERSION_ID,
                                LOAN_ACCOUNT.BRANCH_ID,
                                LOAN_MOVEMENT.INTEREST.neg(),
                            ).from(LOAN_MOVEMENT)
                            .join(LOAN_ACCOUNT)
                            .on(LOAN_ACCOUNT.ORGANISATION_ID.eq(LOAN_MOVEMENT.ORGANISATION_ID))
                            .and(LOAN_ACCOUNT.ID.eq(LOAN_MOVEMENT.LOAN_ACCOUNT_ID))
                            .where(LOAN_MOVEMENT.ORGANISATION_ID.eq(organisationId)),
                    ),
            ).groupBy(VERSION, BRANCH)
            .having(DSL.sum(DIFFERENCE).ne(BigDecimal.ZERO))

    private fun brokenDays(organisationId: UUID) =
        dsl
            .select(LOAN_ACCRUAL_RUN.LOAN_PRODUCT_VERSION_ID, LOAN_ACCRUAL_RUN.BRANCH_ID)
            .from(LOAN_ACCRUAL_RUN)
            .where(LOAN_ACCRUAL_RUN.ORGANISATION_ID.eq(organisationId))
            .groupBy(LOAN_ACCRUAL_RUN.LOAN_PRODUCT_VERSION_ID, LOAN_ACCRUAL_RUN.BRANCH_ID)
            .having(
                DSL.count().ne(
                    DSL
                        .localDateDiff(
                            DSL.max(LOAN_ACCRUAL_RUN.ACCRUED_ON),
                            DSL.min(LOAN_ACCRUAL_RUN.ACCRUED_ON),
                        ).plus(1),
                ),
            )

    private companion object {
        val VERSION = DSL.field(DSL.name("version_id"), SQLDataType.UUID)
        val BRANCH = DSL.field(DSL.name("branch_id"), SQLDataType.UUID)
        val DIFFERENCE = DSL.field(DSL.name("difference"), SQLDataType.NUMERIC(23, 6))
    }
}

/**
 * Proves the fees and penalties that members owe (#609, ADR 0069 N9). Many products and modules may
 * share that account, so no control account reconciles it. Every journal of a loan movement must
 * put there exactly what its movements say, and every journal of lending must have a movement, or
 * be of a day's interest. The query is `docs/operations/sql/loan-positions.sql`, which names what
 * this counts.
 */
@Component
class LoanFeesProof(
    private val dsl: DSLContext,
) : ModuleLedgerProof {
    override val sourceModule: String = LoanLedgerPosting.SOURCE_MODULE

    override fun violations(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        limit: Int,
    ): Int =
        dsl
            .resultQuery(
                "SELECT pg_catalog.count(*) FROM ($FINDINGS LIMIT {3}) AS found",
                DSL.value(organisationId),
                DSL.value(from),
                DSL.value(to),
                DSL.value(limit),
            ).fetchSingle(0, Int::class.java)
            .let(::checkNotNull)

    private companion object {
        const val FINDINGS =
            """
            WITH moved AS (
                SELECT lm.organisation_id,
                       lm.journal_entry_id,
                       gm.gl_account_id,
                       pg_catalog.sum(lm.fees + lm.penalty) AS fees
                FROM public.loan_movement lm
                JOIN public.loan_account la
                  ON la.organisation_id = lm.organisation_id AND la.id = lm.loan_account_id
                JOIN public.loan_product_version pv
                  ON pv.organisation_id = la.organisation_id
                 AND pv.id = la.loan_product_version_id
                LEFT JOIN public.gl_account_mapping gm
                  ON gm.organisation_id = pv.organisation_id
                 AND gm.mapping_set_id = pv.mapping_set_id
                 AND gm.account_role = 'FEES_RECEIVABLE'
                WHERE lm.organisation_id = {0} AND lm.value_date BETWEEN {1} AND {2}
                GROUP BY lm.organisation_id, lm.journal_entry_id, gm.gl_account_id
            )
            SELECT m.journal_entry_id
            FROM moved m
            WHERE m.fees <> (
                SELECT COALESCE(pg_catalog.sum(
                    CASE WHEN jl.direction = 'DEBIT' THEN jl.amount ELSE -jl.amount END), 0)
                FROM public.journal_line jl
                WHERE jl.organisation_id = m.organisation_id
                  AND jl.journal_entry_id = m.journal_entry_id
                  AND jl.gl_account_id = m.gl_account_id
            )
            UNION ALL
            SELECT je.id
            FROM public.journal_entry je
            JOIN public.posting_request pr
              ON pr.organisation_id = je.organisation_id AND pr.id = je.posting_request_id
            WHERE je.organisation_id = {0}
              AND je.posting_date BETWEEN {1} AND {2}
              AND pr.source_module = 'lending'
              AND NOT EXISTS (
                  SELECT 1
                  FROM public.loan_movement lm
                  WHERE lm.organisation_id = je.organisation_id
                    AND lm.journal_entry_id = je.id
              )
              AND NOT EXISTS (
                  SELECT 1
                  FROM public.loan_accrual_run ar
                  WHERE ar.organisation_id = je.organisation_id
                    AND ar.journal_entry_id = je.id
              )
            """
    }
}
