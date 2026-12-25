package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.FeePayer
import com.finaxis.platform.member.application.MemberEntranceFee
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberHistoryStore
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.MemberSummary
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.policy.SocietyPolicySnapshot
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** Where a member's entrance fee stands. */
enum class AdmissionFeeState {
    /** No fee is charged, or none ever will be: nothing is posted. */
    NONE,

    /** A fee is charged at admission. */
    DUE,

    /** The fee was posted when the member was admitted. */
    POSTED,

    /** What is charged cannot be read; `problems` says why. */
    UNKNOWN,
}

/** Something that does not refuse the admission but the officer should know. */
enum class AdmissionFeeWarning {
    /** Another member's proof of payment holds the same payment reference. */
    PAYMENT_REFERENCE_ALREADY_USED,
}

/** The journal an admission posted. */
data class AdmissionFeeJournal(
    val id: UUID,
    val reference: String,
)

/** A member's entrance fee. It never holds the payment reference or names another member. */
data class MemberAdmissionFeeView(
    val state: AdmissionFeeState,
    val amount: BigDecimal? = null,
    val currencyCode: String? = null,
    val bylawVersionNumber: Int? = null,
    val paymentReferenceRecorded: Boolean = false,
    val problems: List<String> = emptyList(),
    val warnings: List<AdmissionFeeWarning> = emptyList(),
    val otherMembersWithReference: Int = 0,
    val journal: AdmissionFeeJournal? = null,
)

/**
 * The gated read of a member's entrance fee (#544), under `member.view` tenant-wide or at the
 * home branch, for officers who hold no by-law or journal permission. `problems` holds only what
 * the member module can see: the posting rule, the accounts and the period are judged when the
 * member is admitted.
 */
@Service
class MemberAdmissionFeeQueryService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val history: MemberHistoryStore,
    private val bylaws: SocietyPolicy,
    private val businessDates: MemberBusinessDateLookup,
    private val fees: MemberEntranceFee,
) {
    /**
     * The fee of [memberId]: the posted one once admitted, else the one of the by-laws the
     * application was submitted under, or of those in force while it is still a draft.
     */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun fee(
        actor: MemberActor,
        memberId: UUID,
    ): MemberAdmissionFeeView {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        val member =
            members.findSummary(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        return if (member.memberNumber != null) {
            admitted(actor.organisationId, member)
        } else {
            awaited(actor.organisationId, member)
        }
    }

    private fun admitted(
        organisationId: UUID,
        member: MemberSummary,
    ): MemberAdmissionFeeView {
        val admission =
            history.admission(organisationId, member.id)
                ?: return MemberAdmissionFeeView(AdmissionFeeState.NONE)
        val version = admission.bylawVersionId?.let { bylaws.version(organisationId, it) }
        val journal =
            admission.journalEntryId?.let {
                AdmissionFeeJournal(it, checkNotNull(admission.journalReference))
            }
        return view(
            if (journal == null) AdmissionFeeState.NONE else AdmissionFeeState.POSTED,
            version,
        ).copy(
            paymentReferenceRecorded =
                journal != null && fees.paymentReference(member.payer(organisationId)) != null,
            journal = journal,
        )
    }

    private fun awaited(
        organisationId: UUID,
        member: MemberSummary,
    ): MemberAdmissionFeeView {
        if (member.status in ENDED) return MemberAdmissionFeeView(AdmissionFeeState.NONE)
        return try {
            applicable(organisationId, member)
                ?.let { charged(member.payer(organisationId), it) }
                ?: unknown(MemberErrors.BUSINESS_DATE_MISSING)
        } catch (refusal: ConflictException) {
            unknown(refusal.code)
        }
    }

    private fun charged(
        payer: FeePayer,
        version: SocietyPolicySnapshot,
    ): MemberAdmissionFeeView {
        val fee = version.entranceFee
        if (fee.amount.signum() <= 0) return view(AdmissionFeeState.NONE, version)
        val others = fees.reusedReferenceCount(payer)
        return view(AdmissionFeeState.DUE, version).copy(
            paymentReferenceRecorded = fees.paymentReference(payer) != null,
            problems = fees.problems(payer, fee).map { it.code },
            warnings =
                listOfNotNull(
                    AdmissionFeeWarning.PAYMENT_REFERENCE_ALREADY_USED.takeIf { others > 0 },
                ),
            otherMembersWithReference = others,
        )
    }

    /** The by-laws whose fee this application would be charged, null with no business date. */
    private fun applicable(
        organisationId: UUID,
        member: MemberSummary,
    ): SocietyPolicySnapshot? {
        val submitted =
            history
                .submittedBylawVersion(organisationId, member.id)
                ?.takeIf { member.status != MemberStatus.DRAFT }
        return submitted?.let { bylaws.version(organisationId, it) }
            ?: businessDates.currentBusinessDate(organisationId)?.let {
                bylaws.forTenant(organisationId, it)
            }
    }

    private fun view(
        state: AdmissionFeeState,
        version: SocietyPolicySnapshot?,
    ): MemberAdmissionFeeView {
        val fee = version?.entranceFee
        return MemberAdmissionFeeView(
            state = state,
            amount = fee?.amount,
            currencyCode = fee?.currencyCode,
            bylawVersionNumber = version?.versionNumber,
        )
    }

    private fun unknown(code: String) =
        MemberAdmissionFeeView(AdmissionFeeState.UNKNOWN, problems = listOf(code))

    private fun MemberSummary.payer(organisationId: UUID) =
        FeePayer(organisationId, id, homeBranchId)

    private companion object {
        val ENDED = setOf(MemberStatus.REJECTED, MemberStatus.WITHDRAWN)
    }
}
