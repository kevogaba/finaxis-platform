package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.TELLER_APPROVAL
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldings
import com.finaxis.platform.payments.domain.PaymentAmounts
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * Why a member's cash above a teller's limit was refused, for the access export, and the erasure
 * of that text (#578). What was allowed is a receipt or a payout, which say so themselves, so the
 * balance here is nothing.
 */
@Component
class JooqTellerPersonalData(
    private val dsl: DSLContext,
) : MemberHoldings,
    MemberDataEraser {
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> =
        dsl
            .selectFrom(TELLER_APPROVAL)
            .where(TELLER_APPROVAL.ORGANISATION_ID.eq(organisationId))
            .and(TELLER_APPROVAL.MEMBER_ID.eq(memberId))
            .and(TELLER_APPROVAL.DECISION_REASON.isNotNull)
            .orderBy(TELLER_APPROVAL.PROPOSED_AT, TELLER_APPROVAL.ID)
            .fetch {
                val currency = checkNotNull(it.currencyCode)
                MemberHolding(
                    kind = "TELLER_APPROVAL",
                    accountNumber = checkNotNull(it.id).toString(),
                    openedOn = checkNotNull(it.proposedAt).toInstant().day(),
                    closedOn = it.decidedAt?.toInstant()?.day(),
                    currencyCode = currency,
                    balance = PaymentAmounts.atMinorUnit(BigDecimal.ZERO, currency),
                    entries = emptyList(),
                    notes = listOfNotNull(it.decisionReason),
                )
            }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        dsl
            .update(TELLER_APPROVAL)
            .set(TELLER_APPROVAL.DECISION_REASON, ERASED)
            .set(TELLER_APPROVAL.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(TELLER_APPROVAL.UPDATED_BY, actorId)
            .set(TELLER_APPROVAL.ROW_VERSION, TELLER_APPROVAL.ROW_VERSION.plus(1))
            .where(TELLER_APPROVAL.ORGANISATION_ID.eq(organisationId))
            .and(TELLER_APPROVAL.MEMBER_ID.eq(memberId))
            .and(TELLER_APPROVAL.DECISION_REASON.isNotNull)
            .execute()
    }

    private fun Instant.day(): LocalDate = atOffset(ZoneOffset.UTC).toLocalDate()

    private companion object {
        const val ERASED = "[erased]"
    }
}
