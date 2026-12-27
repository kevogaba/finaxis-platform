package com.finaxis.platform.payments.application.reconciliation

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** An exception with the statement line it is about, if it is about one. */
data class ExceptionDetails(
    val exception: ReconciliationException,
    val line: MatchableLine?,
)

/** The reads of exceptions (#579), for tenant-wide holders of `statement.view`. */
@Service
@Transactional(readOnly = true)
class ReconciliationQueryService(
    private val guard: PaymentPermissionGuard,
    private val exceptions: ReconciliationStore,
    private val lines: StatementLineMatches,
) {
    /** A page of exceptions, the oldest first. */
    @GatedRead
    fun list(
        actor: PaymentActor,
        filter: ReconciliationFilter,
        page: Int,
        size: Int,
    ): PaymentPage<ReconciliationException> {
        require(actor)
        requireValidPage(page, size)
        return exceptions.list(actor.organisationId, filter, page, size)
    }

    /** One exception. */
    @GatedRead
    fun get(
        actor: PaymentActor,
        exceptionId: UUID,
    ): ExceptionDetails {
        require(actor)
        val exception =
            exceptions.find(actor.organisationId, exceptionId) ?: throw ResourceNotFoundException()
        return ExceptionDetails(
            exception,
            exception.subject.lineId?.let { lines.find(actor.organisationId, it) },
        )
    }

    private fun require(actor: PaymentActor) =
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            PaymentPermissions.STATEMENT_VIEW,
        )
}
