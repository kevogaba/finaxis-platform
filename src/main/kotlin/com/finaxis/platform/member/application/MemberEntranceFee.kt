package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.member.AdmissionFeeDue
import com.finaxis.platform.member.AdmissionFeeReceipt
import com.finaxis.platform.member.MemberAdmissionFee
import com.finaxis.platform.member.MemberFeeMappingLookup
import com.finaxis.platform.member.MemberFunctionalCurrencyLookup
import com.finaxis.platform.member.application.policy.SocietyMoney
import com.finaxis.platform.member.domain.MemberDocumentType
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** Whose fee it is: enough to check it without reading the person. */
data class FeePayer(
    val organisationId: UUID,
    val memberId: UUID,
    val homeBranchId: UUID,
)

/** This record as the payer of a fee. */
fun MemberRecord.asFeePayer() = FeePayer(organisationId, id, homeBranchId)

/** Why a fee cannot be taken now, by the member module's own checks. */
data class FeeProblem(
    val code: String,
    val safeDetail: String,
)

/** A fee to post for [member], who is being given [memberNumber]. */
data class EntranceFeeCharge(
    val member: MemberRecord,
    val memberNumber: String,
    val fee: SocietyMoney,
    val admittedOn: LocalDate,
    val mappingSetId: UUID?,
)

/**
 * The entrance fee as the member module sees it (#544): what must hold before it is posted, the
 * payment reference behind it and the posting itself. A fee of zero is never brought here to be
 * posted, so a society that charges none reaches no accounting table.
 */
@Component
class MemberEntranceFee(
    private val posting: MemberAdmissionFee,
    private val currencies: MemberFunctionalCurrencyLookup,
    private val documents: MemberDocumentStore,
    private val mappings: MemberFeeMappingLookup,
    private val held: AdmissionHeldMoney,
) {
    /**
     * Every reason a fee of [fee] cannot be taken from [payer] now, in the order admission
     * refuses them. The posting rule, the accounts and the period are accounting's to judge.
     */
    fun problems(
        payer: FeePayer,
        fee: SocietyMoney,
    ): List<FeeProblem> =
        listOfNotNull(
            CURRENCY.takeIf {
                currencies.functionalCurrency(payer.organisationId) != fee.currencyCode
            },
            paymentProblem(payer, fee),
            branchProblem(payer),
        )

    /**
     * Whether the fee is paid out of what the applicant paid in through receipts, so that no proof
     * of payment is asked for: the tenant takes payments no other way, or its posting rule
     * already takes the fee from there.
     */
    fun paidThroughReceipts(organisationId: UUID): Boolean =
        held.required(organisationId) ||
            held.takesFromReceipts(organisationId, mappingSetId(organisationId))

    private fun paymentProblem(
        payer: FeePayer,
        fee: SocietyMoney,
    ): FeeProblem? {
        val organisation = payer.organisationId
        return when {
            !paidThroughReceipts(organisation) -> {
                REFERENCE_MISSING.takeIf { paymentReference(payer) == null }
            }

            !held.takesFromReceipts(organisation, mappingSetId(organisation)) -> {
                NOT_CLEARED
            }

            else -> {
                NOT_HELD.takeUnless { held.covers(payer, fee.amount) }
            }
        }
    }

    /** Pays the posted fee of [member] out of what is held for them, if that is how it is paid. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun settle(
        member: MemberRecord,
        fee: SocietyMoney,
        actorId: UUID,
    ) {
        if (paidThroughReceipts(member.organisationId)) held.settle(member, fee, actorId)
    }

    /** The reference of the member's current proof of payment, if it states one. */
    fun paymentReference(payer: FeePayer): String? =
        documents
            .current(payer.organisationId, payer.memberId)
            .filter { it.type == MemberDocumentType.PROOF_OF_PAYMENT }
            .firstNotNullOfOrNull { it.paymentReference?.takeIf(String::isNotBlank) }

    /** How many other members' current proofs of payment hold the same reference. */
    fun reusedReferenceCount(payer: FeePayer): Int =
        paymentReference(payer)
            ?.let {
                documents.otherMembersWithPaymentReference(
                    payer.organisationId,
                    payer.memberId,
                    it,
                )
            } ?: 0

    /** The mapping set the tenant chose for member fees, or null. */
    fun mappingSetId(organisationId: UUID): UUID? = mappings.entranceFeeMappingSetId(organisationId)

    /** Posts [charge] in the caller's transaction, refusing the first of [problems]. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun post(
        charge: EntranceFeeCharge,
        actorId: UUID,
    ): AdmissionFeeReceipt {
        val member = charge.member
        return posting.post(
            AdmissionFeeDue(
                organisationId = member.organisationId,
                memberId = member.id,
                memberNumber = charge.memberNumber,
                homeBranchId = member.homeBranchId,
                actorId = actorId,
                amount = charge.fee.amount,
                currencyCode = charge.fee.currencyCode,
                admittedOn = charge.admittedOn,
                mappingSetId = charge.mappingSetId,
            ),
        )
    }

    /** Refuses the first of [problems]. */
    fun requirePayable(
        payer: FeePayer,
        fee: SocietyMoney,
    ) {
        problems(payer, fee).firstOrNull()?.let {
            throw ConflictException(code = it.code, safeDetail = it.safeDetail)
        }
    }

    /** Accounting journals a branch only for a session in that branch. */
    fun requireSessionBranch(payer: FeePayer) {
        branchProblem(payer)?.let {
            throw ConflictException(code = it.code, safeDetail = it.safeDetail)
        }
    }

    private fun branchProblem(payer: FeePayer): FeeProblem? =
        BRANCH_NOT_SELECTED.takeIf {
            RequestContexts.current()?.branch?.branchId != payer.homeBranchId
        }

    private companion object {
        val CURRENCY =
            FeeProblem(
                MemberErrors.ADMISSION_FEE_CURRENCY,
                "The entrance fee is not in the organisation's currency.",
            )
        val REFERENCE_MISSING =
            FeeProblem(
                MemberErrors.PAYMENT_REFERENCE_MISSING,
                "The proof of payment has no payment reference.",
            )
        val NOT_HELD =
            FeeProblem(
                MemberErrors.ADMISSION_FEE_NOT_HELD,
                "The society holds less than the entrance fee for this applicant; " +
                    "record a receipt.",
            )
        val NOT_CLEARED =
            FeeProblem(
                MemberErrors.ADMISSION_FEE_NOT_CLEARED,
                "The entrance fee's posting rule does not debit the receipts clearing account.",
            )
        val BRANCH_NOT_SELECTED =
            FeeProblem(
                MemberErrors.ADMISSION_BRANCH_NOT_SELECTED,
                "Select the member's home branch to admit a member who pays a fee.",
            )
    }
}
