package com.finaxis.platform.deposits.application.declaration

import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.common.payments.PayoutDispatcher
import com.finaxis.platform.common.payments.PayoutRequest
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.account.DepositDues
import com.finaxis.platform.deposits.application.account.DepositLedgerPosting
import com.finaxis.platform.deposits.application.account.DepositMembers
import com.finaxis.platform.deposits.application.account.DepositMovementService
import com.finaxis.platform.deposits.application.account.ReceiveDepositCommand
import com.finaxis.platform.deposits.domain.DeclarationStatus
import com.finaxis.platform.deposits.domain.DepositAmounts
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.DepositReferences
import com.finaxis.platform.deposits.domain.InterestRoute
import com.finaxis.platform.member.application.policy.SocietyPolicy
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** One run that pays a declaration: who asked, through which set and by which routes. */
data class InterestPaymentRun(
    val posting: DeclaredPostingContext,
    val defaultRoute: InterestRoute,
    val routes: Set<InterestRoute>,
    /** The tax withheld from what was never taxed. */
    val taxPercent: BigDecimal,
) {
    /** What is paid. */
    val declaration: InterestDeclaration
        get() = posting.declaration
}

/**
 * Pays a posted year's interest in the background (#593, ADR 0068 N6), for the person who asked.
 * It checks no permission: only the job a request queued calls it.
 *
 * Interest that stays in the deposits is paid many accounts at a time; what goes to savings or out
 * to the member, one member at a time. A share is paid whole and once, so a retry goes on with
 * what is left. What cannot go its way, because the member is leaving or has no savings account,
 * stays owed to them, is listed, and holds nobody else up.
 */
@Service
class InterestPaymentRunner(
    private val transactions: PostingTransactions,
    private val steps: DeclaredInterestPayments,
) {
    /** Pays what [declarationId] still owes, for [actorId]. */
    fun run(
        organisationId: UUID,
        declarationId: UUID,
        actorId: UUID,
    ) {
        val run = steps.plan(organisationId, declarationId, actorId) ?: return
        BY_ROUTE.filterKeys { it in run.routes }.forEach { (route, size) ->
            payAll(run, route, size)
        }
        steps.finish(organisationId, declarationId, actorId)
    }

    private fun payAll(
        run: InterestPaymentRun,
        route: InterestRoute,
        size: Int,
    ) {
        var page = steps.owed(run, route, after = null)
        while (page.isNotEmpty()) {
            chunksOf(page, size).forEach { shares ->
                transactions.run("Paying declared interest") { steps.pay(run, route, shares) }
            }
            page = steps.owed(run, route, after = page.last().allocationId)
        }
    }

    /** What each transaction pays: at most [size] shares of one branch. */
    private fun chunksOf(
        page: List<OwedInterest>,
        size: Int,
    ): List<List<OwedInterest>> =
        page
            .groupBy { it.branchId }
            .values
            .flatMap { it.chunked(size) }

    private companion object {
        /** How many shares one transaction pays by each route. */
        val BY_ROUTE =
            mapOf(
                InterestRoute.DEPOSITS to DeclaredInterestPayments.PAGE_SIZE,
                InterestRoute.SAVINGS to 1,
                InterestRoute.CASH to 1,
            )
    }
}

/**
 * The transactions of [InterestPaymentRunner]. The tax is withheld with the first payment of a
 * share and never again, also when a payout comes back.
 *
 * Locks: the members, the shares with their accounts, the accounts the interest goes into.
 */
