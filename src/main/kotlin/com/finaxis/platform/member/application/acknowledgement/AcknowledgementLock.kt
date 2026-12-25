package com.finaxis.platform.member.application.acknowledgement

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.query.unseenMember
import com.finaxis.platform.member.application.requireNotErased
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock

/** A request with its member, as one act sees them. */
data class AcknowledgementInHand(
    val member: MemberRecord,
    val acknowledgement: AcknowledgementRecord,
)

/**
 * Finds the request a staff act names: the member in the branches the caller's permission reaches
 * (the calling service asks its guard), then the request, still pending at the version the caller
 * read. [hold] locks the member row and then the request.
 */
@Component
class AcknowledgementLock(
    private val members: MemberStore,
    private val store: MemberAcknowledgementStore,
    private val clock: Clock,
) {
    /** The same checks without a lock, for what must be known before one is taken. */
    fun preview(
        command: AcknowledgementActCommand,
        visibility: MemberBranchVisibility,
    ): AcknowledgementInHand = find(command, visibility, locked = false)

    /** The member and the request, both locked. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun hold(
        command: AcknowledgementActCommand,
        visibility: MemberBranchVisibility,
    ): AcknowledgementInHand = find(command, visibility, locked = true)

    private fun find(
        command: AcknowledgementActCommand,
        visibility: MemberBranchVisibility,
        locked: Boolean,
    ): AcknowledgementInHand {
        val organisationId = command.actor.organisationId
        val member =
            if (locked) {
                members.lock(organisationId, command.memberId, visibility.restriction)
            } else {
                members.find(organisationId, command.memberId, visibility.restriction)
            } ?: throw unseenMember(visibility)
        val found =
            if (locked) {
                store.lock(organisationId, command.acknowledgementId)
            } else {
                store.find(organisationId, command.acknowledgementId)
            }?.takeIf { it.memberId == member.id }
                ?: throw ResourceNotFoundException()
        member.requireNotErased()
        found.requirePendingAt(clock.instant())
        requireVersion(found, command.rowVersion)
        return AcknowledgementInHand(member, found)
    }

    private fun requireVersion(
        found: AcknowledgementRecord,
        rowVersion: Long,
    ) {
        if (found.rowVersion == rowVersion) return
        throw ConflictException(
            code = MemberErrors.ACKNOWLEDGEMENT_STALE,
            safeDetail = "The request was written since it was read.",
        )
    }
}

/** Refuses an act that a waiting signed form must be decided before. */
fun AcknowledgementRecord.requireNoForm() {
    if (!formWaiting) return
    throw ConflictException(
        code = MemberErrors.ACKNOWLEDGEMENT_FORM_WAITING,
        safeDetail = "A signed form already waits for a second person.",
    )
}
