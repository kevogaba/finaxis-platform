package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.ModuleLedgerProof
import com.finaxis.platform.accounting.SubledgerAggregate
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.SubledgerProofQuery
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.lending.application.accounts.LoanLedgerPosting
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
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

/** The proof of the interest that was earned and is not paid. */
@Component
class LoanInterestProof(
    dsl: DSLContext,
) : LoanProof(
        dsl,
        ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE,
        LOAN_MOVEMENT.INTEREST,
    ) {
    override val providerName = "loan-interest"

    override fun wrong(): Condition =
        LOAN_BALANCE.INTEREST_ACCRUED.isDistinctFrom(
            moved(
                LOAN_MOVEMENT.INTEREST.plus(
                    DSL.coalesce(LOAN_MOVEMENT.INTEREST_ADJUSTMENT, BigDecimal.ZERO),
                ),
            ),
        )
}

/**
 * Proves the fees and penalties that members owe (#609, ADR 0069 N9). Many products and modules may
 * share that account, so no control account reconciles it. Every journal of a loan movement must
 * put there exactly what its movements say, and every journal of lending must have a movement. The
 * query is `docs/operations/sql/loan-positions.sql`, which names what this counts.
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
            """
    }
}
