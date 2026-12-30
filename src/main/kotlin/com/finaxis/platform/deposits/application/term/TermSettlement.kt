package com.finaxis.platform.deposits.application.term

import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.messaging.MemberMessage
import com.finaxis.platform.common.messaging.MemberMessaging
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.DepositAccountStore
import com.finaxis.platform.deposits.application.account.DepositMembers
import com.finaxis.platform.deposits.application.account.DepositMovementService
import com.finaxis.platform.deposits.application.account.LockedDepositor
import com.finaxis.platform.deposits.application.account.TransferDepositCommand
import com.finaxis.platform.deposits.application.account.WithdrawalOrder
import com.finaxis.platform.deposits.application.account.WithdrawalPayments
import com.finaxis.platform.deposits.application.account.WithdrawalStore
import com.finaxis.platform.deposits.application.actingFor
import com.finaxis.platform.deposits.application.conflict
import com.finaxis.platform.deposits.application.interest.InterestPayments
import com.finaxis.platform.deposits.application.interest.InterestPayout
import com.finaxis.platform.deposits.application.interest.InterestRun
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAuditActions
import com.finaxis.platform.deposits.domain.DepositTermStatus
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.TermInstruction
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** A term whose last day is worked out in [run], and what its interest is paid under. */
data class LastDay(
    val run: InterestRun,
    val mappingSetId: UUID,
    val taxPercent: BigDecimal,
    val due: DueTerm,
) {
    override fun toString(): String = "LastDay(term=${due.termId})"
}

/**
 * Ends one term that is over (ADR 0068 N7): its interest is added to the account and its money
 * goes on, moves or is paid as the member asked. It locks the member, the accounts in ascending
 * order and the term (N15); one that no longer runs is left alone. Nobody asks for it on the day,
 * so it is done in the system's name.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
@Suppress("LongParameterList") // What an ending pays, moves and tells.
class TermSettlement(
    private val members: DepositMembers,
    private val accounts: DepositAccountStore,
    private val terms: DepositTermStore,
    private val starts: TermStarts,
    private val payments: InterestPayments,
    private val movements: DepositMovementService,
    private val withdrawals: WithdrawalPayments,
    private val paid: WithdrawalStore,
    private val messaging: MemberMessaging,
    private val auditService: AuditService,
) {
    /** Ends the term of [last] as instructed, or refuses, having written nothing that stays. */
    fun follow(last: LastDay) =
        end(last) { account, member, term ->
            val maturity = checkNotNull(term.maturity)
            when (maturity.instruction) {
                TermInstruction.ROLL_PRINCIPAL, TermInstruction.ROLL_ALL -> {
                    roll(last, account, member, term)
                }

                TermInstruction.TRANSFER -> {
                    val ended = close(term, last, DepositTermStatus.ENDED)
                    requireTakesOut(member)
                    transfer(account, member, checkNotNull(maturity.transferToAccountId))
                    ended
                }

                TermInstruction.PAY_OUT -> {
                    val ended = close(term, last, DepositTermStatus.ENDED)
                    payOut(account, member, maturity.signedBy)
                    ended
                }
            }
        }

    /** Ends the term of [last] and leaves its money on the account, which the member is told. */
    fun leave(last: LastDay) =
        end(last) { account, member, term ->
            messaging.request(
                MemberMessage(
                    organisationId = account.organisationId,
                    eventCode = MATURED,
                    recipientKind = RecipientKind.MEMBER,
                    recipientId = member.memberId,
                    dedupeKey = "deposit-term:${term.id}",
                ),
            )
            close(term, last, DepositTermStatus.MATURED)
        }

    private fun end(
        last: LastDay,
        settle: (DepositAccount, LockedDepositor, DepositTerm) -> DepositTerm,
    ) {
        val scope = FamilyScope(last.run.scope.organisationId, last.run.scope.family)
        val due = last.due
        val member =
            checkNotNull(members.lockAdmitted(scope.organisationId, due.memberId)) {
                "An account belongs to an admitted member."
            }
        listOfNotNull(due.depositAccountId, due.transferToAccountId)
            .sorted()
            .forEach { checkNotNull(accounts.lock(scope, it)) }
        val held = checkNotNull(accounts.lock(scope, due.depositAccountId))
        val term = terms.running(held)
        if (term?.id != due.termId) return
        payments.payTerm(
            InterestPayout(last.run, last.mappingSetId, term.id),
            held,
            last.taxPercent,
        )
        val account = checkNotNull(accounts.lock(scope, held.id))
        val ended = settle(account, member, term)
        auditService.record(
            DepositAuditCommands.term(
                DepositAuditActions.TERM_MATURE,
                SystemActor.ID,
                account,
                ended,
            ),
        )
    }

    private fun roll(
        last: LastDay,
        account: DepositAccount,
        member: LockedDepositor,
        term: DepositTerm,
    ): DepositTerm {
        val ended = close(term, last, DepositTermStatus.ROLLED)
        val whole = term.maturity?.instruction == TermInstruction.ROLL_ALL
        starts.start(
            account,
            member,
            TermStart(
                principal =
                    if (whole) {
                        account.ledgerBalance
                    } else {
                        account.ledgerBalance.min(term.principal)
                    },
                months = term.termMonths,
                on = checkNotNull(ended.endedOn),
                maturity = term.maturity,
                actorId = SystemActor.ID,
                rolledFromTermId = term.id,
            ),
        )
        return ended
    }

    private fun transfer(
        account: DepositAccount,
        member: LockedDepositor,
        targetId: UUID,
    ) {
        val policy = FamilyPolicy.of(account.family)
        actingFor(account.organisationId, SystemActor.ID, account.branchId) {
            movements.transfer(
                TransferDepositCommand(
                    organisationId = account.organisationId,
                    actorId = SystemActor.ID,
                    transferId = uuidV7(),
                    fromAccountId = account.id,
                    toAccountId = targetId,
                    event = checkNotNull(policy.transferTo(policy)),
                    amount = account.available,
                    today = member.businessDate,
                    signedBy = emptySet(),
                ),
            )
        }
    }

    private fun payOut(
        account: DepositAccount,
        member: LockedDepositor,
        signedBy: Set<UUID>,
    ) {
        val id = uuidV7()
        val payment =
            actingFor(account.organisationId, SystemActor.ID, account.branchId) {
                withdrawals.pay(
                    WithdrawalOrder(
                        withdrawalId = id,
                        actorId = SystemActor.ID,
                        account = account,
                        member = member,
                        amount = account.available,
                        channel = null,
                        signedBy = signedBy,
                    ),
                )
            }
        paid.record(account, id, account.available, payment, SystemActor.ID)
    }

    private fun requireTakesOut(member: LockedDepositor) {
        if (!member.mayTakeOut) {
            conflict(
                DepositAccountErrors.MEMBER_RESTRICTED,
                "The member may not take money out as they stand.",
            )
        }
    }

    /** Before its money moves: nothing leaves an account while its term runs. */
    private fun close(
        term: DepositTerm,
        last: LastDay,
        status: DepositTermStatus,
    ): DepositTerm =
        terms.end(term, TermEnding(status, last.run.accruedOn.plusDays(1)), SystemActor.ID)

    private companion object {
        const val MATURED = "member.deposit.matured"
    }
}
