package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.insider.InsiderLookup
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.application.product.LoanProductVersionStore
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanApplicationTransition
import com.finaxis.platform.lending.domain.LoanFlag
import com.finaxis.platform.member.MemberStandings
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What a submission reads about the tenant's set-up. */
@Component
@Suppress("LongParameterList") // A submission fixes everything that a round goes by.
class LoanSubmissionFacts(
    private val versions: LoanProductVersionStore,
    private val insiders: InsiderLookup,
    private val planner: LoanRoutePlanner,
    private val quotes: LoanApplicationQuotes,
    private val changes: LoanChangeChecks,
    private val tenants: LendingTenantLookup,
) {
    /** The open business date of the tenant, held until the transaction ends. */
    fun today(organisationId: UUID): LocalDate =
        tenants.requireBusinessDate(organisationId, lock = true)

    /**
     * The terms of the application's product in force [today]: those a new round goes by. One
     * that is about a running loan needs that to run still, and its amount to reach what is owed.
     */
    fun terms(
        application: LoanApplication,
        today: LocalDate,
    ): LoanProductVersion {
        val organisationId = application.organisationId
        val captured =
            checkNotNull(versions.find(organisationId, application.productVersionId))
        application.change?.let { change ->
            val loan =
                changes.requireRunning(
                    changes.loanOf(organisationId, change),
                    application.memberId,
                )
            changes.requireCovered(change, loan, application.request.amount)
            return changes.termsFor(change, loan, captured.productId, today)
        }
        return versions.inForce(organisationId, captured.productId, today) ?: conflict(
            LoanApplicationErrors.PRODUCT_NOT_IN_FORCE,
            "No approved terms of the product are in force.",
        )
    }

    /** The loan [application] asks for under [version], with the terms that apply to it. */
    fun quote(
        application: LoanApplication,
        version: LoanProductVersion,
        today: LocalDate,
    ): QuotedApplication =
        quotes.of(
            application.copy(productVersionId = version.id),
            application.request.amount,
            today,
        )

    /**
     * What is known before the appraisal: whether the applicant is an insider, by the register or
     * their own word, and what becomes of an earlier loan.
     */
    fun flags(
        application: LoanApplication,
        today: LocalDate,
    ): Set<LoanFlag> {
        val insider =
            application.request.insiderDeclared == true ||
                insiders.isCurrent(application.organisationId, application.memberId, today)
        return setOfNotNull(LoanFlag.INSIDER.takeIf { insider }, application.change?.flag)
    }

    /** The route of a loan of [principal] under [version]. */
    fun route(
        version: LoanProductVersion,
        today: LocalDate,
        principal: BigDecimal,
        flags: Set<LoanFlag>,
    ): PlannedRoute = planner.plan(version.organisationId, version.terms, today, principal, flags)
}

/** Hands an application in: it is checked, its route is fixed and its first stage opens. */
@Service
class LoanSubmissionService(
    private val access: LoanApplicationPermissionGuard,
    private val standings: MemberStandings,
    private val checks: LoanSubmissionChecks,
    private val facts: LoanSubmissionFacts,
    private val records: LoanApplicationRecords,
    private val auditService: AuditService,
) {
    /**
     * Submits a draft under the terms in force today: `loan_application.capture` at its branch.
     * The member is locked before the application.
     */
    @Transactional
    fun submit(
        actor: LendingActor,
        target: LoanApplicationTarget,
    ): LoanApplication {
        val organisationId = actor.organisationId
        val seen = access.find(actor, target.id)
        val standing = standings.lockForAct(organisationId, seen.memberId)
        val draft = access.lock(actor, target, setOf(LoanApplicationStatus.DRAFT))
        val today = facts.today(organisationId)
        checks.requireEligible(standing)
        checks.requireComplete(
            organisationId,
            draft.request,
            records.applications.finances(draft),
            today,
        )
        val version = facts.terms(draft, today)
        val quoted = facts.quote(draft, version, today)
        val flags = facts.flags(draft, today)
        val route = facts.route(quoted.version, today, quoted.quote.principal, flags)
        val submitted =
            records.states.apply(
                actor.actorId,
                draft,
                LoanApplicationTransition.SUBMIT,
                draft.copy(
                    productVersionId = version.id,
                    round = draft.round + 1,
                    flags = flags,
                    review = LoanReview(),
                    submission =
                        LoanSubmission(
                            submittedBy = actor.actorId,
                            submittedOn = today,
                            decideBy = checks.decideBy(organisationId, today),
                            approvalPolicyId = route.approvalPolicyId,
                        ),
                    statusReason = null,
                ),
            )
        records.stages.insert(submitted, route.stages, actor.actorId)
        val inReview =
            records.states.apply(
                actor.actorId,
                submitted,
                LoanApplicationTransition.OPEN_REVIEW,
            )
        auditService.record(
            LendingAuditCommands.created(
                LendingAuditActions.APPLICATION_SUBMIT,
                actor.actorId,
                inReview,
            ),
        )
        return inReview
    }
}
