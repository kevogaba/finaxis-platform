package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
import com.finaxis.platform.jooq.tables.references.SUSPENSE_RESOLUTION
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldings
import com.finaxis.platform.payments.application.suspense.SuspenseItem
import com.finaxis.platform.payments.domain.PaymentAmounts
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/**
 * What was said to be a member's unidentified money, for the access export, and the erasure of the
 * reasons typed on it (#577). Amounts and dates are financial records and stay. An item is no
 * holding of the member: their receipt shows what it paid, so its balance here is nothing.
 */
@Component
class JooqSuspensePersonalData(
    private val dsl: DSLContext,
) : MemberHoldings,
    MemberDataEraser {
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> =
        dsl
            .select(SUSPENSE_ITEM, SUSPENSE_RESOLUTION)
            .from(SUSPENSE_RESOLUTION)
            .join(SUSPENSE_ITEM)
            .on(SUSPENSE_ITEM.ORGANISATION_ID.eq(SUSPENSE_RESOLUTION.ORGANISATION_ID))
            .and(SUSPENSE_ITEM.ID.eq(SUSPENSE_RESOLUTION.SUSPENSE_ITEM_ID))
            .where(SUSPENSE_RESOLUTION.ORGANISATION_ID.eq(organisationId))
            .and(SUSPENSE_RESOLUTION.MEMBER_ID.eq(memberId))
            .orderBy(SUSPENSE_RESOLUTION.PROPOSED_AT, SUSPENSE_RESOLUTION.ID)
            .fetch {
                val said = it.value2().toResolution()
                holding(it.value1().toItem(), listOfNotNull(said.claim.reason, said.decisionReason))
            }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        dsl
            .update(SUSPENSE_RESOLUTION)
            .set(SUSPENSE_RESOLUTION.REQUEST_REASON, ERASED)
            .set(
                SUSPENSE_RESOLUTION.DECISION_REASON,
                DSL
                    .`when`(SUSPENSE_RESOLUTION.DECISION_REASON.isNotNull, ERASED)
                    .otherwise(SUSPENSE_RESOLUTION.DECISION_REASON),
            ).set(SUSPENSE_RESOLUTION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(SUSPENSE_RESOLUTION.UPDATED_BY, actorId)
            .set(SUSPENSE_RESOLUTION.ROW_VERSION, SUSPENSE_RESOLUTION.ROW_VERSION.plus(1))
            .where(SUSPENSE_RESOLUTION.ORGANISATION_ID.eq(organisationId))
            .and(SUSPENSE_RESOLUTION.MEMBER_ID.eq(memberId))
            .execute()
    }

    private fun holding(
        item: SuspenseItem,
        reasons: List<String>,
    ) = MemberHolding(
        kind = "SUSPENSE",
        accountNumber = item.receiptId.toString(),
        openedOn = item.openedOn,
        closedOn = item.closedOn,
        currencyCode = item.currencyCode,
        balance = PaymentAmounts.atMinorUnit(BigDecimal.ZERO, item.currencyCode),
        entries = emptyList(),
        notes = reasons,
    )

    private companion object {
        const val ERASED = "[erased]"
    }
}
