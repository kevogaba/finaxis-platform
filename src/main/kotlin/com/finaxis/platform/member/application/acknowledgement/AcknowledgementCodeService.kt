package com.finaxis.platform.member.application.acknowledgement

import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.AcknowledgementMethod
import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.GuarantorEligibility
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

/**
 * The staff acts on a request's SMS code (ADR 0062 W6): send another, and type in the one the
 * member received. Both need `member.capture` at the home branch. The code is the member's own
 * proof, so no second person confirms it.
 */
@Service
@Suppress("LongParameterList") // The collaborators of two acts; each is used directly.
class AcknowledgementCodeService(
    private val guard: MemberPermissionGuard,
    private val lock: AcknowledgementLock,
    private val store: MemberAcknowledgementStore,
    private val codes: AcknowledgementCodes,
    private val eligibility: GuarantorEligibility,
    private val recorder: AcknowledgementRecorder,
    private val clock: Clock,
) {
    /** Ends the code held, with its tries, and sends a new one. */
    @Transactional
    fun resend(command: AcknowledgementActCommand): AcknowledgementRecord {
        val hand = lock.hold(command, visibility(command))
        val held = hand.acknowledgement
        held.requireNoForm()
        val organisationId = hand.member.organisationId
        if (!codes.canReach(organisationId, hand.member.id)) {
            throw ConflictException(
                code = MemberErrors.ACKNOWLEDGEMENT_SMS_UNAVAILABLE,
                safeDetail = "No text message can reach the member. Use a signed form.",
            )
        }
        if (store.codeState(organisationId, held.id).codesSent >= AcknowledgementCodes.MAX_CODES) {
            throw ConflictException(
                code = MemberErrors.ACKNOWLEDGEMENT_CODE_LIMIT,
                safeDetail = "Every code of this request has been sent. Use a signed form.",
            )
        }
        eligibility.requireEligible(organisationId, hand.member.id)
        val actorId = command.actor.actorId
        val saved = store.update(held, held, actorId)
        codes.send(saved)
        recorder.record(
            MemberAuditActions.ACKNOWLEDGEMENT_CODE_SEND,
            actorId,
            hand.member,
            saved,
        )
        return saved
    }

    /**
     * Confirms the request with the code the member received. A try is taken before any row lock
     * and kept whatever follows, so that guesses are counted even though the refusal rolls the
     * act back.
     */
    @Transactional
    fun confirm(
        command: AcknowledgementActCommand,
        code: String,
    ): AcknowledgementRecord {
        val actorId = command.actor.actorId
        val seen = lock.preview(command, visibility(command))
        requireLiveCode(seen.acknowledgement)
        val organisationId = seen.member.organisationId
        val id = seen.acknowledgement.id
        if (!store.reserveAttempt(organisationId, id, AcknowledgementCodes.MAX_ATTEMPTS)) {
            // Reports what moved instead, if the request is no longer the one seen.
            lock.hold(command, visibility(command))
            throw refused(
                actorId,
                seen,
                ConflictException(
                    code = MemberErrors.ACKNOWLEDGEMENT_CODE_EXHAUSTED,
                    safeDetail = "The code takes no more tries. Send another.",
                ),
            )
        }
        val hand = lock.hold(command, visibility(command))
        val hmac = requireLiveCode(hand.acknowledgement)
        if (!codes.matches(organisationId, id, code, hmac)) {
            throw refused(
                actorId,
                hand,
                InvalidOperationException(
                    code = MemberErrors.ACKNOWLEDGEMENT_CODE_WRONG,
                    safeDetail = "That is not the code that was sent.",
                ),
            )
        }
        eligibility.requireEligible(organisationId, hand.member.id)
        store.releaseAttempt(organisationId, id)
        store.holdCode(organisationId, id, null, null)
        val confirmed =
            store.update(
                hand.acknowledgement,
                hand.acknowledgement.copy(
                    status = AcknowledgementStatus.CONFIRMED,
                    method = AcknowledgementMethod.SMS_CODE,
                    decidedAt = clock.instant(),
                ),
                actorId,
            )
        recorder.record(
            MemberAuditActions.ACKNOWLEDGEMENT_CONFIRM,
            actorId,
            hand.member,
            confirmed,
        )
        return confirmed
    }

    private fun visibility(command: AcknowledgementActCommand) =
        guard.mutationBranchVisibility(
            command.actor.actorId,
            command.actor.organisationId,
            MemberPermissions.CAPTURE,
        )

    /** The MAC of the code that can still be typed in. */
    private fun requireLiveCode(acknowledgement: AcknowledgementRecord): ByteArray {
        acknowledgement.requireNoForm()
        val state = store.codeState(acknowledgement.organisationId, acknowledgement.id)
        val hmac =
            state.hmac
                ?: throw ConflictException(
                    code = MemberErrors.ACKNOWLEDGEMENT_NO_CODE,
                    safeDetail = "No code waits to be typed in.",
                )
        if (!clock.instant().isBefore(checkNotNull(state.expiresAt))) {
            throw ConflictException(
                code = MemberErrors.ACKNOWLEDGEMENT_CODE_EXPIRED,
                safeDetail = "The code has expired. Send another.",
            )
        }
        return hmac
    }

    private fun refused(
        actorId: UUID,
        hand: AcknowledgementInHand,
        refusal: ApplicationException,
    ): ApplicationException {
        recorder.denied(
            MemberAuditActions.ACKNOWLEDGEMENT_CONFIRM,
            actorId,
            hand.member,
            hand.acknowledgement,
            refusal.code,
        )
        return refusal
    }
}
