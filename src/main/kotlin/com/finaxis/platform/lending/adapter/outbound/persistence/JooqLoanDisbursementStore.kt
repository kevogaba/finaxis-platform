package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanDisbursementRecord
import com.finaxis.platform.jooq.tables.references.LOAN_DISBURSEMENT
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.payout.DisbursedAmounts
import com.finaxis.platform.lending.application.payout.LoanDisbursement
import com.finaxis.platform.lending.application.payout.LoanDisbursementStore
import com.finaxis.platform.lending.application.payout.NewLoanDisbursement
import com.finaxis.platform.lending.application.payout.PayoutRoute
import com.finaxis.platform.lending.domain.LoanDisbursementStatus
import com.finaxis.platform.lending.domain.LoanPayoutChannel
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** `loan_disbursement` (`V142`), always within one tenant. */
@Component
class JooqLoanDisbursementStore(
    private val dsl: DSLContext,
) : LoanDisbursementStore {
    override fun insert(
        loan: LoanAccount,
        new: NewLoanDisbursement,
    ): LoanDisbursement {
        val now = OffsetDateTime.now()
        val row = dsl.newRecord(LOAN_DISBURSEMENT)
        row.id = new.id
        row.organisationId = loan.organisationId
        row.loanAccountId = loan.id
        // The caller holds the loan's balance, so nobody else counts now.
        row.trancheNumber = (dsl.fetchCount(LOAN_DISBURSEMENT, of(loan)) + 1).toShort()
        row.grossAmount = new.amounts.gross
        row.chargesAmount = new.amounts.charges
        row.clearedAmount = new.amounts.cleared
        row.netAmount = new.amounts.net
        row.channel = new.route?.channel?.name
        row.depositAccountId = new.route?.depositAccountId
        row.payoutId = new.route?.payoutId
        row.authorisedBy = new.authorisedBy
        row.status = LoanDisbursementStatus.PAID.name
        row.createdAt = now
        row.createdBy = new.authorisedBy
        row.updatedAt = now
        row.updatedBy = new.authorisedBy
        row.insert()
        return toDisbursement(row)
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
    ): LoanDisbursement? =
        dsl
            .selectFrom(LOAN_DISBURSEMENT)
            .where(LOAN_DISBURSEMENT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_DISBURSEMENT.ID.eq(id))
            .fetchOne(::toDisbursement)

    override fun standing(loan: LoanAccount): List<LoanDisbursement> =
        dsl
            .selectFrom(LOAN_DISBURSEMENT)
            .where(of(loan))
            .and(LOAN_DISBURSEMENT.STATUS.eq(LoanDisbursementStatus.PAID.name))
            .orderBy(LOAN_DISBURSEMENT.TRANCHE_NUMBER)
            .fetch(::toDisbursement)

    override fun markReturned(
        disbursement: LoanDisbursement,
        today: LocalDate,
        actorId: UUID,
    ) {
        val updated =
            dsl
                .update(LOAN_DISBURSEMENT)
                .set(LOAN_DISBURSEMENT.STATUS, LoanDisbursementStatus.RETURNED.name)
                .set(LOAN_DISBURSEMENT.RETURNED_ON, today)
                .set(LOAN_DISBURSEMENT.UPDATED_AT, DSL.currentOffsetDateTime())
                .set(LOAN_DISBURSEMENT.UPDATED_BY, actorId)
                .set(LOAN_DISBURSEMENT.ROW_VERSION, LOAN_DISBURSEMENT.ROW_VERSION.plus(1))
                .where(LOAN_DISBURSEMENT.ORGANISATION_ID.eq(disbursement.organisationId))
                .and(LOAN_DISBURSEMENT.ID.eq(disbursement.id))
                .and(LOAN_DISBURSEMENT.STATUS.eq(LoanDisbursementStatus.PAID.name))
                .execute()
        check(updated == 1) { "The payout was returned before." }
    }

    override fun list(
        loan: LoanAccount,
        page: Int,
        size: Int,
    ): LendingPage<LoanDisbursement> =
        LendingPage(
            items =
                dsl
                    .selectFrom(LOAN_DISBURSEMENT)
                    .where(of(loan))
                    .orderBy(LOAN_DISBURSEMENT.TRANCHE_NUMBER.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch(::toDisbursement),
            totalItems = dsl.fetchCount(LOAN_DISBURSEMENT, of(loan)).toLong(),
        )

    private fun of(loan: LoanAccount): Condition =
        LOAN_DISBURSEMENT.ORGANISATION_ID
            .eq(loan.organisationId)
            .and(LOAN_DISBURSEMENT.LOAN_ACCOUNT_ID.eq(loan.id))

    private fun toDisbursement(row: LoanDisbursementRecord) =
        LoanDisbursement(
            id = checkNotNull(row.id),
            organisationId = checkNotNull(row.organisationId),
            loanId = checkNotNull(row.loanAccountId),
            tranche = checkNotNull(row.trancheNumber).toInt(),
            amounts =
                DisbursedAmounts(
                    gross = checkNotNull(row.grossAmount),
                    charges = checkNotNull(row.chargesAmount),
                    cleared = checkNotNull(row.clearedAmount),
                ),
            route =
                row.channel?.let {
                    PayoutRoute(
                        LoanPayoutChannel.valueOf(it),
                        row.depositAccountId,
                        row.payoutId,
                    )
                },
            authorisedBy = checkNotNull(row.authorisedBy),
            status = LoanDisbursementStatus.valueOf(checkNotNull(row.status)),
            returnedOn = row.returnedOn,
            createdAt = checkNotNull(row.createdAt).toInstant(),
        )
}
