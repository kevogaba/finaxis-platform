package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.payments.ObligationPayment
import com.finaxis.platform.common.payments.ObligationProvider
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.common.payments.ObligationReversal
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.common.payments.ReceiptsOnly
import com.finaxis.platform.member.AdmissionMoney
import com.finaxis.platform.member.AdmissionPaid
import com.finaxis.platform.member.MemberAdmissionFee
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberFeeMappingLookup
import com.finaxis.platform.member.application.policy.SocietyMoney
import com.finaxis.platform.member.application.policy.SocietyPolicy
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

private const val REFERENCE = "entrance-fee:"

/** What the entrance fee needs to know of the receipts it is paid from (#583, ADR 0067 M16). */
@Component
class AdmissionHeldMoney(
    private val receiptsOnly: ReceiptsOnly,
    private val posting: MemberAdmissionFee,
    private val money: AdmissionMoney,
    private val businessDates: MemberBusinessDateLookup,
) {
    /** Whether [organisationId] takes payments through receipts only. */
    fun required(organisationId: UUID): Boolean = receiptsOnly.isOn(organisationId)

    /** Whether the fee's posting rule takes it from there today. */
    fun takesFromReceipts(
        organisationId: UUID,
        mappingSetId: UUID?,
    ): Boolean =
        businessDates
            .currentBusinessDate(organisationId)
            ?.let { posting.takesFromReceipts(organisationId, mappingSetId, it) }
            ?: false

    /** Whether at least [fee] is held for [payer]. */
    fun covers(
        payer: FeePayer,
        fee: BigDecimal,
    ): Boolean = money.covers(payer.organisationId, payer.memberId, fee)

    /** Pays the posted [fee] of the admitted [member] out of it. */
    fun settle(
        member: MemberRecord,
        fee: SocietyMoney,
        actorId: UUID,
    ) = money.settle(
        AdmissionPaid(
            organisationId = member.organisationId,
            actorId = actorId,
            memberId = member.id,
            homeBranchId = member.homeBranchId,
            feeReference = "$REFERENCE${member.id}",
            fee = fee.amount,
            currencyCode = fee.currencyCode,
            admittedOn = checkNotNull(member.admittedOn),
        ),
    )
}

/**
 * The entrance fee as a receipt pays it (#583, ADR 0067 M1, M6). It is owed by nobody a receipt
 * could name: an applicant's money is held until they are admitted, and the admission posts the fee
 * and then has the money it holds pay for it. So it offers nothing, answers with the journal the
 * admission posted, and never gives the fee back.
 */
@Component
class EntranceFeeObligations(
    private val history: MemberHistoryStore,
    private val posting: MemberAdmissionFee,
    private val mappings: MemberFeeMappingLookup,
    private val bylaws: SocietyPolicy,
) : ObligationProvider {
    override val type: ObligationType = ObligationType.FEE

    override fun owns(reference: String): Boolean = reference.startsWith(REFERENCE)

    override fun unready(
        organisationId: UUID,
        on: LocalDate,
    ): String? {
        // A society that charges no fee needs no rule for it.
        val fee = bylaws.forTenant(organisationId, on).entranceFee.amount
        val mappingSetId = mappings.entranceFeeMappingSetId(organisationId)
        return "MEMBER_ENTRANCE_FEE".takeUnless {
            fee.signum() == 0 || posting.takesFromReceipts(organisationId, mappingSetId, on)
        }
    }

    override fun obligationsOf(query: ObligationQuery): List<Obligation> = emptyList()

    override fun apply(payment: ObligationPayment): ObligationOutcome {
        val admission = history.admission(payment.organisationId, payment.memberId)
        return ObligationOutcome.Applied(
            checkNotNull(admission?.journalEntryId) { "The admission posted no entrance fee." },
        )
    }

    override fun reverse(reversal: ObligationReversal): UUID =
        throw ConflictException(
            code = MemberErrors.ADMISSION_FEE_FINAL,
            safeDetail = "The entrance fee of an admitted member is not given back.",
        )
}
