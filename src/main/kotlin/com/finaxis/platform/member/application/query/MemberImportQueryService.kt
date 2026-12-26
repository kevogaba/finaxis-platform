package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.member.MemberBranchVisibility
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.MemberNumberStore
import com.finaxis.platform.member.application.imports.MemberImportBatch
import com.finaxis.platform.member.application.imports.MemberImportBatchPage
import com.finaxis.platform.member.application.imports.MemberImportStore
import com.finaxis.platform.member.domain.ImportBatchStatus
import com.finaxis.platform.member.domain.ImportFormat
import com.finaxis.platform.member.domain.ImportReportCsv
import com.finaxis.platform.member.domain.MemberPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** One batch and, for judging its legacy numbers, the number the counter would give next. */
data class MemberImportDetail(
    val batch: MemberImportBatch,
    val nextMemberNumber: Long,
)

/**
 * The gated reads of member imports: `member.import` or `member.import_approve`, tenant-wide,
 * because a file names members of any branch.
 */
@Service
class MemberImportQueryService(
    private val guard: MemberPermissionGuard,
    private val batches: MemberImportStore,
    private val numbers: MemberNumberStore,
) {
    /** A page of the society's imports, newest first. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(
        actor: MemberActor,
        status: ImportBatchStatus?,
        page: Int,
        size: Int,
    ): MemberImportBatchPage {
        requireReader(actor)
        requireValidPage(page, size)
        return batches.search(actor.organisationId, status, page, size)
    }

    /** One import with its counts. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun detail(
        actor: MemberActor,
        batchId: UUID,
    ): MemberImportDetail {
        requireReader(actor)
        return MemberImportDetail(found(actor, batchId), numbers.peekNext(actor.organisationId))
    }

    /** The dry run's findings as CSV: lines, columns and codes, never a value of the file. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun report(
        actor: MemberActor,
        batchId: UUID,
    ): String {
        requireReader(actor)
        val batch = found(actor, batchId)
        if (batch.status == ImportBatchStatus.VALIDATING) {
            throw ConflictException(
                code = MemberErrors.IMPORT_NOT_VALIDATED,
                safeDetail = "The dry run has not finished.",
            )
        }
        return ImportReportCsv.render(batch.report)
    }

    /** The column notes a file is built from. */
    @GatedRead
    @Transactional(readOnly = true)
    fun template(actor: MemberActor): String {
        requireReader(actor)
        return ImportFormat.template()
    }

    private fun found(
        actor: MemberActor,
        batchId: UUID,
    ): MemberImportBatch =
        batches.find(actor.organisationId, batchId) ?: throw ResourceNotFoundException()

    private fun requireReader(actor: MemberActor) {
        val held =
            listOf(MemberPermissions.IMPORT, MemberPermissions.IMPORT_APPROVE).firstOrNull {
                guard.branchVisibility(actor.actorId, actor.organisationId, it) ==
                    MemberBranchVisibility.TenantWide
            } ?: throw MissingPermissionException(MemberPermissions.IMPORT)
        guard.requireTenantPermission(actor.actorId, actor.organisationId, held)
    }
}
