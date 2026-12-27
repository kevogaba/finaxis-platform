package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.jooq.tables.references.MEMBER_PAYOUT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.MemberHolding
import com.finaxis.platform.member.MemberHoldingEntry
import com.finaxis.platform.member.MemberHoldings
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.payout.MemberPayoutAccount
import com.finaxis.platform.payments.application.payout.MemberPayoutAccountStore
import com.finaxis.platform.payments.application.payout.Payout
import com.finaxis.platform.payments.domain.MemberPayoutAccountStatus
import com.finaxis.platform.payments.domain.PaymentAmounts
import com.finaxis.platform.payments.domain.PayoutStatus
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
 * A member's payouts and payout accounts for the access export, and the erasure of where they were
 * paid (#572, ADR 0067 M4). Amounts and dates are financial records and stay.
 */
@Component
class JooqPayoutPersonalData(
    private val dsl: DSLContext,
    private val accounts: MemberPayoutAccountStore,
    private val tenants: PaymentTenantLookup,
) : MemberHoldings,
    MemberDataEraser {
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding> {
        val payouts =
            dsl
                .selectFrom(PAYOUT_INSTRUCTION)
                .where(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(organisationId))
                .and(PAYOUT_INSTRUCTION.MEMBER_ID.eq(memberId))
                .orderBy(PAYOUT_INSTRUCTION.PROPOSED_AT, PAYOUT_INSTRUCTION.ID)
                .fetch { it.toPayout() }
                .map(::holding)
        val currency = checkNotNull(tenants.functionalCurrency(organisationId))
        return payouts +
            dsl
                .selectFrom(MEMBER_PAYOUT_ACCOUNT)
                .where(MEMBER_PAYOUT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(MEMBER_PAYOUT_ACCOUNT.MEMBER_ID.eq(memberId))
                .orderBy(MEMBER_PAYOUT_ACCOUNT.PROPOSED_AT, MEMBER_PAYOUT_ACCOUNT.ID)
                .fetch { it.toPayoutAccount() }
                .map { holding(it, currency) }
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        endAccounts(organisationId, memberId, actorId)
        dsl
            .update(MEMBER_PAYOUT_ACCOUNT)
            .set(MEMBER_PAYOUT_ACCOUNT.BENEFICIARY_ENC, null as String?)
            .set(MEMBER_PAYOUT_ACCOUNT.ACCOUNT_MASKED, ERASED)
            .set(
                MEMBER_PAYOUT_ACCOUNT.DECISION_REASON,
                DSL
                    .`when`(MEMBER_PAYOUT_ACCOUNT.DECISION_REASON.isNotNull, ERASED)
                    .otherwise(MEMBER_PAYOUT_ACCOUNT.DECISION_REASON),
            ).set(MEMBER_PAYOUT_ACCOUNT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(MEMBER_PAYOUT_ACCOUNT.UPDATED_BY, actorId)
            .set(MEMBER_PAYOUT_ACCOUNT.ROW_VERSION, MEMBER_PAYOUT_ACCOUNT.ROW_VERSION.plus(1))
            .where(MEMBER_PAYOUT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_PAYOUT_ACCOUNT.MEMBER_ID.eq(memberId))
            .execute()
        dsl
            .update(PAYOUT_INSTRUCTION)
            .set(PAYOUT_INSTRUCTION.BENEFICIARY_ENC, null as String?)
            .set(
                PAYOUT_INSTRUCTION.DECISION_REASON,
                DSL
                    .`when`(PAYOUT_INSTRUCTION.DECISION_REASON.isNotNull, ERASED)
                    .otherwise(PAYOUT_INSTRUCTION.DECISION_REASON),
            ).set(PAYOUT_INSTRUCTION.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(PAYOUT_INSTRUCTION.UPDATED_BY, actorId)
            .set(PAYOUT_INSTRUCTION.ROW_VERSION, PAYOUT_INSTRUCTION.ROW_VERSION.plus(1))
            .where(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(organisationId))
            .and(PAYOUT_INSTRUCTION.MEMBER_ID.eq(memberId))
            .and(PAYOUT_INSTRUCTION.STATUS.`in`(OVER))
            .execute()
    }

    /** Ends what is in use; a member who left has no proposal waiting. */
    private fun endAccounts(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    ) {
        dsl
            .selectFrom(MEMBER_PAYOUT_ACCOUNT)
            .where(MEMBER_PAYOUT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(MEMBER_PAYOUT_ACCOUNT.MEMBER_ID.eq(memberId))
            .and(MEMBER_PAYOUT_ACCOUNT.STATUS.eq(MemberPayoutAccountStatus.APPROVED.name))
            .forUpdate()
            .fetch { it.toPayoutAccount() }
            .forEach { accounts.end(it, actorId) }
    }

    private fun holding(payout: Payout): MemberHolding {
        val amount = PaymentAmounts.atMinorUnit(payout.amount, payout.currencyCode)
        return MemberHolding(
            kind = "PAYOUT",
            accountNumber = payout.number,
            openedOn = payout.requestedAt.day(),
            closedOn = null,
            currencyCode = payout.currencyCode,
            balance = if (payout.status.isFinal) amount - amount else amount,
            entries =
                listOf(
                    MemberHoldingEntry(
                        payout.requestedAt.day(),
                        payout.status.name,
                        amount,
                        payout.decisionReason,
                    ),
                ),
            notes = emptyList(),
        )
    }

    /** The member's own details in full: the export answers their request for them. */
    private fun holding(
        account: MemberPayoutAccount,
        currencyCode: String,
    ): MemberHolding {
        val beneficiary = accounts.beneficiaryOf(account)
        return MemberHolding(
            kind =
                when (account.channel) {
                    PayoutChannel.MOBILE_MONEY -> "MOBILE_MONEY_PAYOUT_ACCOUNT"
                    else -> "BANK_PAYOUT_ACCOUNT"
                },
            accountNumber = beneficiary?.account ?: account.accountMasked,
            openedOn = account.proposedAt.day(),
            closedOn = account.endedAt?.day(),
            currencyCode = currencyCode,
            balance = PaymentAmounts.atMinorUnit(BigDecimal.ZERO, currencyCode),
            entries = emptyList(),
            notes =
                listOfNotNull(
                    beneficiary?.holderName,
                    beneficiary?.bankCode,
                    beneficiary?.branchCode,
                    account.decision?.reason,
                ),
        )
    }

    private fun Instant.day(): LocalDate = atOffset(ZoneOffset.UTC).toLocalDate()

    private companion object {
        const val ERASED = "[erased]"

        /** The states of a payout after which nothing more happens to it. */
        val OVER = PayoutStatus.entries.filter { it.isFinal }.map { it.name }
    }
}
