package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.MemberBranchLookup
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberConsents
import com.finaxis.platform.member.application.policy.SocietyMoney
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.application.policy.SocietyPolicyErrors
import com.finaxis.platform.member.domain.ApplicationProblem
import com.finaxis.platform.member.domain.ApplicationRequirement
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * What an approved applicant is admitted on: the business date, held, and the entrance [fee] of
 * [bylawVersionId], the by-laws the application was submitted under.
 */
data class AdmissionBasis(
    val admittedOn: LocalDate,
    val bylawVersionId: UUID,
    val fee: SocietyMoney,
)

/**
 * What may have changed between approval and admission, checked again under the member row's lock
 * (ADR 0062 P5): the home branch is active, the applicant still consents to the processing of
 * their data, the by-laws in force admit the member type, and a joint, group or company member
 * still has enough signatories.
 *
 * The fee is not the one of the admission date but of the by-law version the application was last
 * submitted under, so what was proven paid at submission is what is charged (decision 33).
 */
@Component
class MemberAdmissionChecks(
    private val businessDates: MemberBusinessDateLookup,
    private val branches: MemberBranchLookup,
    private val consents: MemberConsents,
    private val signatories: MemberSignatoryCompleteness,
    private val history: MemberHistoryStore,
    private val bylaws: SocietyPolicy,
) {
    /** Refuses the first unmet requirement, or answers what the admission is made on. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun requireAdmissible(member: MemberRecord): AdmissionBasis {
        val businessDate =
            businessDates.lockCurrentBusinessDate(member.organisationId)
                ?: throw ConflictException(
                    code = MemberErrors.BUSINESS_DATE_MISSING,
                    safeDetail = "The organisation has no business date.",
                )
        requireActiveBranch(member)
        requireProcessingConsent(member)
        // Refuses too when no by-laws are in force on the date.
        signatories.requireForAdmission(member, businessDate)
        val versionId =
            history.submittedBylawVersion(member.organisationId, member.id)
                ?: throw ConflictException(
                    code = SocietyPolicyErrors.VERSION_MISSING,
                    safeDetail = "The submission records no by-law version.",
                )
        return AdmissionBasis(
            businessDate,
            versionId,
            bylaws.version(member.organisationId, versionId).entranceFee,
        )
    }

    private fun requireActiveBranch(member: MemberRecord) {
        if (branches.lockIsActive(member.organisationId, member.homeBranchId) != true) {
            throw ApplicationProblem(ApplicationRequirement.HOME_BRANCH_ACTIVE).refusal()
        }
    }

    private fun requireProcessingConsent(member: MemberRecord) {
        if (!consents.allows(
                member.organisationId,
                member.id,
                ConsentPurpose.PROCESSING,
                null,
            )
        ) {
            throw ApplicationProblem(ApplicationRequirement.PROCESSING_CONSENT).refusal()
        }
    }
}
