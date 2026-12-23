package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.persistence.UuidLockOrder
import java.math.BigDecimal
import java.util.UUID

/**
 * One journal of a posting that may span branches: the branch it belongs to and the settled legs
 * that balance it on their own (#519, ADR 0061 D3).
 */
data class BranchJournal(
    val branchId: UUID?,
    val settled: SettledLegs,
)

/**
 * The branch arithmetic of a posting that may span branches (#519, ADR 0061 D3, R1).
 *
 * A fact or a leg names its branch, and **null is the origin**: the request's own branch,
 * `context.branchId` (itself null for the head office). A caller may name the origin explicitly,
 * so before anything is hashed or resolved an explicit origin is normalised to null here. Then one
 * request has one digest and one set of legs, whichever way the origin was named, and a
 * single-branch posting is the posting it always was.
 *
 * [split] is the only place a posting is cut into journals. Each branch's legs must balance on
 * their own before anything is written, so a journal can never be written unbalanced and then
 * balanced by a later line: the difference of each branch is booked to the tenant's
 * `INTER_BRANCH` account in that branch's own journal, which is what makes the set of journals
 * of one request net to zero on that account.
 */
object InterBranchSplit {
    /**
     * The request with every fact that names the origin explicitly set back to null (R1). A request
     * that names no fact of its origin is returned unchanged.
     *
     * Called before [PostingFingerprint.of] and before resolution, so the digest and the claim see
     * the same facts however the caller spelt the origin.
     */
    fun normalise(request: LedgerPostingRequest): LedgerPostingRequest {
        val origin = request.context.branchId ?: return request
        if (request.financialFacts.none { it.branchId == origin }) {
            return request
        }
        return request.copy(
            financialFacts =
                request.financialFacts.map { fact ->
                    if (fact.branchId == origin) fact.copy(branchId = null) else fact
                },
        )
    }

    /** The resolved legs with an explicit origin on a leg set back to null (R1). */
    fun normaliseLegs(
        legs: List<PostingLeg>,
        origin: UUID?,
    ): List<PostingLeg> {
        if (origin == null || legs.none { it.branchId == origin }) {
            return legs
        }
        return legs.map { leg -> if (leg.branchId == origin) leg.copy(branchId = null) else leg }
    }

    /**
     * The branches other than the origin that the request names: those of its facts, and of a
     * group reversal's journals. Checked before the claim (R3), so a posting cannot write a branch
     * its actor was not checked for.
     *
     * Expects a normalised request, so no fact of the origin is among them.
     */
    fun counterparts(request: LedgerPostingRequest): Set<UUID> {
        val origin = request.context.branchId
        val named =
            request.financialFacts.mapNotNull { it.branchId } +
                request.counterpartReversals.keys +
                request.counterpartBranchIds
        return named.filter { it != origin }.toSet()
    }

    /**
     * Cuts the settled legs into one balanced journal per branch: the origin's first, then the
     * others in ascending id order ([UuidLockOrder], the order every multi-row lock uses).
     *
     * A single branch is returned as it was settled, under that branch, so a single-branch posting
     * is unchanged. Otherwise each branch whose legs do not net to zero gets one balancing line on
     * [interBranchAccountId] in its own journal, on the side that restores balance, in
     * [functionalCurrency] at par. A branch that nets to zero gets none. The FX-rounding bound has
     * already been judged over the whole request by the time this runs, so no group is judged
     * alone and no group can be left partial.
     */
    fun split(
        settled: SettledLegs,
        origin: UUID?,
        functionalCurrency: String,
        interBranchAccountId: UUID?,
    ): List<BranchJournal> {
        val groups: Map<UUID?, List<PostingLeg>> = settled.legs.groupBy { it.branchId ?: origin }
        if (groups.size == 1) {
            val branch = groups.keys.single()
            return listOf(BranchJournal(branch, settled))
        }
        val others = UuidLockOrder.sorted(groups.keys.filter { it != origin }.filterNotNull())
        val ordered: List<UUID?> = (listOf(origin).filter { groups.containsKey(it) }) + others
        return ordered.map { branch ->
            val legs = groups.getValue(branch)
            val net = net(legs)
            val balanced =
                if (net.signum() == 0) {
                    legs
                } else {
                    legs +
                        balancingLeg(
                            net = net,
                            accountId =
                                checkNotNull(interBranchAccountId) {
                                    "a posting across branches needs the INTER_BRANCH account"
                                },
                            functionalCurrency = functionalCurrency,
                            branchId = branch.takeIf { it != origin },
                        )
                }
            BranchJournal(
                branchId = branch,
                settled = requireBalanced(balanced, functionalCurrency),
            )
        }
    }

    /** Debit less credit of [legs] in the functional currency: positive when debits lead. */
    private fun net(legs: List<PostingLeg>): BigDecimal =
        legs.fold(BigDecimal.ZERO) { total, leg ->
            val amount = checkNotNull(leg.functionalAmount) { "a settled leg is converted" }
            if (leg.side == PostingSide.DEBIT) total + amount else total - amount
        }

    /** The line that balances one branch: a credit when its debits lead, a debit otherwise. */
    private fun balancingLeg(
        net: BigDecimal,
        accountId: UUID,
        functionalCurrency: String,
        branchId: UUID?,
    ): PostingLeg {
        val magnitude = net.abs().setScale(MoneyPolicy.STORAGE_SCALE, MoneyPolicy.ROUNDING)
        return PostingLeg(
            accountId = accountId,
            side = if (net.signum() > 0) PostingSide.CREDIT else PostingSide.DEBIT,
            amount = MonetaryAmount(magnitude, functionalCurrency),
            functionalPerUnitRate = BigDecimal.ONE.setScale(LegConversionPolicy.RATE_SCALE),
            functionalAmount = magnitude,
            branchId = branchId,
        )
    }
}
