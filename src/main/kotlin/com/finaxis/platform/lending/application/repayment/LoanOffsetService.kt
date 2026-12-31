package com.finaxis.platform.lending.application.repayment

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanAccountErrors
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.LendingAuditActions
import com.finaxis.platform.lending.domain.LoanReferences
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** What an act on an offset did: the request and the loan. */
data class LoanOffset(
    val offsetId: UUID,
    val loan: LoanAccount,
)

/**
 * Pays loans from the borrower's deposits or shares (#611, ADR 0069 N12): one officer asks and
 * another approves. `deposits` and `shares` keep the request, hold it to the notice the law asks
 * for and to the second person, and check that the officer may act on that account too; it is
 * rejected and withdrawn there. It joins the posting transaction of its caller.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // Who may ask, both sides of an offset and its record.
class LoanOffsetService(
    private val access: LoanOffsetPermissionGuard,
    private val sources: LoanOffsetSources,
    private val postings: LoanRepaymentPostings,
    private val reader: LoanRepaymentReader,
    private val tenants: LendingTenantLookup,
    private val auditService: AuditService,
) {
    /** Asks for [command]. Nothing moves yet. */
    fun ask(
        actor: LendingActor,
        command: AskLoanOffsetCommand,
    ): LoanOffset {
        val seen = access.read(actor, command.loanId)
        requirePlan(seen, command.amount)
        requireStaff(actor.organisationId, command.account.shares)
        val id = sources.ask(seen.loan, command, actor.actorId)
        val asked = checkNotNull(sources.pending(actor.organisationId, id))
        if (asked.memberId != seen.loan.memberId) {
            conflict(
                LoanRepaymentErrors.OFFSET_OF_ANOTHER_MEMBER,
                "The account is not the borrower's.",
            )
        }
        audit(actor, seen.loan, id, "REQUESTED")
        return LoanOffset(id, seen.loan)
    }

    /** Approves the request [offsetId] about the loan [loanId], which pays the loan. */
    fun approve(
        actor: LendingActor,
        loanId: UUID,
        offsetId: UUID,
    ): LoanOffset {
        val held = access.hold(actor, loanId)
        val pending =
            sources
                .pending(actor.organisationId, offsetId)
                ?.takeIf { it.loanReference == loanId.toString() }
                ?.takeIf { it.memberId == held.loan.memberId }
                ?: conflict(
                    LoanRepaymentErrors.OFFSET_NOT_WAITING,
                    "No such request waits for this loan.",
                )
        val plan = requirePlan(held, pending.amount)
        postings.charge(held, plan, LoanReferences.offset(offsetId), actor.actorId)
        val paid = sources.approve(held.loan, pending, plan.parts, actor.actorId)
        postings.offset(held, plan, pending, paid, actor.actorId)
        audit(actor, held.loan, offsetId, "APPROVED")
        return LoanOffset(offsetId, checkNotNull(reader.find(actor.organisationId, loanId)))
    }

    private fun requireStaff(
        organisationId: UUID,
        shares: SharesTaken?,
    ) {
        // In one order, so that two requests never wait for each other.
        if (shares?.approvingOfficers.orEmpty().sorted().all {
                tenants.lockStaffLogin(organisationId, it)
            }
        ) {
            return
        }
        invalid(
            LoanRepaymentErrors.OFFSET_INVALID,
            "An approving officer is not one of the organisation's staff.",
            "approving_officers",
        )
    }

    private fun requirePlan(
        of: RepayableLoan,
        amount: BigDecimal,
    ): RepaymentPlan =
        LoanRepaymentRules.planOf(of, amount)
            ?: conflict(
                LoanAccountErrors.EXCEEDS_BALANCE,
                "The amount is more than clears the loan.",
            )

    private fun audit(
        actor: LendingActor,
        loan: LoanAccount,
        offsetId: UUID,
        step: String,
    ) = auditService.record(
        LendingAuditCommands.created(
            LendingAuditActions.LOAN_OFFSET,
            actor.actorId,
            loan,
            mapOf("offsetId" to offsetId.toString(), "step" to step),
        ),
    )
}
