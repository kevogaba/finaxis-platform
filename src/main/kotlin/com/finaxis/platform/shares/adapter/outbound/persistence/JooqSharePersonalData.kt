package com.finaxis.platform.shares.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_REVERSAL
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldingEntry
import com.finaxis.platform.member.MemberHoldings
import com.finaxis.platform.shares.application.account.ShareAccount
import com.finaxis.platform.shares.domain.ShareAmounts
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * A member's shares for the access export, and the erasure of what was typed about them (ADR 0064
 * S18). Amounts and dates are financial records and stay; only the reasons are overwritten.
 */
@Component
class JooqSharePersonalData(
    private val dsl: DSLContext,
) : MemberHoldings,
    MemberDataEraser {
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> =
        dsl
            .selectAccounts(organisationId, SHARE_ACCOUNT.MEMBER_ID.eq(memberId))
            .orderBy(SHARE_ACCOUNT.OPENED_ON, SHARE_ACCOUNT.ID)
            .fetch { it.toShareAccount() }
            .map(::holding)

    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        val accounts =
            dsl
                .select(SHARE_ACCOUNT.ID)
                .from(SHARE_ACCOUNT)
                .where(SHARE_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(SHARE_ACCOUNT.MEMBER_ID.eq(memberId))
        val movements =
            SHARE_MOVEMENT.ORGANISATION_ID
                .eq(organisationId)
                .and(SHARE_MOVEMENT.SHARE_ACCOUNT_ID.`in`(accounts))
        dsl
            .update(SHARE_MOVEMENT)
            .set(SHARE_MOVEMENT.REASON, ERASED_REASON)
            .where(movements)
            .and(SHARE_MOVEMENT.REASON.isNotNull)
            .execute()
        dsl
            .update(SHARE_REVERSAL)
            .set(SHARE_REVERSAL.REQUEST_REASON, ERASED_REASON)
            .set(
                SHARE_REVERSAL.DECISION_REASON,
                DSL
                    .`when`(SHARE_REVERSAL.DECISION_REASON.isNotNull, ERASED_REASON)
                    .otherwise(SHARE_REVERSAL.DECISION_REASON),
            ).set(SHARE_REVERSAL.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(SHARE_REVERSAL.UPDATED_BY, actorId)
            .set(SHARE_REVERSAL.ROW_VERSION, SHARE_REVERSAL.ROW_VERSION.plus(1))
            .where(SHARE_REVERSAL.ORGANISATION_ID.eq(organisationId))
            .and(
                SHARE_REVERSAL.SHARE_MOVEMENT_ID.`in`(
                    dsl.select(SHARE_MOVEMENT.ID).from(SHARE_MOVEMENT).where(movements),
                ),
            ).execute()
    }

    private fun holding(account: ShareAccount) =
        MemberHolding(
            kind = "SHARES",
            accountNumber = account.accountNumber,
            openedOn = account.openedOn,
            closedOn = account.closedOn,
            currencyCode = account.currencyCode,
            balance = ShareAmounts.atMinorUnit(account.paidAmount, account.currencyCode),
            entries = entries(account),
            notes = notes(account),
        )

    private fun entries(account: ShareAccount): List<MemberHoldingEntry> =
        dsl
            .selectMovements(
                account.organisationId,
                SHARE_MOVEMENT.SHARE_ACCOUNT_ID.eq(account.id),
            ).orderBy(SHARE_MOVEMENT.VALUE_DATE, SHARE_MOVEMENT.ID)
            .fetch { toShareMovement(it.value1(), it.value2()) }
            .map {
                MemberHoldingEntry(
                    it.valueDate,
                    it.type.name,
                    ShareAmounts.atMinorUnit(it.amount, account.currencyCode),
                    it.reason,
                )
            }

    private fun notes(account: ShareAccount): List<String> =
        dsl
            .selectReversals(account.organisationId, SHARE_ACCOUNT.ID.eq(account.id))
            .orderBy(SHARE_REVERSAL.PROPOSED_AT, SHARE_REVERSAL.ID)
            .fetch { it.toShareReversal() }
            .flatMap { listOfNotNull(it.requestReason, it.decisionReason) }

    private companion object {
        const val ERASED_REASON = "[erased]"
    }
}