@Component
@Suppress("LongParameterList") // What one payment reads and writes.
class DeclaredInterestPayments(
    private val declarations: InterestDeclarationStore,
    private val shares: InterestPaymentStore,
    private val mapping: InterestDeclarationMapping,
    private val ledger: DeclaredInterestPosting,
    private val members: DepositMembers,
    private val dues: DepositDues,
    private val movements: DepositMovementService,
    private val dispatcher: PayoutDispatcher,
    private val society: SocietyPolicy,
    private val tenants: DepositTenantLookup,
) {
    /** What paying [declarationId] today takes, or null when it is not being paid. */
    @Transactional(readOnly = true)
    fun plan(
        organisationId: UUID,
        declarationId: UUID,
        actorId: UUID,
    ): InterestPaymentRun? {
        val declaration =
            declarations
                .find(organisationId, declarationId)
                ?.takeIf { it.status == DeclarationStatus.PAYING }
                ?: return null
        val today = checkNotNull(tenants.currentBusinessDate(organisationId))
        val default =
            InterestRoute.valueOf(
                society.forTenant(organisationId, today).depositInterestDefaultRoute,
            )
        val routes = shares.routes(declaration, default)
        val percent = checkNotNull(declaration.tax).percent
        val set = mapping.toPay(declaration, routes, percent, today)
        return InterestPaymentRun(
            DeclaredPostingContext(declaration, set, actorId),
            default,
            routes,
            percent,
        )
    }

    /**
     * Pays one [share] of a member who leaves into their account, whose balance is about to go
     * back to them; [taxPercent] is withheld when it was never taxed and the declaration, which
     * nobody may have asked to pay yet, states no tax of its own.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun payLeaver(
        organisationId: UUID,
        share: DeclaredShare,
        taxPercent: BigDecimal,
        today: LocalDate,
        actorId: UUID,
    ) {
        val declaration =
            checkNotNull(declarations.find(organisationId, share.declarationId, forUpdate = true))
        val percent = declaration.tax?.percent ?: taxPercent
        val routes = setOf(InterestRoute.DEPOSITS)
        val set = mapping.toPay(declaration, routes, percent, today)
        val owed =
            shares.lockOwed(declaration, setOf(share.allocationId), intoDeposits = true)
        if (owed.isEmpty()) return
        val context = DeclaredPostingContext(declaration, set, actorId)
        intoDeposits(InterestPaymentRun(context, InterestRoute.DEPOSITS, routes, percent), owed)
        endOncePaid(declaration, actorId)
    }

    /** The next shares after [after] to pay by [route]; no lock is taken. */
    @Transactional(readOnly = true)
    fun owed(
        run: InterestPaymentRun,
        route: InterestRoute,
        after: UUID?,
    ): List<OwedInterest> = shares.owed(run.declaration, route, run.defaultRoute, after, PAGE_SIZE)

    /**
     * Pays those of [candidates], shares of one branch, that are still owed and can go. One whose
     * member has chosen another way than [route] since they were read stays owed.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun pay(
        run: InterestPaymentRun,
        route: InterestRoute,
        candidates: List<OwedInterest>,
    ) {
        val organisationId = run.declaration.organisationId
        val memberIds = candidates.map { it.memberId }.toSet()
        val ready =
            if (route == InterestRoute.CASH) {
                memberIds
                    .filter { members.lockAdmitted(organisationId, it)?.mayTakeOut == true }
                    .toSet()
            } else {
                members.lockStaying(organisationId, memberIds).keys
            }
        val owed =
            shares
                .lockOwed(
                    run.declaration,
                    candidates.filter { it.memberId in ready }.map { it.allocationId }.toSet(),
                    intoDeposits = route == InterestRoute.DEPOSITS,
                ).filter { (it.route ?: run.defaultRoute) == route }
        if (owed.isEmpty()) return
        when (route) {
            InterestRoute.DEPOSITS -> intoDeposits(run, owed)
            InterestRoute.SAVINGS -> intoSavings(run, owed.single())
            InterestRoute.CASH -> out(run, owed.single())
            InterestRoute.PAYABLE -> error("What stays payable is not paid.")
        }
    }

    /** Ends the payment once nobody is owed anything. */
    @Transactional
    fun finish(
        organisationId: UUID,
        declarationId: UUID,
        actorId: UUID,
    ) {
        val declaration =
            declarations.find(organisationId, declarationId, forUpdate = true) ?: return
        endOncePaid(declaration, actorId)
    }

    private fun endOncePaid(
        declaration: InterestDeclaration,
        actorId: UUID,
    ) {
        if (declaration.status == DeclarationStatus.PAYING &&
            shares.routes(declaration, InterestRoute.DEPOSITS).isEmpty()
        ) {
            declarations.advance(declaration, DeclarationStatus.PAID, actorId)
        }
    }

    private fun intoDeposits(
        run: InterestPaymentRun,
        owed: List<OwedInterest>,
    ) {
        val nets = withhold(run, owed)
        val paid = owed.filter { nets.getValue(it.allocationId).signum() > 0 }
        if (paid.isEmpty()) return
        val net = paid.sumOf { nets.getValue(it.allocationId) }
        val receipt =
            ledger.paid(
                run.posting,
                paid.first().amount(DepositPostingEvent.BOSA_INTEREST_PAID, net),
            )
        val ids = paid.map { it.allocationId }.toSet()
        val payment =
            PaidWith(receipt.journalEntryId, receipt.businessDate, run.posting.actorId)
        shares.paid(run.declaration, ids, InterestRoute.DEPOSITS, payment)
        shares.credit(run.declaration, ids, payment)
    }

    private fun intoSavings(
        run: InterestPaymentRun,
        owed: OwedInterest,
    ) {
        val declaration = run.declaration
        val today = checkNotNull(tenants.lockCurrentBusinessDate(declaration.organisationId))
        val savings = dues.savingsOf(declaration.organisationId, owed.memberId, today) ?: return
        val net = withhold(run, listOf(owed)).getValue(owed.allocationId)
        if (net.signum() == 0) return
        val (moved) =
            movements.receive(
                ReceiveDepositCommand(
                    organisationId = declaration.organisationId,
                    actorId = run.posting.actorId,
                    accountId = savings.id,
                    amount = net,
                    sourceReference = owed.reference(),
                ),
            ) {
                ledger.paidInto(
                    run.posting,
                    owed.amount(DepositPostingEvent.BOSA_INTEREST_TO_SAVINGS, net),
                    it.branchId,
                )
            }
        shares.paid(
            declaration,
            setOf(owed.allocationId),
            InterestRoute.SAVINGS,
            PaidWith(moved.journalEntryId, moved.valueDate, run.posting.actorId),
        )
    }

    private fun out(
        run: InterestPaymentRun,
        owed: OwedInterest,
    ) {
        val declaration = run.declaration
        val net = withhold(run, listOf(owed)).getValue(owed.allocationId)
        if (net.signum() == 0) return
        val receipt =
            ledger.paid(
                run.posting,
                owed.amount(DepositPostingEvent.BOSA_INTEREST_PAYOUT, net),
            )
        shares.paid(
            declaration,
            setOf(owed.allocationId),
            InterestRoute.CASH,
            PaidWith(receipt.journalEntryId, receipt.businessDate, run.posting.actorId),
        )
        dispatcher.dispatch(
            PayoutRequest(
                organisationId = declaration.organisationId,
                actorId = run.posting.actorId,
                sourceModule = DepositLedgerPosting.SOURCE_MODULE,
                sourceReference = owed.reference(),
                memberId = owed.memberId,
                branchId = owed.branchId,
                amount = net,
                currencyCode = declaration.product.currencyCode,
                channel = null,
                sourceJournalId = receipt.journalEntryId,
            ),
        )
    }

    /** Withholds the tax of the shares of [owed] that were never taxed; answers every net. */
    private fun withhold(
        run: InterestPaymentRun,
        owed: List<OwedInterest>,
    ): Map<UUID, BigDecimal> {
        val currency = run.declaration.product.currencyCode
        val untaxed = owed.filter { it.split == null }
        val splits =
            untaxed.associate {
                val tax = DepositAmounts.percentOf(it.gross, run.taxPercent, currency)
                it.allocationId to InterestSplit(tax, it.gross - tax)
            }
        if (splits.isNotEmpty()) {
            val tax = splits.values.sumOf { it.withholdingTax }
            val withheld =
                if (tax.signum() > 0) {
                    val amount = untaxed.first().amount(DepositPostingEvent.BOSA_INTEREST_TAX, tax)
                    ledger.paid(run.posting, amount).let {
                        PaidWith(it.journalEntryId, it.businessDate, run.posting.actorId)
                    }
                } else {
                    null
                }
            shares.taxed(run.declaration, splits, withheld)
        }
        return owed.associate {
            it.allocationId to (it.split ?: splits.getValue(it.allocationId)).net
        }
    }

    private fun OwedInterest.amount(
        event: DepositPostingEvent,
        amount: BigDecimal,
    ) = DeclaredAmount(event, branchId, amount, "$allocationId:${attempt + 1}")

    private fun OwedInterest.reference() =
        DepositReferences.declaredShare(allocationId, attempt + 1)

    /** What the runner shares with its steps. */
    companion object {
        /** How many shares are read at a time, and the most that one transaction pays. */
        const val PAGE_SIZE = 500
    }
}
