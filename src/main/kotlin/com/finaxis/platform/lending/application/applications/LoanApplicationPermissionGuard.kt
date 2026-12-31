package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.lending.LendingBranchVisibility
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.unseen
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import org.springframework.stereotype.Component
import java.util.UUID

/** The application a request is about and the version it was read at. */
data class LoanApplicationTarget(
    val id: UUID,
    val rowVersion: Long,
)

/**
 * How an act reaches an application (ADR 0030): the caller holds the capture code at its branch, or
 * it is as unknown as another tenant's. An act locks the member first and the application after.
 */
@Component
class LoanApplicationPermissionGuard(
    private val guard: LendingPermissionGuard,
    private val applications: LoanApplicationStore,
    private val auditService: AuditService,
) {
    /** Where [actor] may capture; refuses, naming the code, when nowhere. */
    fun capturing(actor: LendingActor): LendingBranchVisibility =
        guard.mutationBranchVisibility(
            actor.actorId,
            actor.organisationId,
            LendingPermissions.APPLICATION_CAPTURE,
        )

    /** The application as it stands, without a lock. */
    fun find(
        actor: LendingActor,
        id: UUID,
    ): LoanApplication = reach(actor, id, forUpdate = false)

    /** The application locked at the version the caller read, in one of [states]. */
    fun lock(
        actor: LendingActor,
        target: LoanApplicationTarget,
        states: Set<LoanApplicationStatus>,
    ): LoanApplication {
        val application = reach(actor, target.id, forUpdate = true)
        requireCurrent(application, target, states)
        return application
    }

    /** Requires the version the caller read, and one of [states]. */
    fun requireCurrent(
        application: LoanApplication,
        target: LoanApplicationTarget,
        states: Set<LoanApplicationStatus>,
    ) {
        if (application.rowVersion != target.rowVersion) {
            conflict(
                LoanApplicationErrors.STALE,
                "The application changed since it was read.",
            )
        }
        if (application.status !in states) {
            conflict(
                LoanApplicationErrors.WRONG_STATE,
                "The application is not in a state that allows this.",
            )
        }
    }

    /** Requires the person who wrote it down; anyone else is recorded `DENIED`. */
    fun requireCaptor(
        actor: LendingActor,
        application: LoanApplication,
        action: String,
    ) {
        if (application.capturedBy == actor.actorId) return
        auditService.recordIndependently(
            LendingAuditCommands.denied(
                action,
                actor.actorId,
                application,
                LoanApplicationErrors.NOT_CAPTOR,
            ),
        )
        throw ForbiddenOperationException(
            code = LoanApplicationErrors.NOT_CAPTOR,
            safeDetail = "Only the person who wrote the application down may change it.",
        )
    }

    private fun reach(
        actor: LendingActor,
        id: UUID,
        forUpdate: Boolean,
    ): LoanApplication {
        val visibility = capturing(actor)
        return applications
            .find(actor.organisationId, id, forUpdate)
            ?.takeIf { visibility.covers(it.branchId) }
            ?: throw unseen(visibility)
    }
}
