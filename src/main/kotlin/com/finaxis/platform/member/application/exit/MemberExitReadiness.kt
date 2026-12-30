package com.finaxis.platform.member.application.exit

import com.finaxis.platform.member.MemberExitFacts
import com.finaxis.platform.member.MemberExitSettings
import com.finaxis.platform.member.application.MemberDocumentStore
import com.finaxis.platform.member.application.change.MemberRevisionStore
import com.finaxis.platform.member.application.status.MemberStatusRequestStore
import com.finaxis.platform.member.domain.MemberExitEvidence
import com.finaxis.platform.member.domain.missingExitEvidence
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * What stands between an open exit and its completion, apart from its date and a waiting
 * cancellation; the read and the completion ask the same questions here.
 */
@Component
class MemberExitReadiness(
    private val settings: MemberExitSettings,
    private val statusRequests: MemberStatusRequestStore,
    private val revisions: MemberRevisionStore,
    private val clearances: MemberExitClearances,
    private val documents: MemberDocumentStore,
) {
    /** The evidence [exit] still lacks. */
    fun missingEvidence(exit: MemberExit): List<MemberExitEvidence> =
        missingExitEvidence(
            exit.kind,
            hasDeathRecord = exit.deathRecordDocumentId != null,
            hasSignedForm = exit.signedFormDocumentId != null,
            hasResolutionReference = exit.resolutionReference != null,
            signedRequestRequired = settings.requiresSignedRequest(exit.organisationId),
        )

    /** True when a status change of the member waits for its second person. */
    fun statusChangePending(exit: MemberExit): Boolean =
        statusRequests.hasPending(exit.organisationId, exit.memberId)

    /** True when a change to the member's record waits for its second person. */
    fun memberChangePending(exit: MemberExit): Boolean =
        revisions.pendingId(exit.organisationId, exit.memberId) != null

    /** What every product says of [exit] of the member homed at [homeBranchId]. */
    fun clearance(
        exit: MemberExit,
        homeBranchId: UUID,
    ): List<ProductClearance> = clearances.ask(facts(exit, homeBranchId))

    /** What [clearances] are told of [exit]. */
    fun facts(
        exit: MemberExit,
        homeBranchId: UUID,
    ) = MemberExitFacts(
        organisationId = exit.organisationId,
        memberId = exit.memberId,
        exitId = exit.id,
        homeBranchId = homeBranchId,
        kind = exit.kind,
        effectiveOn = exit.effectiveOn,
        noticeGivenOn = exit.noticeGivenOn,
    )

    /** The first day by which a product has to give [exit]'s member what it holds, or null. */
    fun dueOn(
        exit: MemberExit,
        homeBranchId: UUID,
    ): LocalDate? = clearances.dueOn(facts(exit, homeBranchId))

    /**
     * Everyone who had a hand in [exit]: whoever recorded it, stated its resolution or attached
     * its evidence.
     */
    fun makers(exit: MemberExit): Set<UUID> {
        val evidence = setOfNotNull(exit.deathRecordDocumentId, exit.signedFormDocumentId)
        val attachers =
            documents
                .current(exit.organisationId, exit.memberId)
                .filter { it.id in evidence }
                .mapNotNull { it.createdBy }
        return setOfNotNull(exit.requestedBy, exit.resolutionRecordedBy) + attachers
    }
}
