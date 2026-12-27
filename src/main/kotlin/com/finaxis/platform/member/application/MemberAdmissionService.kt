package com.finaxis.platform.member.application

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.AdmissionFeeReceipt
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.kyc.KycReviewSchedule
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.MemberTransition
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** An admitted member, and the fee's receipt when one was posted. */
data class AdmissionResult(
    val member: MemberRecord,
    val receipt: AdmissionFeeReceipt?,
)

/**
 * Admits an `APPROVED` applicant (ADR 0062 W2): a second person's act under `member.approve` at
 * the home branch, which neither the captor nor a submitter may do unless the applications switch
 * is off (audited `HIGH` as a self-approval). It gives the member their
 * number, which starts the membership, posts the entrance fee when one is due (#544) and, where
 * the pack states an interval, opens the first KYC review (#546).
 */
@Service
class MemberAdmissionService(
    private val guard: MemberPermissionGuard,
    private val applications: MemberApplicationLock,
    private val checks: MemberAdmissionChecks,
    private val numbering: MemberAdmissionNumbering,
    private val stateChange: MemberStateChange,
    private val followUp: MemberAdmissionFollowUp,
) {
    /**
     * The admitted member. One transaction, which the caller may own: a rollback hands the number
     * back, so numbers stay gapless. With a fee to post the transaction must be `SERIALIZABLE`.
     * Locks are taken in the order member row, business date, home branch, signatories, the
     * `SACCO_MEMBER` counter, then whatever the fee posts under.
     *
     * A repeat by the same approver, naming the version they admitted from, writes nothing and
     * answers as the first did.
     */
    @Transactional
    fun admit(command: MemberActCommand): AdmissionResult {
        val actor = command.actor
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                MemberPermissions.APPROVE,
            )
        val member = applications.lock(actor, visibility, command.memberId)
        // Before the second-person check: a repeat answers as the first did, whatever the
        // switch says now.
        numbering.replay(command, member)?.let { return it }
        val selfApproved =
            applications.requireSecondPerson(
                actor,
                member,
                MemberAuditActions.ADMIT,
                ApplicationDecision.APPLICATION,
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
        followUp.admitted(
            actor.actorId,
            admitted,
            basis.admittedOn,
            number.auditFacts + selfApprovalFacts(selfApproved),
        )
        numbering.settle(admitted, basis, number, actor.actorId)
        return AdmissionResult(admitted, number.receipt)
    }
}

/** What follows an admission, in its transaction: the first KYC review and the audit row. */
@Component
class MemberAdmissionFollowUp(
    private val kycReviews: KycReviewSchedule,
    private val auditService: AuditService,
) {
    /** Records that [member] was admitted on [admittedOn] by [actorId]. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun admitted(
        actorId: UUID,
        member: MemberRecord,
        admittedOn: LocalDate,
        auditFacts: Map<String, Any>,
    ) {
        kycReviews.openNext(member.organisationId, member.id, admittedOn, actorId)
        auditService.record(
            MemberAuditCommands.success(MemberAuditActions.ADMIT, actorId, member, auditFacts),
        )
    }
}

/** The number of an admission, its fee's receipt and what the log and the audit row say of it. */
data class AdmissionNumber(
    val memberNumber: String,
    val receipt: AdmissionFeeReceipt? = null,
    val feeMetadata: Map<String, String> = emptyMap(),
    val auditFacts: Map<String, Any> = emptyMap(),
)

/**
 * The number and the fee of an admission: taken and posted the first time, and answered again from
 * what was logged when the admission is repeated.
 */
@Component
class MemberAdmissionNumbering(
    private val numbers: MemberNumberAllocator,
    private val fees: MemberEntranceFee,
    private val history: MemberHistoryStore,
    private val bylaws: SocietyPolicy,
) {
    /**
     * A fee above zero that the member module can see is not payable refuses before a number is
     * taken (ADR 0062 P5). A fee of zero posts nothing.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun take(
        member: MemberRecord,
        basis: AdmissionBasis,
        actorId: UUID,
    ): AdmissionNumber {
        if (basis.fee.amount.signum() <= 0) {
            return AdmissionNumber(allocate(member))
        }
        fees.requirePayable(member.asFeePayer(), basis.fee)
        val reused = fees.reusedReferenceCount(member.asFeePayer())
        val mappingSetId = fees.mappingSetId(member.organisationId)
        val number = allocate(member)
        val receipt =
            fees.post(
                EntranceFeeCharge(member, number, basis.fee, basis.admittedOn, mappingSetId),
                actorId,
            )
        return AdmissionNumber(
            memberNumber = number,
            receipt = receipt,
            feeMetadata =
                buildMap {
                    mappingSetId?.let { put("mappingSetId", it.toString()) }
                    put("journalEntryId", receipt.journalEntryId.toString())
                    put("journalReference", receipt.journalReference)
                },
            auditFacts =
                if (reused > 0) {
                    mapOf(MemberAuditCommands.REUSED_PAYMENT_REFERENCE_COUNT to reused)
                } else {
                    emptyMap()
                },
        )
    }

    /** Pays a fee [take] posted out of what is held for the member, now that they are admitted. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun settle(
        member: MemberRecord,
        basis: AdmissionBasis,
        number: AdmissionNumber,
        actorId: UUID,
    ) {
        if (number.receipt != null) fees.settle(member, basis.fee, actorId)
    }

    private fun allocate(member: MemberRecord): String =
        numbers.allocate(member.organisationId, member.homeBranchId)

    /**
     * The first answer, when [member] is the `ACTIVE` member [command]'s actor admitted from the
     * version it names, else null; nothing is written. A posted fee is asked for again under the
     * same source key, so accounting replays the journal; a repeat that would post rolls back.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun replay(
        command: MemberActCommand,
        member: MemberRecord,
    ): AdmissionResult? {
        val admitted =
            member.status == MemberStatus.ACTIVE && member.rowVersion == command.rowVersion + 1
        return history
            .takeIf { admitted }
            ?.admission(member.organisationId, member.id)
            ?.takeIf { it.actorId == command.actor.actorId }
            ?.let { AdmissionResult(member, replayedFee(command.actor.actorId, member, it)) }
    }

    private fun replayedFee(
        actorId: UUID,
        member: MemberRecord,
        admission: MemberAdmissionRecord,
    ): AdmissionFeeReceipt? {
        if (admission.journalEntryId == null) return null
        fees.requireSessionBranch(member.asFeePayer())
        val version =
            bylaws.version(member.organisationId, checkNotNull(admission.bylawVersionId))
        val receipt =
            fees.post(
                EntranceFeeCharge(
                    member,
                    checkNotNull(member.memberNumber),
                    version.entranceFee,
                    checkNotNull(member.admittedOn),
                    admission.mappingSetId,
                ),
                actorId,
            )
        check(receipt.replayed && receipt.journalEntryId == admission.journalEntryId) {
            "A repeated admission of ${member.id} did not replay its journal."
        }
        return receipt
    }
}
