package com.finaxis.platform.creditrisk.application.guarantee

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.creditrisk.application.CreditRiskErrors
import com.finaxis.platform.creditrisk.application.conflict
import com.finaxis.platform.creditrisk.application.invalid
import com.finaxis.platform.creditrisk.application.query.CreditRiskActor
import com.finaxis.platform.creditrisk.domain.GuaranteeAmounts
import com.finaxis.platform.lending.SecuredCredit
import com.finaxis.platform.member.AcknowledgementPurpose
import com.finaxis.platform.member.GuarantorEligibility
import com.finaxis.platform.member.MemberAcknowledgements
import com.finaxis.platform.member.MemberMandates
import com.finaxis.platform.member.RequestAcknowledgement
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration

/** Asks a member to guarantee a loan and writes the guarantee down, for whoever may ask. */
@Component
class GuaranteeRequests(
    private val store: GuaranteeStore,
    private val money: GuarantorMoney,
    private val eligibility: GuarantorEligibility,
    private val mandates: MemberMandates,
    private val acknowledgements: MemberAcknowledgements,
    private val clock: Clock,
) {
    /**
     * Asks the guarantor of [terms] to stand for [credit]. The member is locked first; then
     * [lockLoan] locks the loan and judges it again.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun ask(
        actor: CreditRiskActor,
        credit: SecuredCredit,
        terms: GuaranteeTerms,
        lockLoan: () -> Unit,
    ): Guarantee {
        requireTerms(actor, terms)
        // The consent names the guarantee, so the id is needed before the row is.
        val id = uuidV7()
        val question =
            acknowledgements.request(
                RequestAcknowledgement(
                    organisationId = actor.organisationId,
                    memberId = terms.guarantorId,
                    purpose = AcknowledgementPurpose.GUARANTEE,
                    subjectRef = id,
                    expiresAt = clock.instant().plus(TIME_TO_ANSWER),
                    actorId = actor.actorId,
                ),
            )
        lockLoan()
        if (!money.coversWithPromises(actor.organisationId, terms)) {
            conflict(
                CreditRiskErrors.GUARANTOR_MONEY_TOO_LOW,
                "The member has not enough free deposits and savings.",
            )
        }
        return try {
            store.insert(id, credit, terms, question.id, actor.actorId)
        } catch (ex: DuplicateKeyException) {
            conflict(
                CreditRiskErrors.GUARANTEE_EXISTS,
                "The member already stands for this loan, or the guarantee is being replaced.",
                ex,
            )
        }
    }

    private fun requireTerms(
        actor: CreditRiskActor,
        terms: GuaranteeTerms,
    ) {
        if (!GuaranteeAmounts.fits(terms.amount, terms.currencyCode)) {
            invalid(
                CreditRiskErrors.AMOUNT_INVALID,
                "The amount is above zero, in the loan's currency.",
                "amount",
            )
        }
        val organisationId = actor.organisationId
        if (eligibility.check(organisationId, terms.guarantorId) == null) {
            invalid(CreditRiskErrors.MEMBER_NOT_FOUND, "There is no such member.", GUARANTOR_FIELD)
        }
        val signatories =
            mandates.of(organisationId, terms.borrowerId)?.signatoryMemberIds.orEmpty()
        if (terms.guarantorId == terms.borrowerId || terms.guarantorId in signatories) {
            invalid(
                CreditRiskErrors.GUARANTOR_IS_BORROWER,
                "The borrower, or somebody who signs for them, cannot guarantee their loan.",
                GUARANTOR_FIELD,
            )
        }
    }

    private companion object {
        const val GUARANTOR_FIELD = "guarantor_member_id"

        /** How long a member has to answer; after that they are asked again. */
        val TIME_TO_ANSWER: Duration = Duration.ofDays(30)
    }
}
