package com.finaxis.platform.lending.application.payout

import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.lending.LendingPermissionGuard
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.applications.LoanApplication
import com.finaxis.platform.lending.application.applications.LoanApplicationPermissionGuard
import com.finaxis.platform.lending.application.applications.LoanApplicationStore
import com.finaxis.platform.lending.application.applications.LoanApplicationTarget
import com.finaxis.platform.lending.application.applications.LoanDecisionStore
import com.finaxis.platform.lending.application.applications.LoanInterests
import com.finaxis.platform.lending.application.applications.RouteStageStore
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.application.unseen
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.RouteStageStatus
import com.finaxis.platform.member.MemberStanding
import com.finaxis.platform.member.MemberStandings
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** An accepted application, locked, with what a payout of it goes by. */
class HeldPayout(
    val application: LoanApplication,
    val standing: MemberStanding?,
    val today: LocalDate,
)

/** Why a person may not pay a loan out. */
enum class PayerBar(
    val code: String,
    val detail: String,
) {
    /** They approved it at the last stage. */
    APPROVED_LAST(
        LoanPayoutErrors.PAYER_APPROVED,
        "Whoever approved the loan last does not pay it out.",
    ),

    /** It is their own loan, or that of somebody close to them. */
    INTERESTED(
        LoanPayoutErrors.PAYER_IS_INTERESTED,
        "The borrower, somebody who signs for them or guarantees the loan and somebody related " +
            "to them may not pay it out.",
    ),
}

/**
 * Who may pay a loan out (ADR 0069 N3, O2): somebody other than whoever approved it last, with no
 * interest in it. No setting of a tenant changes this, and a refusal is recorded `DENIED` in a
 * transaction of its own.
 */
@Component
class LoanPayerAuthority(
    private val stages: RouteStageStore,
    private val decisions: LoanDecisionStore,
    private val interests: LoanInterests,
    private val auditService: AuditService,
) {
    /** Why [actorId] may not pay [application] out, or null when they may; it records nothing. */
    fun barOf(
        actorId: UUID,
        application: LoanApplication,
        today: LocalDate,
    ): PayerBar? =
        when {
            actorId in lastApprovers(application) -> PayerBar.APPROVED_LAST
            interests.has(actorId, application, today) -> PayerBar.INTERESTED
            else -> null
        }

    /** Requires that [actor] may pay [application] out. */
    fun requireMayPay(
        actor: LendingActor,
        application: LoanApplication,
        today: LocalDate,
    ) {
        val bar = barOf(actor.actorId, application, today) ?: return
        auditService.recordIndependently(
            LendingAuditCommands.denied(
                LendingAuditActions.LOAN_PAY_OUT,
                actor.actorId,
                application,
                bar.code,
            ),
        )
        throw ForbiddenOperationException(code = bar.code, safeDetail = bar.detail)
    }

    private fun lastApprovers(application: LoanApplication) =
        stages
            .of(application)
            .filter {
                it.round == application.round && it.status == RouteStageStatus.PASSED
            }.maxBy { it.sequence }
            .let { last ->
                decisions
                    .of(application)
                    .filter { it.stageId == last.id && it.outcome.agrees }
                    .map { it.decidedBy }
            }
}

/**
 * How a payout reaches an application: `loan.disburse` at its branch. The member is locked first,
 * then the application, then the business date.
 */
@Component
class LoanPayoutPermissionGuard(
    private val guard: LendingPermissionGuard,
    private val access: LoanApplicationPermissionGuard,
    private val applications: LoanApplicationStore,
    private val authority: LoanPayerAuthority,
    private val standings: MemberStandings,
    private val tenants: LendingTenantLookup,
) {
    /** The application at the version the caller read and in one of [from], if [actor] may pay. */
    fun lock(
        actor: LendingActor,
        target: LoanApplicationTarget,
        from: Set<LoanApplicationStatus> = PAYABLE,
    ): HeldPayout {
        val organisationId = actor.organisationId
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                organisationId,
                LendingPermissions.LOAN_DISBURSE,
            )
        val seen =
            applications
                .find(organisationId, target.id, forUpdate = false)
                ?.takeIf { visibility.covers(it.branchId) }
                ?: throw unseen(visibility)
        val standing = standings.lockForAct(organisationId, seen.memberId)
        val application =
            checkNotNull(applications.find(organisationId, target.id, forUpdate = true))
        access.requireCurrent(application, target, from)
        val today = tenants.requireBusinessDate(organisationId, lock = true)
        authority.requireMayPay(actor, application, today)
        return HeldPayout(application, standing, today)
    }

    private companion object {
        val PAYABLE = setOf(LoanApplicationStatus.ACCEPTED, LoanApplicationStatus.DISBURSED)
    }
}
