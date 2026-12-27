package com.finaxis.platform.payments.application.payout

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentContentType
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.PayoutAuditCommands
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import com.finaxis.platform.payments.domain.PayoutBatchStatus
import com.finaxis.platform.payments.domain.PayoutStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The file of an approved batch, made once so that nobody is paid twice, and what became of it
 * (#572, ADR 0067 M4). Tenant-wide, as the batch is.
 */
@Service
@Transactional
class PayoutFileService(
    private val guard: PaymentPermissionGuard,
    private val batches: PayoutBatchStore,
    private val payouts: PayoutStore,
    private val checks: PayoutBatchChecks,
    private val documents: DocumentStore,
    private val auditService: AuditService,
) {
    /** Makes the file once every payout of the batch is posted, and keeps it encrypted. */
    fun export(
        actor: PaymentActor,
        batchId: UUID,
    ): PayoutBatch {
        require(actor)
        // The document store comes before any row lock, so the batch is read again under its lock.
        val seen = find(actor, batchId)
        requireReady(seen)
        val paid = batches.payoutIds(seen, PayoutStatus.ISSUED)
        val content = checks.write(seen, batches.fileLines(seen))
        val storedObjectId =
            try {
                documents.store(
                    actor.organisationId,
                    content,
                    DocumentContentType.DATA_FILE.mediaType,
                    actor.actorId,
                    setOf(DocumentContentType.DATA_FILE),
                )
            } finally {
                content.fill(0)
            }
        val approved = find(actor, batchId, forUpdate = true)
        // A payout that failed meanwhile left the batch as it was, so both are compared.
        if (approved.rowVersion != seen.rowVersion ||
            batches.payoutIds(approved, PayoutStatus.ISSUED) != paid
        ) {
            conflict(PaymentErrors.BATCH_STATE, "The batch changed while its file was made.")
        }
        val exported = batches.markExported(approved, storedObjectId, actor.actorId)
        audit(PaymentAuditActions.PAYOUT_BATCH_EXPORT, actor, exported)
        return exported
    }

    /** The file of the batch, the same one every time; each download is audited. */
    @GatedRead
    fun download(
        actor: PaymentActor,
        batchId: UUID,
    ): ByteArray {
        require(actor)
        val batch = find(actor, batchId)
        val file = batch.file ?: throw ResourceNotFoundException()
        val content = documents.read(actor.organisationId, file.storedObjectId).content
        audit(PaymentAuditActions.PAYOUT_BATCH_DOWNLOAD, actor, batch)
        return content
    }

    /** Confirms every payout of the exported batch that is still open, and settles the batch. */
    fun settle(
        actor: PaymentActor,
        batchId: UUID,
    ): PayoutBatch {
        require(actor)
        val exported = find(actor, batchId, forUpdate = true)
        if (exported.status != PayoutBatchStatus.EXPORTED) {
            conflict(PaymentErrors.BATCH_STATE, "The batch is not EXPORTED.")
        }
        batches.payoutIds(exported, PayoutStatus.ISSUED).forEach { id ->
            val issued =
                checkNotNull(payouts.find(actor.organisationId, id, forUpdate = true))
            payouts.markConfirmed(issued, externalReference = null, actor.actorId)
        }
        val settled = batches.markSettled(exported, actor.actorId)
        audit(PaymentAuditActions.PAYOUT_BATCH_SETTLE, actor, settled)
        return settled
    }

    private fun requireReady(batch: PayoutBatch) {
        if (batch.status != PayoutBatchStatus.APPROVED) {
            conflict(PaymentErrors.BATCH_STATE, "The batch is not APPROVED.")
        }
        if (batches.payoutIds(batch, PayoutStatus.APPROVED, limit = 1).isNotEmpty()) {
            conflict(
                PaymentErrors.BATCH_NOT_ISSUED,
                "A payout of the batch still waits to be posted.",
            )
        }
    }

    private fun find(
        actor: PaymentActor,
        batchId: UUID,
        forUpdate: Boolean = false,
    ): PayoutBatch =
        batches.find(actor.organisationId, batchId, forUpdate) ?: throw ResourceNotFoundException()

    private fun require(actor: PaymentActor) =
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            PaymentPermissions.PAYOUT_PREPARE,
        )

    private fun audit(
        action: String,
        actor: PaymentActor,
        batch: PayoutBatch,
    ) = auditService.record(PayoutAuditCommands.batch(action, actor.actorId, batch))
}
