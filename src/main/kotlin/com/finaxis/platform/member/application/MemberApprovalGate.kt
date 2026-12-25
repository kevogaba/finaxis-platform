package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.MemberBranchLookup
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.domain.ApplicationProblem
import com.finaxis.platform.member.domain.ApplicationRequirement
import com.finaxis.platform.member.domain.HeldDocument
import com.finaxis.platform.member.domain.HeldIdentifier
import com.finaxis.platform.member.domain.VerificationStatus
import com.finaxis.platform.member.domain.expiredDocumentProblems
import com.finaxis.platform.member.domain.expiredIdentifierProblems
import org.springframework.stereotype.Component

/** What must still hold of an application for it to move past a check, under its row lock. */
@Component
class MemberApprovalGate(
    private val held: MemberHoldings,
    private val branches: MemberBranchLookup,
    private val businessDates: MemberBusinessDateLookup,
) {
    /** Every identity number a document proves is verified. */
    fun requireVerified(member: MemberRecord) {
        val unverified =
            held.identifiers
                .currentIndexes(member.organisationId, member.id)
                .firstOrNull {
                    it.type.verifiable && it.verificationStatus != VerificationStatus.VERIFIED
                } ?: return
        throw InvalidOperationException(
            code = MemberErrors.IDENTIFIER_NOT_VERIFIED,
            safeDetail = "Each identity number is verified first: ${unverified.type.name} is not.",
            field = unverified.type.name,
        )
    }

    /** Before approval: the numbers are verified, nothing expired and the branch is active. */
    fun requireStillApprovable(member: MemberRecord) {
        requireActiveBranch(member)
        requireVerified(member)
        requireNothingExpired(member)
    }

    private fun requireActiveBranch(member: MemberRecord) {
        if (branches.isActive(member.organisationId, member.homeBranchId) != true) {
            throw ApplicationProblem(ApplicationRequirement.HOME_BRANCH_ACTIVE).refusal()
        }
    }

    private fun requireNothingExpired(member: MemberRecord) {
        val businessDate =
            businessDates.lockCurrentBusinessDate(member.organisationId)
                ?: throw ConflictException(
                    code = MemberErrors.BUSINESS_DATE_MISSING,
                    safeDetail = "The organisation has no business date.",
                )
        val identifiers =
            held.identifiers.currentIndexes(member.organisationId, member.id).map {
                HeldIdentifier(it.type, it.expiresOn)
            }
        val documents =
            held.documents.current(member.organisationId, member.id).map {
                HeldDocument(it.type, it.expiresOn, it.paymentReference != null)
            }
        val expired =
            expiredIdentifierProblems(identifiers, businessDate) +
                expiredDocumentProblems(documents, businessDate)
        expired.firstOrNull()?.let { throw it.refusal() }
    }
}
