package com.finaxis.platform.member.application.acknowledgement

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.member.AcknowledgementMethod
import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.GuarantorEligibility
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberDocumentRecorder
import com.finaxis.platform.member.application.MemberDocumentStore
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.NewMemberDocument
import com.finaxis.platform.member.application.UploadedFile
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.util.UUID

/** An act on one request, naming the version of the request it was read at. */
data class AcknowledgementActCommand(
    val actor: MemberActor,
    val memberId: UUID,
    val acknowledgementId: UUID,
    val rowVersion: Long,
)

/**
 * The staff acts on a member's request to agree (ADR 0062 W6). `member.capture` at the home branch
 * uploads the signed form, declines and withdraws; `member.approve` there confirms or returns it.
 * The confirmer is a second person, unless the tenant switched that off, when the uploader may
 * confirm their own form. Every act holds the member row, then the request.
 */
@Service
@Suppress("LongParameterList") // The collaborators of five acts; each is used directly.
class AcknowledgementDeskService(
    private val guard: MemberPermissionGuard,
    private val lock: AcknowledgementLock,
    private val store: MemberAcknowledgementStore,
    private val eligibility: GuarantorEligibility,
    private val switches: MakerCheckerSwitches,
    private val formSwitch: GuarantorFormSwitch,
    private val documents: MemberDocumentStore,
    private val files: DocumentStore,
    private val documentRecorder: MemberDocumentRecorder,
    private val recorder: AcknowledgementRecorder,
    private val clock: Clock,
) {
    /**
     * Stores the scan of the signed form, which then waits to be confirmed. The request and the
     * member's eligibility are checked before the file is stored, which is before any row lock
     * ([DocumentStore]), and again under it.
     */
    @Transactional
    fun recordSignedForm(
        command: AcknowledgementActCommand,
        file: UploadedFile,
    ): AcknowledgementRecord {
        val actorId = command.actor.actorId
        lock
            .preview(
                command,
                visibility(command, MemberPermissions.CAPTURE),
            ).acknowledgement
            .requireNoForm()
        val storedObjectId =
            files.store(
                command.actor.organisationId,
                file.content,
                file.contentType,
                actorId,
            )
        val hand = lock.hold(command, visibility(command, MemberPermissions.CAPTURE))
        hand.acknowledgement.requireNoForm()
        eligibility.requireEligible(hand.member.organisationId, hand.member.id)
        val form =
            documents.insert(
                hand.member.organisationId,
                hand.member.id,
                NewMemberDocument(MemberDocumentType.GUARANTOR_FORM, storedObjectId, null),
                actorId,
            )
        documentRecorder.uploaded(actorId, hand.member, form, emptyList())
        return save(
            MemberAuditActions.ACKNOWLEDGEMENT_FORM_RECORD,
            actorId,
            hand,
            hand.acknowledgement.copy(
                signedFormDocumentId = form.id,
                recordedBy = actorId,
                recordedAt = clock.instant(),
            ),
        )
    }

    /** Confirms the waiting form. */
    @Transactional
    fun confirm(command: AcknowledgementActCommand): AcknowledgementRecord {
        val actorId = command.actor.actorId
        val hand = lock.hold(command, visibility(command, MemberPermissions.APPROVE))
        requireForm(hand.acknowledgement)
        val selfApproved = hand.acknowledgement.recordedBy == actorId
        if (selfApproved) requireSelfApprovalAllowed(actorId, hand)
        eligibility.requireEligible(hand.member.organisationId, hand.member.id)
        val now = clock.instant()
        return save(
            MemberAuditActions.ACKNOWLEDGEMENT_CONFIRM,
            actorId,
            hand,
            hand.acknowledgement.copy(
                status = AcknowledgementStatus.CONFIRMED,
                method = AcknowledgementMethod.SIGNED_FORM,
                confirmedBy = actorId,
                confirmedAt = now,
                decidedAt = now,
            ),
            selfApproved,
        )
    }

    /** Sends the waiting form back: its file is destroyed and the request waits again. */
    @Transactional
    fun returnForm(command: AcknowledgementActCommand): AcknowledgementRecord {
        val actorId = command.actor.actorId
        val hand = lock.hold(command, visibility(command, MemberPermissions.APPROVE))
        requireForm(hand.acknowledgement)
        recorder.discardForm(actorId, hand.member, hand.acknowledgement)
        return save(
            MemberAuditActions.ACKNOWLEDGEMENT_FORM_RETURN,
            actorId,
            hand,
            hand.acknowledgement.copy(
                signedFormDocumentId = null,
                recordedBy = null,
                recordedAt = null,
            ),
        )
    }

    /** Records that the member declines. */
    @Transactional
    fun decline(command: AcknowledgementActCommand): AcknowledgementRecord =
        end(command, AcknowledgementStatus.DECLINED, MemberAuditActions.ACKNOWLEDGEMENT_DECLINE)

    /** Withdraws the request. */
    @Transactional
    fun cancel(command: AcknowledgementActCommand): AcknowledgementRecord =
        end(command, AcknowledgementStatus.CANCELLED, MemberAuditActions.ACKNOWLEDGEMENT_CANCEL)

    private fun end(
        command: AcknowledgementActCommand,
        status: AcknowledgementStatus,
        action: String,
    ): AcknowledgementRecord {
        val actorId = command.actor.actorId
        val hand = lock.hold(command, visibility(command, MemberPermissions.CAPTURE))
        recorder.discardForm(actorId, hand.member, hand.acknowledgement)
        return save(
            action,
            actorId,
            hand,
            hand.acknowledgement.copy(status = status, decidedAt = clock.instant()),
        )
    }

    private fun save(
        action: String,
        actorId: UUID,
        hand: AcknowledgementInHand,
        after: AcknowledgementRecord,
        selfApproved: Boolean = false,
    ): AcknowledgementRecord {
        val saved = store.update(hand.acknowledgement, after, actorId)
        recorder.record(action, actorId, hand.member, saved, selfApproved)
        return saved
    }

    private fun visibility(
        command: AcknowledgementActCommand,
        permission: String,
    ) = guard.mutationBranchVisibility(
        command.actor.actorId,
        command.actor.organisationId,
        permission,
    )

    private fun requireForm(acknowledgement: AcknowledgementRecord) {
        if (acknowledgement.formWaiting) return
        throw ConflictException(
            code = MemberErrors.ACKNOWLEDGEMENT_NO_FORM,
            safeDetail = "No signed form waits for this request.",
        )
    }

    private fun requireSelfApprovalAllowed(
        actorId: UUID,
        hand: AcknowledgementInHand,
    ) {
        if (!switches.requiresSecondPerson(hand.member.organisationId, formSwitch)) return
        recorder.denied(
            MemberAuditActions.ACKNOWLEDGEMENT_CONFIRM,
            actorId,
            hand.member,
            hand.acknowledgement,
            MemberErrors.ACKNOWLEDGEMENT_CHECKER_IS_RECORDER,
        )
        throw ForbiddenOperationException(
            code = MemberErrors.ACKNOWLEDGEMENT_CHECKER_IS_RECORDER,
            safeDetail = "A signed form is confirmed by a second person.",
        )
    }
}
