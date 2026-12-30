package com.finaxis.platform.deposits.application.leaving

import com.finaxis.platform.accounting.OpeningBatchDrafts
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountStore
import com.finaxis.platform.deposits.application.actingFor
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.term.FinalInterest
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.LeavingAmounts
import com.finaxis.platform.member.MemberExitClearance
import com.finaxis.platform.member.MemberExitFacts
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberExits
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicyErrors
import com.finaxis.platform.regulatory.application.policy.statedOrNull
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * What deposits and savings say of a member who is leaving (#600, ADR 0068 N11). The exit waits
 * for whatever a person still has to finish; then its transaction adds the interest, sends every
 * balance back and closes the accounts. Whether the member owes the society is for the module that
 * lends to say, and a payout under way for payments.
 *
 * The exit holds the member's row, which every movement of deposits takes first (N15), so nothing
 * moves between the last question and the closing.
 */
@Service
class DepositExitClearance(
    private val deposits: LeavingDeposits,
    private val openings: OpeningBatchDrafts,
    private val interest: LeaverInterestGaps,
    private val exits: MemberExits,
    private val closing: LeaverAccounts,
    private val tenants: DepositTenantLookup,
) : MemberExitClearance {
    override val product: String = "deposits"

    override fun blockers(exit: MemberExitFacts): Set<String> {
        val batchId = openings.unposted(exit.organisationId)
        val left = deposits.unfinished(exit.organisationId, exit.memberId, batchId)
        val waiting =
            mapOf(
                REQUEST_PENDING to left.requested,
                OFFSET_PENDING to left.offsetting,
                OPENING_PENDING to left.opening,
                NOTICE_WAITING to left.withdrawing,
                INSTRUCTION_ACTIVE to left.instructed,
                UNCLAIMED_OPEN to left.unclaimed,
                YEAR_PENDING to left.declaring,
            ).filterValues { it }.keys
        val accounts = deposits.accounts(exit.organisationId, exit.memberId)
        val today = tenants.currentBusinessDate(exit.organisationId) ?: return waiting
        return waiting +
            accounts.flatMap { ofAccount(it) + interest.of(it, today) } +
            setOfNotNull(NOMINEES_INCOMPLETE.takeIf { lacksNominees(exit, accounts) })
    }

    @Transactional(propagation = Propagation.MANDATORY)
    override fun settle(
        exit: MemberExitFacts,
        actorId: UUID,
    ) {
        val today =
            checkNotNull(tenants.lockCurrentBusinessDate(exit.organisationId)) {
                "A tenant whose member leaves has a business date."
            }
        deposits.accounts(exit.organisationId, exit.memberId).forEach { account ->
            // An account posts in its own branch, whichever one the officer works in.
            actingFor(exit.organisationId, actorId, account.branchId) {
                closing.close(exit, account, today, actorId)
            }
        }
    }

    @Transactional(readOnly = true, propagation = Propagation.SUPPORTS)
    override fun dueOn(exit: MemberExitFacts): LocalDate? =
        closing.refundDays(exit.organisationId, exit.noticeGivenOn)?.let {
            exit.noticeGivenOn
                .plusDays(it)
                .takeIf { deposits.accounts(exit.organisationId, exit.memberId).isNotEmpty() }
        }

    private fun ofAccount(account: DepositAccount): Set<String> =
        setOfNotNull(
            ACCOUNT_FROZEN.takeIf { account.status == DepositAccountStatus.FROZEN },
            MONEY_HELD.takeIf { account.held.total.signum() > 0 },
            TERM_RUNNING.takeIf { account.termRunning },
        )

    private fun lacksNominees(
        exit: MemberExitFacts,
        accounts: List<DepositAccount>,
    ): Boolean =
        exit.kind == MemberExitKind.DECEASED &&
            accounts.isNotEmpty() &&
            !LeavingAmounts.isWhole(
                exits.nominees(exit.organisationId, exit.memberId).map { it.percent },
            )

    /** Why an exit waits for deposits; what interest lacks is [LeaverInterestGaps]'s to say. */
    companion object {
        /** An act on an account waits for a decision. */
        const val REQUEST_PENDING = "deposit_request_pending"

        /** An offset against a loan waits for a decision. */
        const val OFFSET_PENDING = "deposit_offset_pending"

        /** The opening balances that wait to be posted state deposits of the member. */
        const val OPENING_PENDING = "deposit_opening_pending"

        /** A withdrawal was announced: pay it or cancel it. */
        const val NOTICE_WAITING = "deposit_withdrawal_waiting"

        /** A standing instruction has not ended: end it. */
        const val INSTRUCTION_ACTIVE = "deposit_instruction_active"

        /** Savings of the member are treated as unclaimed. */
        const val UNCLAIMED_OPEN = "deposit_unclaimed_open"

        /** A year's interest on their deposits is declared and not posted yet. */
        const val YEAR_PENDING = "deposit_interest_year_pending"

        /** An account is frozen. */
        const val ACCOUNT_FROZEN = "deposit_account_frozen"

        /** Money of an account is pledged, or held by a legal order. */
        const val MONEY_HELD = "deposit_hold_active"

        /** A fixed or call deposit runs: end it, or wait until it matures. */
        const val TERM_RUNNING = "deposit_term_running"

        /** The member died, and their nominees do not share out the whole. */
        const val NOMINEES_INCOMPLETE = "deposit_nominees_incomplete"
    }
}

/** Closes the accounts of a member who leaves, one at a time, in the exit's transaction. */
@Component
class LeaverAccounts(
    private val accounts: DepositAccountStore,
    private val interest: LeaverInterest,
    private val finalInterest: FinalInterest,
    private val refunds: DepositRefunds,
    private val regulations: RegulatoryPolicy,
    private val auditService: AuditService,
) {
    /** Adds the interest of [account], sends its whole balance back and closes it. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun close(
        exit: MemberExitFacts,
        account: DepositAccount,
        today: LocalDate,
        actorId: UUID,
    ) {
        if (FamilyPolicy.of(account.family).declaresInterest) {
            interest.addDeclared(account, today, actorId)
            interest.addInterim(lock(account), today, actorId)
        } else {
            finalInterest.addTo(lock(account), account.id, today, actorId)
        }
        // Read again: its interest may just have been added.
        val full = lock(account)
        if (full.ledgerBalance.signum() > 0) refunds.send(exit, full, today, actorId)
        accounts.changeStatus(full, DepositAccountStatus.CLOSED, actorId, today)
        auditService.record(DepositAuditCommands.accountClosed(actorId, full, exit.exitId))
    }

    /** The days within which the law wants a member refunded, or null when the pack is silent. */
    fun refundDays(
        organisationId: UUID,
        on: LocalDate,
    ): Long? =
        try {
            val policy = regulations.forTenant(organisationId, on)
            statedOrNull { policy.deposits.depositRefundMaxDays() }
        } catch (refusal: ConflictException) {
            if (refusal.code != RegulatoryPolicyErrors.BINDING_MISSING) throw refusal
            null
        }

    private fun lock(account: DepositAccount): DepositAccount =
        checkNotNull(
            accounts.lock(FamilyScope(account.organisationId, account.family), account.id),
        )
}
