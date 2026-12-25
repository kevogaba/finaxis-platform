package com.finaxis.platform.member.application.acknowledgement

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.GuarantorEligibility
import com.finaxis.platform.member.MemberAcknowledgement
import com.finaxis.platform.member.MemberAcknowledgements
import com.finaxis.platform.member.RequestAcknowledgement
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.requireNotErased
import com.finaxis.platform.member.domain.MemberAuditActions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * [MemberAcknowledgements] for the products. A request holds the member row, then the standing,
 * then the request's own row, as every act on one does.
 */
@Service
class MemberAcknowledgementService(
    private val members: MemberStore,
    private val eligibility: GuarantorEligibility,
    private val store: MemberAcknowledgementStore,
    private val recorder: AcknowledgementRecorder,
    private val codes: AcknowledgementCodes,
    private val clock: Clock,
) : MemberAcknowledgements {
    @Transactional
    override fun request(command: RequestAcknowledgement): MemberAcknowledgement {
        val now = clock.instant()
        if (!command.expiresAt.isAfter(now)) {
            throw InvalidOperationException(
                code = MemberErrors.ACKNOWLEDGEMENT_EXPIRY_INVALID,
                safeDetail = "A request expires in the future.",
            )
        }
        val member =
            members.lock(command.organisationId, command.memberId, null)
                ?: throw ResourceNotFoundException()
        member.requireNotErased()
        eligibility.requireEligible(command.organisationId, member.id)
        expireStale(command, member, now)
        val opened =
            store.insert(command.copy(memberId = member.id))
        recorder.record(
            MemberAuditActions.ACKNOWLEDGEMENT_REQUEST,
            command.actorId,
            member,
            opened,
        )
        if (codes.canReach(command.organisationId, member.id)) codes.send(opened)
        return opened.viewAt(now)
    }

    /** An expired pending row gives way to the new request; a live one refuses it. */
    private fun expireStale(
        command: RequestAcknowledgement,
        member: MemberRecord,
        now: Instant,
    ) {
        val pending =
            store.lockPending(
                command.organisationId,
                member.id,
                command.purpose,
                command.subjectRef,
            ) ?: return
        if (!pending.expiredAt(now)) {
            throw ConflictException(
                code = MemberErrors.ACKNOWLEDGEMENT_PENDING,
                safeDetail = "A request for this is already waiting for the member.",
            )
        }
        recorder.discardForm(command.actorId, member, pending)
        store.update(
            pending,
            pending.copy(status = AcknowledgementStatus.EXPIRED, decidedAt = now),
            command.actorId,
        )
    }

    @Transactional(readOnly = true)
    override fun find(
        organisationId: UUID,
        acknowledgementId: UUID,
    ): MemberAcknowledgement? =
        store.find(organisationId, acknowledgementId)?.viewAt(clock.instant())

    @Transactional
    override fun cancel(
        organisationId: UUID,
        acknowledgementId: UUID,
        actorId: UUID,
    ): MemberAcknowledgement {
        val found =
            store.find(organisationId, acknowledgementId) ?: throw ResourceNotFoundException()
        val member = checkNotNull(members.lock(organisationId, found.memberId, null))
        val held = checkNotNull(store.lock(organisationId, found.id))
        val now = clock.instant()
        held.requirePendingAt(now)
        recorder.discardForm(actorId, member, held)
        val cancelled =
            store.update(
                held,
                held.copy(status = AcknowledgementStatus.CANCELLED, decidedAt = now),
                actorId,
            )
        recorder.record(
            MemberAuditActions.ACKNOWLEDGEMENT_CANCEL,
            actorId,
            member,
            cancelled,
        )
        return cancelled.viewAt(now)
    }
}

/** Refuses a request that is no longer waiting for an answer. */
fun AcknowledgementRecord.requirePendingAt(now: Instant) {
    if (status != AcknowledgementStatus.PENDING) {
        throw ConflictException(
            code = MemberErrors.ACKNOWLEDGEMENT_NOT_PENDING,
            safeDetail = "The request has been answered or withdrawn.",
        )
    }
    if (expiredAt(now)) {
        throw ConflictException(
            code = MemberErrors.ACKNOWLEDGEMENT_EXPIRED,
            safeDetail = "The request has expired.",
        )
    }
}

/** Holds the member's standing and refuses one who may not guarantee. */
fun GuarantorEligibility.requireEligible(
    organisationId: UUID,
    memberId: UUID,
) {
    if (checkNotNull(lockForAct(organisationId, memberId)).eligible) return
    throw InvalidOperationException(
        code = MemberErrors.GUARANTOR_NOT_ELIGIBLE,
        safeDetail = "The member may not guarantee at present.",
    )
}
