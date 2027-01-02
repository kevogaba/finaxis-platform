package com.finaxis.platform.creditrisk.application.guarantee

import com.finaxis.platform.creditrisk.domain.GuaranteeStatus
import com.finaxis.platform.deposits.DepositPosition
import com.finaxis.platform.deposits.DepositPositions
import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.MemberAcknowledgements
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/**
 * What a member could stand for (ADR 0070 N2, O2): what is free of their member deposits and
 * savings, one for one. Shares never count. It writes nothing and holds nothing.
 */
@Component
class GuarantorMoney(
    private val positions: DepositPositions,
    private val guarantees: GuaranteeStore,
    private val consents: GuaranteeConsents,
) {
    /** The open accounts of [terms]' guarantor in its currency: deposits first, then savings. */
    fun accounts(
        organisationId: UUID,
        terms: GuaranteeTerms,
    ): List<DepositPosition> {
        val held = positions.of(organisationId, terms.guarantorId)
        return (held.bosa + held.savings)
            .filter { it.open && it.currencyCode == terms.currencyCode }
    }

    /** Whether the guarantor has what [terms] say free now, whatever else they agreed to. */
    fun covers(
        organisationId: UUID,
        terms: GuaranteeTerms,
    ): Boolean = free(organisationId, terms) >= terms.amount

    /**
     * Whether the guarantor has it free besides everything they agreed to and that holds nothing
     * yet. [except] is the guarantee that is asked about, when it exists already.
     */
    fun coversWithPromises(
        organisationId: UUID,
        terms: GuaranteeTerms,
        except: UUID? = null,
    ): Boolean {
        val promised =
            guarantees
                .liveBy(organisationId, setOf(terms.guarantorId))
                .filter {
                    it.id != except &&
                        it.status == GuaranteeStatus.REQUESTED &&
                        it.terms.currencyCode == terms.currencyCode &&
                        consents.given(it)
                }.sumOf { it.terms.amount }
        return free(organisationId, terms) - promised >= terms.amount
    }

    private fun free(
        organisationId: UUID,
        terms: GuaranteeTerms,
    ): BigDecimal = accounts(organisationId, terms).sumOf { it.available }
}

/** Whether guarantors agreed. `member` keeps that, and it is asked there each time. */
@Component
class GuaranteeConsents(
    private val acknowledgements: MemberAcknowledgements,
) {
    /** Where the consent to [guarantee] is; null for one from the old books. */
    fun statusOf(guarantee: Guarantee): AcknowledgementStatus? =
        guarantee.acknowledgementId
            ?.let { acknowledgements.find(guarantee.organisationId, it) }
            ?.status

    /** Whether the guarantor of [guarantee] agreed. */
    fun given(guarantee: Guarantee): Boolean =
        statusOf(guarantee) == AcknowledgementStatus.CONFIRMED
}
