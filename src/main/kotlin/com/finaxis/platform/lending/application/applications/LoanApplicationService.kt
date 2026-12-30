package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.product.LoanProduct
import com.finaxis.platform.lending.application.product.LoanProductStores
import com.finaxis.platform.lending.application.product.LoanProductVersion
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.application.requireReason
import com.finaxis.platform.lending.application.security.LoanPledges
import com.finaxis.platform.lending.application.security.PledgedLoan
import com.finaxis.platform.lending.application.unseen
import com.finaxis.platform.lending.domain.ApplicantFinances
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LoanApplicationRules
import com.finaxis.platform.lending.domain.LoanApplicationStatus
import com.finaxis.platform.lending.domain.LoanApplicationTransition
import com.finaxis.platform.lending.domain.LoanChange
import com.finaxis.platform.lending.domain.LoanRequest
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** An application to write down for a member. */
class StartLoanApplicationCommand(
    val memberId: UUID,
    val productId: UUID,
    val request: LoanRequest,
    val finances: ApplicantFinances?,
    /** The running loan it is about; null for a loan of its own. */
    val change: LoanChange? = null,
)

/** What a draft is to say from now on; with null [finances] those stay as they are. */
class AmendLoanApplicationCommand(
    val target: LoanApplicationTarget,
    val request: LoanRequest,
    val finances: ApplicantFinances?,
)

/**
 * Writes loan applications down, changes them while they are drafts and takes them back (#608, ADR
 * 0069 N4): `loan_application.capture` at the member's home branch, or at the branch of the loan
 * that is to change. Only the captor changes a draft; anyone who may capture there takes it back.
 */
@Service
@Suppress("LongParameterList") // What an application is written down for, with and as.
class LoanApplicationService(
    private val access: LoanApplicationPermissionGuard,
    private val applicants: LoanApplicants,
    private val products: LoanProductStores,
    private val changes: LoanChangeChecks,
    private val tenants: LendingTenantLookup,
    private val records: LoanApplicationRecords,
    private val pledges: LoanPledges,
    private val auditService: AuditService,
) {
    /** Writes a draft down under the terms in force today. It need not be complete. */
    @Transactional
    fun start(
        actor: LendingActor,
        command: StartLoanApplicationCommand,
    ): LoanApplication {
        val organisationId = actor.organisationId
        val visibility = access.capturing(actor)
        val loan = command.change?.let { changes.loanOf(organisationId, it) }
        val member =
            applicants
                .hold(organisationId, command.memberId)
                ?.takeIf { visibility.covers(loan?.branchId ?: it.homeBranchId) }
                ?: throw unseen(visibility)
        applicants.requireKept(member)
        val product =
            products.products.find(organisationId, command.productId) ?: invalid(
                LoanApplicationErrors.PRODUCT_NOT_FOUND,
                "The organisation has no such loan product.",
                "loan_product_id",
            )
        requireSound(command.request, command.finances, product.currencyCode)
        val version = termsOf(command, loan, product)
        val new =
            NewLoanApplication(
                organisationId = organisationId,
                memberId = command.memberId,
                branchId = loan?.branchId ?: member.homeBranchId,
                productVersionId = version.id,
                request = command.request,
                finances = command.finances,
                change = command.change,
            )
        val application =
            try {
                records.applications.insert(new, actor.actorId)
            } catch (ex: DuplicateKeyException) {
                conflict(
                    LoanApplicationErrors.CHANGE_PENDING,
                    "Another open application is about the same loan.",
                    ex,
                )
            }
        return recorded(LendingAuditActions.APPLICATION_START, actor, application)
    }

    private fun termsOf(
        command: StartLoanApplicationCommand,
        loan: LoanAccount?,
        product: LoanProduct,
    ): LoanProductVersion {
        val today = tenants.requireBusinessDate(product.organisationId)
        val change = command.change
        if (change != null) {
            val running = changes.requireRunning(loan, command.memberId)
            return changes.termsFor(change, running, product.id, today)
        }
        return products.versions.inForce(product.organisationId, product.id, today) ?: conflict(
            LoanApplicationErrors.PRODUCT_NOT_IN_FORCE,
            "No approved terms of the product are in force.",
        )
    }

    /** Replaces what a draft says, by the person who wrote it down. */
    @Transactional
    fun amend(
        actor: LendingActor,
        command: AmendLoanApplicationCommand,
    ): LoanApplication {
        val seen = access.find(actor, command.target.id)
        val member = applicants.hold(actor.organisationId, seen.memberId)
        val draft = access.lock(actor, command.target, setOf(LoanApplicationStatus.DRAFT))
        access.requireCaptor(actor, draft, LendingAuditActions.APPLICATION_AMEND)
        applicants.requireKept(member)
        requireSound(command.request, command.finances, draft.currencyCode)
        val changed =
            records.applications.amend(draft, command.request, command.finances, actor.actorId)
        return recorded(LendingAuditActions.APPLICATION_AMEND, actor, changed)
    }

    /**
     * Takes an application back, turns its offer down, or gives up an accepted loan of which
     * nothing was paid out, because the applicant asks so. What they pledged for it is free again.
     */
    @Transactional
    fun withdraw(
        actor: LendingActor,
        target: LoanApplicationTarget,
        reason: String?,
    ): LoanApplication {
        val why = requireReason(reason)
        val application = access.lock(actor, target, WITHDRAWN_FROM.keys)
        records.stages.skipRest(application, actor.actorId)
        pledges.lowerTo(PledgedLoan.of(application), BigDecimal.ZERO, actor.actorId)
        val withdrawn =
            records.states.apply(
                actor.actorId,
                application,
                WITHDRAWN_FROM.getValue(application.status),
                application.copy(statusReason = why),
            )
        return recorded(LendingAuditActions.APPLICATION_WITHDRAW, actor, withdrawn)
    }

    private fun recorded(
        action: String,
        actor: LendingActor,
        application: LoanApplication,
    ): LoanApplication {
        auditService.record(LendingAuditCommands.created(action, actor.actorId, application))
        return application
    }

    private fun requireSound(
        request: LoanRequest,
        finances: ApplicantFinances?,
        currencyCode: String,
    ) {
        val problem =
            LoanApplicationRules.problemWith(request, currencyCode)
                ?: finances?.let { LoanApplicationRules.problemWith(it, currencyCode) }
                ?: return
        invalid(LoanApplicationErrors.INVALID, problem.detail, problem.field)
    }

    private companion object {
        val WITHDRAWN_FROM =
            mapOf(
                LoanApplicationStatus.DRAFT to LoanApplicationTransition.WITHDRAW,
                LoanApplicationStatus.IN_REVIEW to LoanApplicationTransition.WITHDRAW_IN_REVIEW,
                LoanApplicationStatus.OFFERED to LoanApplicationTransition.WITHDRAW_OFFERED,
                LoanApplicationStatus.ACCEPTED to LoanApplicationTransition.WITHDRAW_ACCEPTED,
            )
    }
}
