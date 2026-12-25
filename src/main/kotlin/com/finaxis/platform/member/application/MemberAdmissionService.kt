package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.AdmissionFeeDue
import com.finaxis.platform.member.MemberAdmissionFee
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.MemberTransition
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Admits an `APPROVED` applicant (ADR 0062 W2): a second person's act under `member.approve` at
 * the home branch, which neither the captor nor a submitter may do. It gives the member their
 * number, which starts the membership.
 */
@Service
class MemberAdmissionService(
    private val guard: MemberPermissionGuard,
    private val applications: MemberApplicationLock,
    private val checks: MemberAdmissionChecks,
    private val numbering: MemberAdmissionNumbering,
    private val stateChange: MemberStateChange,
    private val auditService: AuditService,
) {
    /**
     * The admitted member. One transaction, which the caller may own: a rollback hands the number
     * back, so numbers stay gapless. Locks are taken in the order member row, business date,
     * signatories, the `SACCO_MEMBER` counter, then whatever the fee posts under.
     */
    @Transactional
    fun admit(command: MemberActCommand): MemberRecord {
        val actor = command.actor
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                MemberPermissions.APPROVE,
            )
        val member = applications.lock(actor, visibility, command.memberId)
        applications.requireSecondPerson(
            actor,
            member,
            MemberAuditActions.ADMIT,
            MemberErrors.CHECKER_IS_MAKER,
        )
        applications.requireState(
            member,
            ExpectedState(
                command.rowVersion,
                setOf(MemberStatus.APPROVED),
                MemberErrors.NOT_APPROVED,
                "Only an approved application is admitted.",
            ),
        )
        val basis = checks.requireAdmissible(member)
        val number = numbering.take(member, basis, actor.actorId)
        val admitted =
            stateChange.apply(
                actor.actorId,
                member,
                MemberMove(
                    transition = MemberTransition.ADMIT,
                    desired =
                        member.copy(
                            memberNumber = number.memberNumber,
                            admittedOn = basis.admittedOn,
                        ),
                    event = MemberEvents.ADMITTED,
                    metadata =
                        mapOf("bylawVersionId" to basis.bylawVersionId.toString()) +
                            number.feeMetadata,
                ),
            )
        auditService.record(
            MemberAuditCommands.success(MemberAuditActions.ADMIT, actor.actorId, admitted),
        )
        return admitted
    }
}

/** The number of an admission and what the `ADMIT` log row says of its fee. */
data class AdmissionNumber(
    val memberNumber: String,
    val feeMetadata: Map<String, String>,
)

/** Takes an admission's member number and then posts its fee, when one is due. */
@Component
class MemberAdmissionNumbering(
    private val numbers: MemberNumberAllocator,
    private val fees: ObjectProvider<MemberAdmissionFee>,
) {
    /**
     * A fee above zero with no [MemberAdmissionFee] refuses before a number is taken (ADR 0062
     * P5). A fee of zero posts nothing.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun take(
        member: MemberRecord,
        basis: AdmissionBasis,
        actorId: UUID,
    ): AdmissionNumber {
        val provider =
            if (basis.fee.amount.signum() > 0) {
                fees.getIfAvailable()
                    ?: throw ConflictException(
                        code = MemberErrors.ADMISSION_FEE_NOT_SUPPORTED,
                        safeDetail =
                            "The by-laws charge an entrance fee, which cannot be posted yet.",
                    )
            } else {
                null
            }
        val number = numbers.allocate(member.organisationId, member.homeBranchId)
        val receipt =
            provider?.post(
                AdmissionFeeDue(
                    organisationId = member.organisationId,
                    memberId = member.id,
                    homeBranchId = member.homeBranchId,
                    actorId = actorId,
                    amount = basis.fee.amount,
                    currencyCode = basis.fee.currencyCode,
                    admittedOn = basis.admittedOn,
                ),
            )
        return AdmissionNumber(
            number,
            receipt
                ?.let {
                    mapOf(
                        "journalEntryId" to it.journalEntryId.toString(),
                        "journalReference" to it.journalReference,
                    )
                }.orEmpty(),
        )
    }
}
