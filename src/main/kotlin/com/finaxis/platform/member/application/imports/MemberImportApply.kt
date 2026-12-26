package com.finaxis.platform.member.application.imports

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.domain.ImportBatchStatus
import com.finaxis.platform.member.domain.MemberAuditActions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

private const val VALIDATION_FAILED = "validation_failed"

/**
 * Applies an approved import (#549) in **one transaction**: every member of the file or none. The
 * file is checked again first, because the register may have changed since its dry run; an error
 * then fails the batch and writes no member. A repeat finds the batch no longer `APPROVED` and
 * changes nothing. It checks no permission: only the apply job calls it.
 */
@Service
class MemberImportApply(
    private val batches: MemberImportStore,
    private val documents: DocumentStore,
    private val validation: MemberImportValidation,
    private val writer: MemberImportWriter,
    private val files: MemberImportFiles,
    private val auditService: AuditService,
) {
    /** Applies [batchId]; the batch row is held for the whole run. */
    @Transactional
    fun run(
        organisationId: UUID,
        batchId: UUID,
    ) {
        val batch = batches.find(organisationId, batchId, forUpdate = true) ?: return
        if (batch.status != ImportBatchStatus.APPROVED) return
        val approver = checkNotNull(batch.decidedBy)
        val content = documents.read(organisationId, batch.storedObjectId).content
        val result =
            try {
                validation.run(organisationId, content)
            } finally {
                content.fill(0)
            }
        val passed = result.issues.errorCount == 0
        if (passed) writer.write(batch, result.members)
        files.destroy(batch, approver)
        val closed =
            if (passed) {
                batch.copy(status = ImportBatchStatus.APPLIED, appliedAt = Instant.now())
            } else {
                failed(batch, result)
            }
        val saved = batches.update(closed, approver)
        auditService.record(
            MemberAuditCommands.importBatch(
                MemberAuditActions.IMPORT_APPLY,
                approver,
                saved,
                refusalCode = saved.failureCode,
            ),
        )
    }

    private fun failed(
        batch: MemberImportBatch,
        result: ImportValidation,
    ) = batch.copy(
        status = ImportBatchStatus.FAILED,
        failureCode = VALIDATION_FAILED,
        outcome = result.outcome(),
        report = result.issues.report(MAX_REPORTED_ISSUES),
    )
}
