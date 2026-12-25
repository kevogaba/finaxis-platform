package com.finaxis.platform.member.application

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberDocumentStatus
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Writes the audit row and the change-log rows of a change to a member's documents. The expiry date
 * and the payment reference are recorded masked, and nothing of a file is recorded.
 */
@Component
class MemberDocumentRecorder(
    private val auditService: AuditService,
    private val changes: ConfigurationChangeRecorder,
) {
    /** A new current document; [superseded] are the files it replaced. */
    fun uploaded(
        actorId: UUID,
        member: MemberRecord,
        added: MemberDocument,
        superseded: List<MemberDocument>,
    ) {
        audit(MemberAuditActions.DOCUMENT_UPLOAD, actorId, member, added)
        superseded.forEach { ended(actorId, member, it, MemberDocumentStatus.SUPERSEDED) }
        val columns =
            listOfNotNull(
                ColumnChange.added("document_type", added.type),
                ColumnChange.added("status", MemberDocumentStatus.CURRENT),
                added.expiresOn?.let { ColumnChange.added("expires_on", it, sensitive = true) },
            )
        change(actorId, member, added.id, columns)
    }

    /**
     * The files a member change [applied] and those they replaced, in the change log under
     * [approverId]. The approval's own audit row covers them.
     */
    fun applied(
        approverId: UUID,
        member: MemberRecord,
        applied: List<MemberDocument>,
        replaced: List<MemberDocument>,
    ) {
        replaced.forEach {
            change(
                approverId,
                member,
                it.id,
                listOfNotNull(
                    ColumnChange.diff(
                        "status",
                        MemberDocumentStatus.CURRENT,
                        MemberDocumentStatus.SUPERSEDED,
                    ),
                ),
                approverId,
            )
        }
        applied.forEach {
            change(
                approverId,
                member,
                it.id,
                listOfNotNull(
                    ColumnChange.diff(
                        "status",
                        MemberDocumentStatus.PROPOSED,
                        MemberDocumentStatus.CURRENT,
                    ),
                ),
                approverId,
            )
        }
    }

    /** A changed expiry date or payment reference. */
    fun updated(
        actorId: UUID,
        member: MemberRecord,
        before: MemberDocument,
        after: MemberDocument,
    ) {
        audit(MemberAuditActions.DOCUMENT_UPDATE, actorId, member, after)
        val columns =
            listOfNotNull(
                ColumnChange.diff("expires_on", before.expiresOn, after.expiresOn, true),
                ColumnChange.diff(
                    "payment_reference",
                    before.paymentReference,
                    after.paymentReference,
                    true,
                ),
            )
        if (columns.isNotEmpty()) change(actorId, member, after.id, columns)
    }

    /** A removed document. */
    fun removed(
        actorId: UUID,
        member: MemberRecord,
        document: MemberDocument,
    ) {
        audit(MemberAuditActions.DOCUMENT_REMOVE, actorId, member, document)
        ended(actorId, member, document, MemberDocumentStatus.REMOVED)
    }

    private fun ended(
        actorId: UUID,
        member: MemberRecord,
        document: MemberDocument,
        status: MemberDocumentStatus,
    ) {
        val columns =
            listOfNotNull(ColumnChange.diff("status", MemberDocumentStatus.CURRENT, status))
        change(actorId, member, document.id, columns)
    }

    private fun audit(
        action: String,
        actorId: UUID,
        member: MemberRecord,
        document: MemberDocument,
    ) {
        auditService.record(
            MemberAuditCommands.success(action, actorId, member, documentAuditFacts(document)),
        )
    }

    private fun change(
        actorId: UUID,
        member: MemberRecord,
        documentId: UUID,
        columns: List<ColumnChange>,
        approvedBy: UUID? = null,
    ) {
        changes.record(
            ConfigurationChange(
                organisationId = member.organisationId,
                actorId = actorId,
                module = "member",
                entityType = "MEMBER_DOCUMENT",
                entityId = documentId,
                tableAffected = "member_document",
                columns = columns,
                branchId = member.homeBranchId,
                approvedBy = approvedBy,
            ),
        )
    }
}

/** Which document an act was on: its id and type, never its content or reference. */
fun documentAuditFacts(document: MemberDocument): Map<String, Any> =
    mapOf(
        MemberAuditCommands.DOCUMENT_ID to document.id.toString(),
        MemberAuditCommands.DOCUMENT_TYPE to document.type.name,
    )
