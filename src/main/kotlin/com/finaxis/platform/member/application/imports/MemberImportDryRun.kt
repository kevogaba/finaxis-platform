package com.finaxis.platform.member.application.imports

import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.member.domain.ImportBatchStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** The most findings one batch keeps; its counts cover all of them. */
const val MAX_REPORTED_ISSUES = 5_000

/**
 * The dry run of an uploaded file (#549), run by a job inside the tenant's data scope. It writes
 * the findings on the batch and nothing to the register. A file with errors is destroyed at once,
 * since it can never be approved.
 */
@Service
class MemberImportDryRun(
    private val batches: MemberImportStore,
    private val documents: DocumentStore,
    private val validation: MemberImportValidation,
) {
    /**
     * Judges the batch if it still waits for it; a withdrawn or already judged one is left alone,
     * so running it twice changes nothing. The batch row is held for the whole run.
     */
    @Transactional
    fun run(
        organisationId: UUID,
        batchId: UUID,
    ) {
        val batch = batches.find(organisationId, batchId, forUpdate = true) ?: return
        if (batch.status != ImportBatchStatus.VALIDATING) return
        val content = documents.read(organisationId, batch.storedObjectId).content
        val result =
            try {
                validation.run(organisationId, content)
            } finally {
                content.fill(0)
            }
        val issues = result.issues
        val passed = issues.errorCount == 0
        if (!passed) {
            documents.requestPurge(organisationId, batch.storedObjectId, batch.proposedBy)
        }
        batches.update(
            batch.copy(
                status = if (passed) ImportBatchStatus.PENDING else ImportBatchStatus.INVALID,
                outcome =
                    ImportOutcome(
                        rowCount = result.rowCount,
                        memberCount = result.memberCount,
                        errorCount = issues.errorCount,
                        warningCount = issues.warningCount,
                        flaggedCount = issues.flaggedCount,
                        highestLegacyNumber = result.highestLegacyNumber,
                    ),
                report = issues.report(MAX_REPORTED_ISSUES),
            ),
            batch.proposedBy,
        )
    }
}
