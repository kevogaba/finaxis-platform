package com.finaxis.platform.member.application.imports

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentContentType
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.application.requireStatedReason
import com.finaxis.platform.member.domain.ImportBatchStatus
import com.finaxis.platform.member.domain.MemberAuditActions
import com.finaxis.platform.member.domain.MemberImportApproved
import com.finaxis.platform.member.domain.MemberImportUploaded
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** An act on one batch, naming the version the caller read. */
data class MemberImportActCommand(
    val actor: MemberActor,
    val batchId: UUID,
    val rowVersion: Long,
)

/** A rejection and why. The string form holds no reason. */
data class RejectMemberImportCommand(
    val act: MemberImportActCommand,
    val reason: String,
) {
    init {
        requireStatedReason(reason)
    }

    override fun toString(): String = "RejectMemberImportCommand(batch=${act.batchId})"
}

/** What an upload and a decision use besides the batch itself. */
@Component
class MemberImportFiles(
    private val documents: DocumentStore,
    private val events: TransitionEventPublisher,
    private val businessDates: MemberBusinessDateLookup,
) {
    /**
     * Keeps [content] encrypted. **Call it first in the transaction, before any row lock.** The
     * dry run needs the business date, so a society without one is refused here.
     */
    fun store(
        actor: MemberActor,
        content: ByteArray,
    ): UUID {
        if (businessDates.currentBusinessDate(actor.organisationId) == null) {
            throw ConflictException(
                code = MemberErrors.BUSINESS_DATE_MISSING,
                safeDetail = "The organisation has no business date.",
            )
        }
        return documents.store(
            actor.organisationId,
            content,
            DocumentContentType.CSV.mediaType,
            actor.actorId,
            setOf(DocumentContentType.CSV),
        )
    }

    /** Asks for the dry run, after the commit. */
    fun uploaded(batch: MemberImportBatch) =
        events.publish(MemberImportUploaded(batch.organisationId, batch.id))

    /** Asks for the batch to be applied, after the commit. */
    fun approved(batch: MemberImportBatch) =
        events.publish(MemberImportApproved(batch.organisationId, batch.id))

    /** Destroys the file's key in the caller's transaction. */
    fun destroy(
        batch: MemberImportBatch,
        actorId: UUID,
    ) = documents.requestPurge(batch.organisationId, batch.storedObjectId, actorId)
}

/**
 * Uploads a legacy member file and takes it back, approves it or refuses it (#549).
 * `member.import` uploads and withdraws, `member.import_approve` approves and rejects, both
 * tenant-wide, because a file names any branch. The file is destroyed as soon as the batch leaves
 * its open states. An approved file is applied by [MemberImportApply], in a job.
 */
