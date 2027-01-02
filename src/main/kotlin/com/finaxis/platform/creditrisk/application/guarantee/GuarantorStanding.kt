package com.finaxis.platform.creditrisk.application.guarantee

import com.finaxis.platform.creditrisk.domain.GuaranteeStatus
import com.finaxis.platform.member.AcknowledgementCheck
import com.finaxis.platform.member.MemberExitClearance
import com.finaxis.platform.member.MemberExitFacts
import org.springframework.stereotype.Component
import java.util.UUID

/** Whether a member can still agree to a guarantee: it is open, and they have the money. */
@Component
class GuaranteeConsentCheck(
    private val store: GuaranteeStore,
    private val money: GuarantorMoney,
) : AcknowledgementCheck {
    override fun reasons(
        organisationId: UUID,
        memberId: UUID,
        subjectRef: UUID,
    ): Set<String> {
        val guarantee = store.find(organisationId, subjectRef) ?: return emptySet()
        return setOfNotNull(
            GUARANTEE_NOT_OPEN.takeIf { guarantee.status != GuaranteeStatus.REQUESTED },
            GuarantorSecurity.GUARANTOR_MONEY_TOO_LOW.takeUnless {
                money.coversWithPromises(organisationId, guarantee.terms, except = guarantee.id)
            },
        )
    }

    /** Why a member cannot agree. */
    companion object {
        /** The guarantee was cancelled, or its loan was refused or paid out without it. */
        const val GUARANTEE_NOT_OPEN = "GUARANTEE_NOT_OPEN"
    }
}

/**
 * Nobody leaves while they stand for the loan of another (ADR 0070 N2): the loan is repaid, or
 * somebody takes their place. There is nothing left to settle then, so the exit only waits.
 */
@Component
class GuarantorExitClearance(
    private val store: GuaranteeStore,
) : MemberExitClearance {
    override val product: String = "creditrisk"

    override fun blockers(exit: MemberExitFacts): Set<String> =
        if (store.liveBy(exit.organisationId, setOf(exit.memberId)).isEmpty()) {
            emptySet()
        } else {
            setOf(GUARANTEE_LIVE)
        }

    override fun settle(
        exit: MemberExitFacts,
        actorId: UUID,
    ) = Unit

    /** Why an exit waits for credit risk. */
    companion object {
        /** The member stands for a loan of another. */
        const val GUARANTEE_LIVE = "guarantee_live"
    }
}
