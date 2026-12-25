package com.finaxis.platform.member.application

import com.finaxis.platform.member.domain.VerificationStatus
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * What an application that stops counting gives up, in the transition's transaction and under the
 * member row lock: its identifiers stop being live (ADR 0062 P4) and, when it ends for good, its
 * employments end, so their payroll numbers are free again, and it has no signatories.
 */
@Component
class MemberApplicationRelease(
    private val liveness: MemberIdentifierLiveness,
    private val identifiers: MemberIdentifierStore,
    private val employments: MemberEmploymentStore,
    private val signatories: MemberSignatoryStore,
    private val changes: MemberChangeRecorder,
) {
    /** A returned application: nothing is live and every number is checked again. */
    fun returned(
        actorId: UUID,
        member: MemberRecord,
    ) {
        liveness.clearLive(member.organisationId, member.id, actorId)
        identifiers
            .currentIndexes(member.organisationId, member.id)
            .filter { it.verificationStatus != VerificationStatus.UNVERIFIED }
            .forEach {
                identifiers.setVerificationStatus(
                    member.organisationId,
                    it.id,
                    VerificationStatus.UNVERIFIED,
                    actorId,
                )
                changes.identifierVerified(actorId, member, it, VerificationStatus.UNVERIFIED)
            }
    }

    /** A rejected or withdrawn application: identifiers, employments, signatories are given up. */
    fun closed(
        actorId: UUID,
        member: MemberRecord,
    ) {
        liveness.clearLive(member.organisationId, member.id, actorId)
        endEmployments(actorId, member)
        endSignatories(actorId, member)
    }

    /**
     * A member who left: their identifiers stop being live and their employments end, so both are
     * free again. Related parties stay, because claims need them, and so do signatory rows.
     */
    fun exited(
        actorId: UUID,
        member: MemberRecord,
    ) {
        liveness.clearLive(member.organisationId, member.id, actorId)
        endEmployments(actorId, member)
    }

    private fun endEmployments(
        actorId: UUID,
        member: MemberRecord,
    ) {
        val current = employments.currentIndexes(member.organisationId, member.id)
        if (current.isEmpty()) return
        employments.end(member.organisationId, current.map { it.id }, actorId)
        changes.employmentsReplaced(actorId, member, current, emptyList())
    }

    private fun endSignatories(
        actorId: UUID,
        member: MemberRecord,
    ) {
        val current = signatories.current(member.organisationId, member.id)
        if (current.isEmpty()) return
        signatories.end(member.organisationId, current.map { it.id }, actorId)
        changes.signatoriesReplaced(actorId, member, member, current, emptyList())
    }
}
