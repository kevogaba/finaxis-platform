package com.finaxis.platform.creditrisk.application.guarantee

import com.finaxis.platform.creditrisk.domain.GuaranteeStatus
import com.finaxis.platform.lending.LoanSecurity
import com.finaxis.platform.lending.SecuredCredit
import com.finaxis.platform.lending.SecurityAsk
import com.finaxis.platform.lending.SecurityKind
import com.finaxis.platform.member.GuarantorEligibility
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/**
 * Answers `lending` for the members who guarantee a loan (#625, ADR 0070 N2). Only who agreed
 * counts; their money is held from the acceptance of the offer until the loan is over.
 */
@Component
class GuarantorSecurity(
    private val store: GuaranteeStore,
    private val consents: GuaranteeConsents,
    private val money: GuarantorMoney,
    private val eligibility: GuarantorEligibility,
    private val holds: GuaranteeHolds,
) : LoanSecurity {
    override val kind = SecurityKind.GUARANTORS

    override fun missing(ask: SecurityAsk): Set<String> {
        val agreed = agreed(SecuredCredit(ask.organisationId, ask.applicationId, loanId = null))
        val waiting = agreed.filter { one -> one.status == GuaranteeStatus.REQUESTED }
        return setOfNotNull(
            GUARANTEED_TOO_LITTLE.takeIf { agreed.sumOf { one -> one.terms.amount } < ask.amount },
            GUARANTOR_NOT_ELIGIBLE.takeUnless {
                waiting.all { one ->
                    eligibility.check(ask.organisationId, one.terms.guarantorId)?.eligible == true
                }
            },
            GUARANTOR_MONEY_TOO_LOW.takeUnless {
                waiting.all { one -> money.covers(ask.organisationId, one.terms) }
            },
        )
    }

    override fun membersBehind(credit: SecuredCredit): Set<UUID> =
        store.liveOf(credit).mapTo(mutableSetOf()) { it.terms.guarantorId }

    override fun creditsOf(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Set<SecuredCredit> =
        store.liveBy(organisationId, memberIds).mapTo(mutableSetOf()) { it.credit }

    override fun accepted(
        organisationId: UUID,
        applicationId: UUID,
        principal: BigDecimal,
        actorId: UUID,
    ) {
        val asked =
            store
                .liveOf(SecuredCredit(organisationId, applicationId, loanId = null), true)
                .filter { it.status == GuaranteeStatus.REQUESTED }
        val (agreed, silent) = asked.partition(consents::given)
        silent.forEach { holds.end(it, actorId) }
        holds.lockAccounts(agreed)
        holds.place(agreed.map { GuaranteeActivation(it, principal) }, actorId)
    }

    override fun opened(
        organisationId: UUID,
        applicationId: UUID,
        loanId: UUID,
        actorId: UUID,
    ) = store
        .liveOf(SecuredCredit(organisationId, applicationId, loanId = null), true)
        .forEach { store.update(it.copy(credit = it.credit.copy(loanId = loanId)), actorId) }

    override fun ended(
        organisationId: UUID,
        applicationId: UUID,
        actorId: UUID,
    ) {
        val live = store.liveOf(SecuredCredit(organisationId, applicationId, loanId = null), true)
        holds.lockAccounts(
            activations = emptyList(),
            ending = live.filter { it.status == GuaranteeStatus.ACTIVE },
        )
        live.forEach { holds.end(it, actorId) }
    }

    private fun agreed(credit: SecuredCredit): List<Guarantee> =
        store.liveOf(credit).filter {
            it.status == GuaranteeStatus.ACTIVE || consents.given(it)
        }

    /** Why the security is not there. */
    companion object {
        /** The guarantors who agreed stand for less than is asked. */
        const val GUARANTEED_TOO_LITTLE = "GUARANTEED_TOO_LITTLE"

        /** A guarantor who agreed has less free money than they stand for. */
        const val GUARANTOR_MONEY_TOO_LOW = "GUARANTOR_MONEY_TOO_LOW"

        /** A guarantor who agreed may not guarantee at present. */
        const val GUARANTOR_NOT_ELIGIBLE = "GUARANTOR_NOT_ELIGIBLE"
    }
}
