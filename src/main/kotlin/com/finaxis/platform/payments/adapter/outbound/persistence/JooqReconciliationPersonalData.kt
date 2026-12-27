package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.RECONCILIATION_EXCEPTION
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldings
import com.finaxis.platform.payments.domain.PaymentAmounts
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Record
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/**
 * What was written when an exception about a member's receipt or payout was settled, for the access
 * export, and the erasure of it (#579). Such an exception is no holding of the member, so its
 * balance here is nothing.
 */
@Component
class JooqReconciliationPersonalData(
    private val dsl: DSLContext,
) : MemberHoldings,
    MemberDataEraser {
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> =
        dsl
            .select(
                RECONCILIATION_EXCEPTION.ID,
                RECONCILIATION_EXCEPTION.OPENED_ON,
                RECONCILIATION_EXCEPTION.RESOLVED_AT,
                RECONCILIATION_EXCEPTION.RESOLUTION_NOTE,
                SETTLEMENT_ACCOUNT.CURRENCY_CODE,
            ).from(RECONCILIATION_EXCEPTION)
            .join(SETTLEMENT_ACCOUNT)
            .on(SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(RECONCILIATION_EXCEPTION.ORGANISATION_ID))
            .and(SETTLEMENT_ACCOUNT.ID.eq(RECONCILIATION_EXCEPTION.SETTLEMENT_ACCOUNT_ID))
            .where(notesOn(organisationId, memberId, aloneIn(memberId)))
            .orderBy(RECONCILIATION_EXCEPTION.ID)
            .fetch { it.toHolding() }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        dsl
            .update(RECONCILIATION_EXCEPTION)
            .set(RECONCILIATION_EXCEPTION.RESOLUTION_NOTE, "[erased]")
            .set(RECONCILIATION_EXCEPTION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(RECONCILIATION_EXCEPTION.UPDATED_BY, actorId)
            .set(
                RECONCILIATION_EXCEPTION.ROW_VERSION,
                RECONCILIATION_EXCEPTION.ROW_VERSION.plus(1),
            ).where(notesOn(organisationId, memberId))
            .execute()
    }

    /** Every payout of the same file is to [memberId]; a note on another may name somebody else. */
    private fun aloneIn(memberId: UUID): Condition {
        val others = PAYOUT_INSTRUCTION.`as`("others")
        return DSL.notExists(
            DSL
                .selectOne()
                .from(others)
                .where(others.ORGANISATION_ID.eq(PAYOUT_INSTRUCTION.ORGANISATION_ID))
                .and(others.PAYOUT_BATCH_ID.eq(PAYOUT_INSTRUCTION.PAYOUT_BATCH_ID))
                .and(others.MEMBER_ID.ne(memberId)),
        )
    }

    /**
     * Exceptions with a note, about the member's record or about a line that shows one, or shows a
     * file with a payout to them for which [ofFile] holds.
     */
    private fun notesOn(
        organisationId: UUID,
        memberId: UUID,
        ofFile: Condition = DSL.noCondition(),
    ): Condition {
        val namedWhenNoted = ReceiptNaming.namedAt(RECONCILIATION_EXCEPTION.RESOLVED_AT)
        val receipts =
            DSL
                .select(RECEIPT.ID)
                .from(RECEIPT)
                .where(RECEIPT.ORGANISATION_ID.eq(organisationId))
                .and(namedWhenNoted.eq(memberId))
        val payouts =
            DSL
                .select(PAYOUT_INSTRUCTION.ID)
                .from(PAYOUT_INSTRUCTION)
                .where(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(organisationId))
                .and(PAYOUT_INSTRUCTION.MEMBER_ID.eq(memberId))
        val files =
            DSL
                .select(PAYOUT_INSTRUCTION.PAYOUT_BATCH_ID)
                .from(PAYOUT_INSTRUCTION)
                .where(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(organisationId))
                .and(PAYOUT_INSTRUCTION.MEMBER_ID.eq(memberId))
                .and(ofFile)
        val lines =
            DSL
                .select(STATEMENT_LINE.ID)
                .from(STATEMENT_LINE)
                .where(STATEMENT_LINE.ORGANISATION_ID.eq(organisationId))
                .and(
                    STATEMENT_LINE.RECEIPT_ID
                        .`in`(receipts)
                        .or(STATEMENT_LINE.PAYOUT_INSTRUCTION_ID.`in`(payouts))
                        .or(STATEMENT_LINE.PAYOUT_BATCH_ID.`in`(files)),
                )
        return RECONCILIATION_EXCEPTION.ORGANISATION_ID
            .eq(organisationId)
            .and(RECONCILIATION_EXCEPTION.RESOLUTION_NOTE.isNotNull)
            .and(
                RECONCILIATION_EXCEPTION.RECEIPT_ID
                    .`in`(receipts)
                    .or(RECONCILIATION_EXCEPTION.PAYOUT_INSTRUCTION_ID.`in`(payouts))
                    .or(RECONCILIATION_EXCEPTION.STATEMENT_LINE_ID.`in`(lines)),
            )
    }

    private fun Record.toHolding(): MemberHolding {
        val currency = checkNotNull(get(SETTLEMENT_ACCOUNT.CURRENCY_CODE))
        return MemberHolding(
            kind = "RECONCILIATION",
            accountNumber = get(RECONCILIATION_EXCEPTION.ID).toString(),
            openedOn = checkNotNull(get(RECONCILIATION_EXCEPTION.OPENED_ON)),
            closedOn = get(RECONCILIATION_EXCEPTION.RESOLVED_AT)?.toLocalDate(),
            currencyCode = currency,
            balance = PaymentAmounts.atMinorUnit(BigDecimal.ZERO, currency),
            entries = emptyList(),
            notes = listOf(checkNotNull(get(RECONCILIATION_EXCEPTION.RESOLUTION_NOTE))),
        )
    }
}
