package com.finaxis.platform.payments.application.checkoff

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentAuditCommands
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.domain.CheckoffCycleStatus
import com.finaxis.platform.payments.domain.CheckoffLine
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Reads check-off cycles, their lines and files (#575), tenant-wide: an employer's staff may belong
 * to any branch. A file names people and their payroll numbers, so it takes the permission of who
 * prepares it, and each download is audited.
 */
@Service
class CheckoffQueryService(
    private val guard: PaymentPermissionGuard,
    private val cycles: CheckoffStore,
    private val documents: DocumentStore,
    private val auditService: AuditService,
) {
    /** A page of the tenant's cycles, the latest month first. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: PaymentActor,
        filter: CheckoffFilter,
        page: Int,
        size: Int,
    ): PaymentPage<CheckoffCycle> {
        require(actor, PaymentPermissions.CHECKOFF_VIEW)
        requireValidPage(page, size)
        return cycles.list(actor.organisationId, filter, page, size)
    }

    /** One cycle; another tenant's is not found. */
    @GatedRead
    @Transactional(readOnly = true)
    fun get(
        actor: PaymentActor,
        cycleId: UUID,
    ): CheckoffCycle {
        require(actor, PaymentPermissions.CHECKOFF_VIEW)
        return find(actor, cycleId)
    }

    /** A page of the lines of the cycle's schedule; empty while it has none. */
    @GatedRead
    @Transactional(readOnly = true)
    fun lines(
        actor: PaymentActor,
        cycleId: UUID,
        excluded: Boolean?,
        page: Int,
        size: Int,
    ): PaymentPage<CheckoffLine> {
        require(actor, PaymentPermissions.CHECKOFF_VIEW)
        requireValidPage(page, size)
        return cycles.lines(find(actor, cycleId), excluded, page, size)
    }

    /** The file of the cycle's schedule. */
    @GatedRead
    @Transactional
    fun download(
        actor: PaymentActor,
        cycleId: UUID,
    ): ByteArray {
        require(actor, PaymentPermissions.CHECKOFF_PREPARE)
        val cycle = find(actor, cycleId)
        val schedule =
            cycle.schedule?.takeIf { cycle.status != CheckoffCycleStatus.CLOSED }
                ?: throw ResourceNotFoundException()
        val content = documents.read(actor.organisationId, schedule.storedObjectId).content
        auditService.record(
            PaymentAuditCommands.checkoff(
                PaymentAuditActions.CHECKOFF_DOWNLOAD,
                actor.actorId,
                cycle,
            ),
        )
        return content
    }

    private fun find(
        actor: PaymentActor,
        cycleId: UUID,
    ): CheckoffCycle =
        cycles.find(actor.organisationId, cycleId) ?: throw ResourceNotFoundException()

    private fun require(
        actor: PaymentActor,
        permission: String,
    ) = guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)
}
