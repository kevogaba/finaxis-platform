package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.CHEQUE
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldings
import com.finaxis.platform.payments.application.cheque.Cheque
import com.finaxis.platform.payments.application.cheque.ChequeStore
import com.finaxis.platform.payments.domain.ChequeDirection
import com.finaxis.platform.payments.domain.PaymentAmounts
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.ZoneOffset
import java.util.UUID

/**
 * The cheques a member paid with for the access export, and the erasure of who drew them (#580).
 * The numbers, dates and amounts of cheques are financial records and stay.
 */
@Component
class JooqChequePersonalData(
    private val dsl: DSLContext,
    private val cheques: ChequeStore,
) : MemberHoldings,
    MemberDataEraser {
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> =
        dsl
            .select(CHEQUE.ID)
            .from(CHEQUE)
            .where(CHEQUE.ORGANISATION_ID.eq(organisationId))
            .and(CHEQUE.DIRECTION.eq(ChequeDirection.IN.name))
            .and(CHEQUE.RECEIPT_ID.`in`(receiptsOf(organisationId, memberId)))
            .orderBy(CHEQUE.CREATED_AT, CHEQUE.ID)
            .fetch { checkNotNull(it.value1()) }
            .map { holding(checkNotNull(cheques.find(organisationId, it))) }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        dsl
            .update(CHEQUE)
            .set(CHEQUE.DRAWER_ENC, null as String?)
            .set(CHEQUE.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(CHEQUE.UPDATED_BY, actorId)
            .set(CHEQUE.ROW_VERSION, CHEQUE.ROW_VERSION.plus(1))
            .where(CHEQUE.ORGANISATION_ID.eq(organisationId))
            .and(CHEQUE.RECEIPT_ID.`in`(receiptsOf(organisationId, memberId)))
            .and(CHEQUE.DRAWER_ENC.isNotNull)
            .execute()
    }

    /** One cheque. Its balance is what the member still owes for it. */
    private fun holding(cheque: Cheque): MemberHolding {
        val owed = cheque.bounce?.let { it.fee?.minus(it.feePaid) } ?: BigDecimal.ZERO
        return MemberHolding(
            kind = "CHEQUE",
            accountNumber = cheque.number,
            openedOn = cheque.recordedAt.atOffset(ZoneOffset.UTC).toLocalDate(),
            closedOn = cheque.settledOn,
            currencyCode = cheque.subject.currencyCode,
            balance = PaymentAmounts.atMinorUnit(owed, cheque.subject.currencyCode),
            entries = emptyList(),
            notes = listOfNotNull(cheque.status.name, cheques.drawerOf(cheque)),
        )
    }

    /**
     * The receipts of the cheques the member handed in. The money of one may be somebody else's
     * by now; who drew the paper still says something of whoever brought it.
     */
    private fun receiptsOf(
        organisationId: UUID,
        memberId: UUID,
    ) = DSL
        .select(RECEIPT.ID)
        .from(RECEIPT)
        .where(RECEIPT.ORGANISATION_ID.eq(organisationId))
        .and(ReceiptNaming.namedAt(CHEQUE.CREATED_AT).eq(memberId))
}
