package com.finaxis.platform.deposits.application.term

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.DepositAccountReader
import com.finaxis.platform.deposits.application.account.DepositAccountStore
import com.finaxis.platform.deposits.application.account.DepositMembers
import com.finaxis.platform.deposits.application.account.DepositTransferService
import com.finaxis.platform.deposits.application.account.LockedDepositor
import com.finaxis.platform.deposits.application.account.RequestTransferCommand
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.interest.InterestPayments
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.TERM_TYPES
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** Money of the member's to move into the term from another of their accounts. */
data class TermFunding(
    val fromAccountId: UUID,
    val amount: BigDecimal,
) {
    override fun toString(): String = "TermFunding(fromAccountId=$fromAccountId)"
}

/** A term to place with all that the account then holds. */
data class PlaceTermCommand(
    /** For a fixed deposit, how long. */
    val months: Int?,
    /** For a fixed deposit, what becomes of the money; a call deposit says so when it is called. */
    val maturity: TermMaturity?,
    val funding: TermFunding? = null,
)

/**
 * Places, instructs and calls the terms of fixed and call deposits (#596, ADR 0068 N7), under the
 * family's `maintain` code at the account's branch. Locks: the member, then the account, then the
 * term.
 */
@Service
@Suppress("LongParameterList") // What placing a term reads, moves and records.
class DepositTermService(
    private val guard: DepositPermissionGuard,
    private val reader: DepositAccountReader,
    private val members: DepositMembers,
    private val accounts: DepositAccountStore,
    private val transfers: DepositTransferService,
    private val payments: InterestPayments,
    private val rules: TermMaturityRules,
    private val starts: TermStarts,
    private val terms: DepositTermStore,
    private val auditService: AuditService,
) {
    /**
     * Starts a term today with the whole balance of [accountId], after moving in what the command
     * says, which needs `savings.transfer` too.
     */
    @Transactional
    fun place(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        command: PlaceTermCommand,
    ): DepositTerm {
        val seen = seen(actor, policy, accountId)
        command.funding?.let { moveIn(actor, policy, seen, it) }
        val (member, account) = lock(seen)
        if (account.status != DepositAccountStatus.OPEN) {
            conflict(DepositAccountErrors.ACCOUNT_NOT_OPEN, "The account is not open.")
        }
        if (account.termRunning) {
            conflict(DepositAccountErrors.TERM_RUNNING, "A term of the account already runs.")
        }
        if (payments.taxPercent(account.organisationId, member.businessDate) == null) {
            conflict(
                DepositTermErrors.TAX_NOT_STATED,
                "The regulatory pack states no withholding tax on interest, so the interest of a " +
                    "term could not be paid.",
            )
        }
        requireInstructed(account, command.maturity)
        command.maturity?.let { rules.requireValid(account, member, it) }
        val term =
            starts.start(
                account,
                member,
                TermStart(
                    principal = account.ledgerBalance,
                    months = command.months,
                    on = member.businessDate,
                    maturity = command.maturity,
                    actorId = actor.actorId,
                ),
            )
        accounts.seen(account, member.businessDate, actor.actorId)
        audit(DepositAuditActions.TERM_PLACE, actor, account, term)
        return term
    }

    /** Changes what becomes of the money of the term that runs. */
    @Transactional
    fun instruct(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        maturity: TermMaturity,
    ): DepositTerm {
        val (member, account) = lock(seen(actor, policy, accountId))
        val term = running(account)
        if (term.maturesOn == null) {
            conflict(
                DepositTermErrors.CALL_STATE,
                "Say what becomes of the money when the deposit is called.",
            )
        }
        rules.requireValid(account, member, maturity)
        val after = terms.instruct(term, maturity, actor.actorId)
        accounts.seen(account, member.businessDate, actor.actorId)
        audit(DepositAuditActions.TERM_INSTRUCT, actor, account, after)
        return after
    }

    /** Calls a call deposit: it ends once the notice it was placed with is over. */
    @Transactional
    fun call(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
        maturity: TermMaturity,
    ): DepositTerm {
        val (member, account) = lock(seen(actor, policy, accountId))
        val term = running(account)
        if (term.callNoticeDays == null || term.calledOn != null) {
            conflict(
                DepositTermErrors.CALL_STATE,
                "Only a call deposit is called, and only once.",
            )
        }
        rules.requireValid(account, member, maturity)
        val after = terms.call(term, member.businessDate, maturity, actor.actorId)
        accounts.seen(account, member.businessDate, actor.actorId)
        audit(DepositAuditActions.TERM_CALL, actor, account, after)
        return after
    }

    private fun seen(
        actor: DepositActor,
        policy: FamilyPolicy,
        accountId: UUID,
    ): DepositAccount {
        val visibility =
            guard.mutationBranchVisibility(
                actor.actorId,
                actor.organisationId,
                policy.accountMaintain,
            )
        val account =
            reader.account(
                FamilyScope(actor.organisationId, policy.family),
                accountId,
                visibility.restriction,
            ) ?: throw unseen(visibility)
        if (account.productType !in TERM_TYPES) {
            conflict(
                DepositTermErrors.NOT_A_TERM_ACCOUNT,
                "Only a fixed or call deposit has terms.",
            )
        }
        return account
    }

    private fun moveIn(
        actor: DepositActor,
        policy: FamilyPolicy,
        account: DepositAccount,
        funding: TermFunding,
    ) {
        val moved =
            transfers.transfer(
                actor,
                policy,
                funding.fromAccountId,
                RequestTransferCommand(policy, account.id, funding.amount),
            )
        val scope = FamilyScope(account.organisationId, account.family)
        val source = checkNotNull(reader.account(scope, moved.out.depositAccountId, null))
        if (source.memberId != account.memberId) {
            invalid(
                DepositAccountErrors.DESTINATION_INVALID,
                "A term is placed with the member's own money.",
            )
        }
    }

    private fun lock(seen: DepositAccount): Pair<LockedDepositor, DepositAccount> {
        val member =
            checkNotNull(members.lockAdmitted(seen.organisationId, seen.memberId)) {
                "An account belongs to an admitted member."
            }
        val scope = FamilyScope(seen.organisationId, seen.family)
        return member to checkNotNull(accounts.lock(scope, seen.id))
    }

    private fun running(account: DepositAccount): DepositTerm =
        terms.running(account)
            ?: conflict(DepositTermErrors.NOT_RUNNING, "The account has no term that runs.")

    private fun requireInstructed(
        account: DepositAccount,
        maturity: TermMaturity?,
    ) {
        if ((maturity != null) != (account.productType == DepositProductType.FIXED)) {
            invalid(
                DepositTermErrors.INSTRUCTION_INVALID,
                "A fixed deposit says what becomes of its money when it is placed, and a call " +
                    "deposit when it is called.",
            )
        }
    }

    private fun audit(
        action: String,
        actor: DepositActor,
        account: DepositAccount,
        term: DepositTerm,
    ) = auditService.record(DepositAuditCommands.term(action, actor.actorId, account, term))
}
