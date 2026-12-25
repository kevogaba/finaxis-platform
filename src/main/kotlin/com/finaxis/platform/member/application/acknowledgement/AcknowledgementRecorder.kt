package com.finaxis.platform.member.application.acknowledgement

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberDocumentRecorder
import com.finaxis.platform.member.application.MemberDocumentStore
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.domain.MemberDocumentStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Writes the audit row of an act on a request: ids, codes and states only. And discards a signed
 * form that no longer evidences anything, destroying its file.
 */
@Component
class AcknowledgementRecorder(
    private val auditService: AuditService,
    private val documents: MemberDocumentStore,
    private val files: DocumentStore,
    private val documentRecorder: MemberDocumentRecorder,
) {
    /** A successful [action]; a [selfApproved] one is recorded HIGH (ADR 0032). */
    @Transactional(propagation = Propagation.MANDATORY)
    fun record(
        action: String,
        actorId: UUID,
        member: MemberRecord,
        acknowledgement: AcknowledgementRecord,
        selfApproved: Boolean = false,
    ) {
        val self =
            if (selfApproved) {
                mapOf<String, Any>(MemberAuditCommands.SELF_APPROVED to true)
            } else {
                emptyMap()
            }
        auditService.record(
            MemberAuditCommands.success(action, actorId, member, facts(acknowledgement) + self),
        )
    }

    /** A refused [action], kept though the caller's transaction rolls back. */
    fun denied(
        action: String,
        actorId: UUID,
        member: MemberRecord,
        acknowledgement: AcknowledgementRecord,
        refusalCode: String,
    ) {
        auditService.recordIndependently(
            MemberAuditCommands.denied(
                action,
                actorId,
                member,
                refusalCode,
                facts(acknowledgement),
            ),
        )
    }

    /** Takes the form of [acknowledgement], if it holds one, off the member and destroys it. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun discardForm(
        actorId: UUID,
        member: MemberRecord,
        acknowledgement: AcknowledgementRecord,
    ) {
        val formId = acknowledgement.signedFormDocumentId ?: return
        val form =
            documents
                .current(member.organisationId, member.id)
                .firstOrNull { it.id == formId } ?: return
        documents.end(
            member.organisationId,
            listOf(form.id),
            MemberDocumentStatus.REMOVED,
            actorId,
        )
        files.requestPurge(member.organisationId, form.storedObjectId, actorId)
        documentRecorder.removed(actorId, member, form)
    }

    private fun facts(acknowledgement: AcknowledgementRecord): Map<String, Any> =
        buildMap {
            put(MemberAuditCommands.ACKNOWLEDGEMENT_ID, acknowledgement.id.toString())
            put(MemberAuditCommands.ACKNOWLEDGEMENT_STATUS, acknowledgement.status.name)
            put(MemberAuditCommands.PURPOSE, acknowledgement.purpose.name)
            put(MemberAuditCommands.SUBJECT_ID, acknowledgement.subjectRef.toString())
            acknowledgement.method?.let { put(MemberAuditCommands.METHOD, it.name) }
        }
}