@Service
class MemberImportService(
    private val guard: MemberPermissionGuard,
    private val batches: MemberImportStore,
    private val files: MemberImportFiles,
    private val auditService: AuditService,
    private val secondPerson: MemberImportSecondPerson,
) {
    /** Stores the file and asks for its dry run; a society has one open import at a time. */
    @Transactional
    fun upload(
        actor: MemberActor,
        content: ByteArray,
    ): MemberImportBatch {
        require(actor, MemberPermissions.IMPORT)
        val storedObjectId = files.store(actor, content)
        val batch =
            batches.insert(actor.organisationId, storedObjectId, actor.actorId)
                ?: throw ConflictException(
                    code = MemberErrors.IMPORT_ALREADY_OPEN,
                    safeDetail = "The society's open import is finished or withdrawn first.",
                )
        files.uploaded(batch)
        record(MemberAuditActions.IMPORT_UPLOAD, actor, batch)
        return batch
    }

    /**
     * Takes back an open import, by its author. An approved one too, so that a batch whose apply
     * keeps failing does not block the next; one being applied makes this wait, then refuse.
     */
    @Transactional
    fun withdraw(command: MemberImportActCommand): MemberImportBatch {
        val actor = command.actor
        require(actor, MemberPermissions.IMPORT)
        val batch =
            hold(
                command,
                ImportBatchStatus.VALIDATING,
                ImportBatchStatus.PENDING,
                ImportBatchStatus.APPROVED,
            )
        if (batch.proposedBy != actor.actorId) {
            deny(
                MemberAuditActions.IMPORT_WITHDRAW,
                actor,
                batch,
                MemberErrors.IMPORT_NOT_AUTHOR,
                "Only whoever uploaded the file may withdraw it.",
            )
        }
        val withdrawn = close(batch, ImportBatchStatus.WITHDRAWN, actor, null)
        record(MemberAuditActions.IMPORT_WITHDRAW, actor, withdrawn)
        return withdrawn
    }

    /**
     * Approves an import that passed its dry run, by a second person unless the tenant's switch
     * is off, and asks for it to be applied.
     */
    @Transactional
    fun approve(command: MemberImportActCommand): MemberImportBatch {
        val actor = command.actor
        require(actor, MemberPermissions.IMPORT_APPROVE)
        val batch = hold(command, ImportBatchStatus.PENDING)
        requireSecondPerson(MemberAuditActions.IMPORT_APPROVE, actor, batch)
        val approved =
            batches.update(
                batch.copy(
                    status = ImportBatchStatus.APPROVED,
                    decidedBy = actor.actorId,
                    decidedAt = Instant.now(),
                ),
                actor.actorId,
            )
        files.approved(approved)
        record(MemberAuditActions.IMPORT_APPROVE, actor, approved, selfApproval(approved, actor))
        return approved
    }

    /**
     * Refuses an import that passed its dry run, with a reason, by a second person unless the
     * tenant's switch is off.
     */
    @Transactional
    fun reject(command: RejectMemberImportCommand): MemberImportBatch {
        val actor = command.act.actor
        require(actor, MemberPermissions.IMPORT_APPROVE)
        val batch = hold(command.act, ImportBatchStatus.PENDING)
        requireSecondPerson(MemberAuditActions.IMPORT_REJECT, actor, batch)
        val rejected = close(batch, ImportBatchStatus.REJECTED, actor, command.reason)
        val facts =
            selfApproval(rejected, actor) +
                (MemberAuditCommands.REASON_LENGTH to command.reason.length)
        record(MemberAuditActions.IMPORT_REJECT, actor, rejected, facts)
        return rejected
    }

    private fun requireSecondPerson(
        action: String,
        actor: MemberActor,
        batch: MemberImportBatch,
    ) {
        if (batch.proposedBy == actor.actorId && secondPerson.requiredBy(actor.organisationId)) {
            deny(
                action,
                actor,
                batch,
                MemberErrors.IMPORT_CHECKER_IS_AUTHOR,
                "An import is decided by a second person.",
            )
        }
    }

    private fun selfApproval(
        batch: MemberImportBatch,
        actor: MemberActor,
    ): Map<String, Any> =
        if (batch.proposedBy == actor.actorId) {
            mapOf(MemberAuditCommands.SELF_APPROVED to true)
        } else {
            emptyMap()
        }

    private fun require(
        actor: MemberActor,
        permission: String,
    ) = guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)

    private fun hold(
        command: MemberImportActCommand,
        vararg from: ImportBatchStatus,
    ): MemberImportBatch {
        val batch =
            batches.find(command.actor.organisationId, command.batchId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        val refusal =
            when {
                batch.status !in from -> {
                    MemberErrors.IMPORT_NOT_OPEN to
                        "The import is not in a state this act starts from."
                }

                batch.rowVersion != command.rowVersion -> {
                    MemberErrors.IMPORT_STALE to "The import was written since it was read."
                }

                else -> {
                    null
                }
            }
        if (refusal != null) {
            throw ConflictException(code = refusal.first, safeDetail = refusal.second)
        }
        return batch
    }

    private fun close(
        batch: MemberImportBatch,
        status: ImportBatchStatus,
        actor: MemberActor,
        reason: String?,
    ): MemberImportBatch {
        files.destroy(batch, actor.actorId)
        return batches.update(
            batch.copy(
                status = status,
                decidedBy = actor.actorId,
                decidedAt = Instant.now(),
                decisionReason = reason,
            ),
            actor.actorId,
        )
    }

    private fun deny(
        action: String,
        actor: MemberActor,
        batch: MemberImportBatch,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            MemberAuditCommands.importBatch(action, actor.actorId, batch, refusalCode = code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }

    private fun record(
        action: String,
        actor: MemberActor,
        batch: MemberImportBatch,
        facts: Map<String, Any> = emptyMap(),
    ) {
        auditService.record(
            MemberAuditCommands.importBatch(action, actor.actorId, batch, facts),
        )
    }
}
