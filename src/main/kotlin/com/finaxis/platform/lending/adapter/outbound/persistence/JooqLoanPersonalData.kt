package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanAccountRecord
import com.finaxis.platform.jooq.tables.records.LoanBalanceRecord
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_ADJUSTMENT
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldingEntry
import com.finaxis.platform.member.MemberHoldings
import org.jooq.DSLContext
import org.jooq.Record2
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The loans of a member, for the access export (#609, ADR 0069 N18). An entry's amount is what it
 * did to the whole debt, as posted. Its notes are why part of it was to be waived (#614).
 */
@Component
class JooqLoanPersonalData(
    private val dsl: DSLContext,
) : MemberHoldings {
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> {
        val loans =
            dsl
                .selectLoans()
                .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(LOAN_ACCOUNT.MEMBER_ID.eq(memberId))
                .orderBy(LOAN_ACCOUNT.DISBURSED_ON, LOAN_ACCOUNT.ID)
                .fetch { row: Record2<LoanAccountRecord, LoanBalanceRecord> -> toLoanAccount(row) }
        val entries = entriesOf(organisationId, loans.map(LoanAccount::id))
        val notes = notesOf(organisationId, loans.map(LoanAccount::id))
        return loans.map { loan ->
            MemberHolding(
                kind = "LOAN",
                accountNumber = loan.loanNumber,
                openedOn = loan.terms.disbursedOn,
                closedOn = loan.closedOn,
                currencyCode = loan.currencyCode,
                balance = loan.position.owed.total,
                entries = entries[loan.id].orEmpty(),
                notes = notes[loan.id].orEmpty(),
            )
        }
    }

    private fun notesOf(
        organisationId: UUID,
        loans: List<UUID>,
    ): Map<UUID, List<String>> =
        dsl
            .selectFrom(LOAN_ADJUSTMENT)
            .where(LOAN_ADJUSTMENT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_ADJUSTMENT.LOAN_ACCOUNT_ID.`in`(loans))
            .orderBy(LOAN_ADJUSTMENT.ID)
            .fetch()
            .groupBy({ checkNotNull(it.loanAccountId) }) {
                listOfNotNull(it.requestReason, it.decisionReason)
            }.mapValues { it.value.flatten() }

    private fun entriesOf(
        organisationId: UUID,
        loans: List<UUID>,
    ): Map<UUID, List<MemberHoldingEntry>> =
        dsl
            .selectFrom(LOAN_MOVEMENT)
            .where(LOAN_MOVEMENT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_MOVEMENT.LOAN_ACCOUNT_ID.`in`(loans))
            .orderBy(LOAN_MOVEMENT.VALUE_DATE, LOAN_MOVEMENT.ID)
            .fetch(::toLoanMovement)
            .groupBy({ it.loanId }) {
                MemberHoldingEntry(it.valueDate, it.type.name, it.parts.total, reason = null)
            }
}
