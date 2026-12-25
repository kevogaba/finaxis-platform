package com.finaxis.platform.member.application.imports

import com.finaxis.platform.member.domain.ImportBatchStatus
import com.finaxis.platform.member.domain.ImportIssue
import java.time.Instant
import java.util.UUID

/** What a dry run found, as the batch keeps it. */
data class ImportOutcome(
    val rowCount: Int = 0,
    val memberCount: Int = 0,
    val errorCount: Int = 0,
    val warningCount: Int = 0,
    val flaggedCount: Int = 0,
    val highestLegacyNumber: Long? = null,
)

/**
 * One uploaded legacy member file. It holds no member data: the file is in the document store, and
 * [report] names lines, columns and closed codes. The string form holds no reason.
 */
data class MemberImportBatch(
    val id: UUID,
    val organisationId: UUID,
    val storedObjectId: UUID,
    val status: ImportBatchStatus,
    val outcome: ImportOutcome,
    val report: List<ImportIssue>,
    val proposedBy: UUID,
    val proposedAt: Instant,
    val rowVersion: Long,
    val decidedBy: UUID? = null,
    val decidedAt: Instant? = null,
    val decisionReason: String? = null,
    val appliedAt: Instant? = null,
    val failureCode: String? = null,
) {
    val rowCount: Int get() = outcome.rowCount

    val memberCount: Int get() = outcome.memberCount

    override fun toString(): String = "MemberImportBatch(id=$id, status=$status)"
}

/** A page of batches, newest first, without their reports. */
data class MemberImportBatchPage(
    val items: List<MemberImportBatch>,
    val totalItems: Long,
)

/** The persistence port of `member_import_batch` (`V96`). Every method is scoped to one tenant. */
interface MemberImportStore {
    /** Inserts a `VALIDATING` batch; null when the tenant already has an open one. */
    fun insert(
        organisationId: UUID,
        storedObjectId: UUID,
        actorId: UUID,
    ): MemberImportBatch?

    /** The batch [id], locked `FOR UPDATE` when [forUpdate], or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): MemberImportBatch?

    /** Writes the state of the locked [after] and bumps its version; returns it as stored. */
    fun update(
        after: MemberImportBatch,
        actorId: UUID,
    ): MemberImportBatch

    /** A page of the tenant's batches in [status], or in any state. Reports are not read. */
    fun search(
        organisationId: UUID,
        status: ImportBatchStatus?,
        page: Int,
        size: Int,
    ): MemberImportBatchPage
}
