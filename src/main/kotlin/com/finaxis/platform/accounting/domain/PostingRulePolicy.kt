package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.application.InvalidOperationException
import java.math.BigDecimal
import java.util.UUID

/**
 * The pure rules of posting-rule resolution and leg arithmetic, per `INV-2`.
 *
 * No Spring, no persistence. Given the facts an intent supplies and the legs of the version that
 * governs it, [allocate] produces the ledger legs: each leg takes its percentage of its fact,
 * rounded `HALF_EVEN` at the currency's minor unit, and the residual leg of a fact receives the
 * fact total minus the other legs' shares, so the split reproduces the total exactly. The total is
 * never re-rounded.
 */
object PostingRulePolicy {
    /** A leg names a fact the intent did not supply. */
    const val FACT_MISSING = "accounting.posting_rule_fact_missing"

    /** The intent supplies a fact no leg of the version consumes. */
    const val FACT_UNUSED = "accounting.posting_rule_fact_unused"

    /** The intent supplies the same fact code twice; which amount wins would be arbitrary. */
    const val FACT_DUPLICATED = "accounting.posting_rule_fact_duplicated"

    /** A version has no debit leg or no credit leg and can never balance. */
    const val LEGS_ONE_SIDED = "accounting.posting_rule_legs_one_sided"

    /**
     * Every fact nets the same way between the sides, so debits exceed credits (or the reverse)
     * for every positive amount and the version can never balance (#365).
     */
    const val LEGS_NEVER_BALANCE = "accounting.posting_rule_legs_never_balance"

    /** A fact is split across legs without a residual leg, or the shares exceed the whole. */
    const val SPLIT_WITHOUT_RESIDUAL = "accounting.posting_rule_split_without_residual"

    /** A fact's sub-ledger position reference is blank or longer than a journal line can store. */
    const val SUBLEDGER_REFERENCE_INVALID = "accounting.subledger_reference_invalid"

    /**
     * `chk_journal_line_subledger_reference`'s upper bound.
     *
     * Refused here rather than at the insert: by then the request has been claimed, the period
     * locked and the accounts read, and the caller gets a constraint name instead of a contract.
     */
    const val SUBLEDGER_REFERENCE_MAX_LENGTH = 200

    private val ONE_HUNDRED = BigDecimal(100)

    /**
     * Validates the shape of a version's legs, independent of any intent.
     *
     * A version with no debit or no credit leg can never balance and is refused before approval.
     * A fact taken by more than one leg on one side needs a residual leg among them, or the rounded
     * shares cannot be guaranteed to sum to the fact; and the non-residual shares of a fact must
     * not exceed the whole, or the residual would go negative. A residual leg's own percentage is
     * never applied - it receives whatever the other legs leave (`INV-2`).
     *
     * Finally, legs that can balance for **no** input are refused ([requireCanBalance], #365): a
     * version that debits and credits the same fact unevenly would be approvable and then fail
     * every posting it was ever applied to.
     */
    fun requireWellFormed(allLegs: List<PostingRuleLeg>) {
        // A rounding leg has no fact and no side (ADR 0057): it is derived after the others, so
        // the shape rules below count only the legs that draw on a fact.
        val legs = allLegs.factLegs()
        val oneSided =
            legs.none { it.side == PostingSide.DEBIT } ||
                legs.none { it.side == PostingSide.CREDIT }
        if (oneSided) {
            throw InvalidOperationException(
                code = LEGS_ONE_SIDED,
                safeDetail = "A posting rule needs at least one debit leg and one credit leg.",
            )
        }
        legs.groupBy { checkNotNull(it.amountSource) }.forEach { (fact, factLegs) ->
            val bySide = factLegs.groupBy { it.side }
            bySide.values.forEach { sideLegs ->
                val shares = sideLegs.filter { !it.isResidual }.sumOf { it.amountPercentage }
                val residuals = sideLegs.count { it.isResidual }
                // A residual that would receive nothing is not a leg: `allocate` would hand it
                // zero and `MoneyPolicy.requireSettled` refuses zero, so the version would be
                // approvable and unpostable. Its side's other shares must leave a remainder.
                val splitWithoutResidual = sideLegs.size > 1 && residuals == 0
                val residualStarved = residuals > 0 && shares >= ONE_HUNDRED
                if (splitWithoutResidual || shares > ONE_HUNDRED || residualStarved) {
                    throw InvalidOperationException(
                        code = SPLIT_WITHOUT_RESIDUAL,
                        safeDetail =
                            "Fact $fact is split across legs on one side without a residual leg, " +
                                "or its shares leave the residual nothing to absorb.",
                    )
                }
            }
        }
        requireCanBalance(legs)
    }

    /**
     * Refuses legs whose every fact nets the same way between the sides (#365, RUL-13).
     *
     * A fact's net share is what its debit legs take less what its credit legs take, a side with a
     * residual leg taking the whole fact. A posting supplies every fact the legs consume, each a
     * positive amount, so debits less credits is the sum of those net shares times the amounts.
     * When the nets are all zero it is zero for any input; when they have both signs it is zero
     * for some inputs, which are the product module's to supply and which a preview checks; when
     * they all lean one way it is never zero, whatever the amounts, and the version is refused here
     * rather than failing the first transaction that uses it. A single `PRINCIPAL` debited at 100%
     * and credited at 60% is the plain case.
     *
     * Rounding can close a gap smaller than a minor unit on an amount that small, so this is a
     * statement about shares and not a promise about every cent.
     */
    private fun requireCanBalance(legs: List<PostingRuleLeg>) {
        val nets =
            legs.groupBy { checkNotNull(it.amountSource) }.values.map { factLegs ->
                sideShare(factLegs, PostingSide.DEBIT) - sideShare(factLegs, PostingSide.CREDIT)
            }
        val leansDebit = nets.any { it.signum() > 0 } && nets.none { it.signum() < 0 }
        val leansCredit = nets.any { it.signum() < 0 } && nets.none { it.signum() > 0 }
        if (leansDebit || leansCredit) {
            throw InvalidOperationException(
                code = LEGS_NEVER_BALANCE,
                safeDetail =
                    "The legs take more of the facts on the " +
                        "${if (leansDebit) "debit" else "credit"} side than on the other, so " +
                        "debits and credits cannot be equal for any amounts.",
            )
        }
    }

    /** The share of a fact one side takes: the whole of it when a residual leg is there. */
    private fun sideShare(
        factLegs: List<PostingRuleLeg>,
        side: PostingSide,
    ): BigDecimal {
        val sideLegs = factLegs.filter { it.side == side }
        return if (sideLegs.any { it.isResidual }) {
            ONE_HUNDRED
        } else {
            sideLegs.sumOf { it.amountPercentage }
        }
    }

    /**
     * Turns [facts] into ledger legs under [legs], in leg order.
     *
     * Percentages are applied per side of a fact: a fact debited to two accounts and credited to
     * one is three legs, and the residual on each side absorbs that side's rounding.
     *
     * Each fact's [FactAmount.positionReference] travels onto every leg derived from it, which is
     * what puts a product posting into `idx_journal_line_subledger` and makes the `Q6` drill-down
     * answerable. A leg takes the reference of the fact it draws its amount from, never of the
     * posting: one posting's legs can move different positions.
     *
     * **A fact that declares a rate converts its legs** (ADR 0050 decision 4), into
     * [functionalCurrency]: each non-residual share's functional amount is `round(share × rate)`
     * at the functional minor unit, and the residual leg of the side takes `round(fact × rate)`
     * less the other shares' functional amounts - ADR 0019's residual rule applied to the second
     * currency, so both sides of a fact convert to the same functional total and the journal
     * balances by construction, the rounding landing on the leg the rule's author marked residual.
     * Each leg carries the fact's rate. A fact that declares none leaves its legs without a
     * conversion: a functional-currency leg converts at par when it is settled, and a leg in any
     * other currency is refused there as needing a rate, after its account's currency is checked.
     * The rate itself is validated where the legs are settled, not here.
     *
     * **A fact of zero gives no leg** (#609, ADR 0069 N9): a caller that always posts the same
     * event, such as a loan repayment that pays no fee this time, states every fact its rule reads
     * and need not know which legs the tenant wrote. A leg that a positive fact leaves with nothing
     * is still refused where the legs are settled, and so is a posting left with fewer than two.
     */
    fun allocate(
        legs: List<PostingRuleLeg>,
        facts: Map<String, FactAmount>,
        functionalCurrency: String,
    ): List<PostingLeg> {
        val rounding = legs.firstOrNull { it.isRounding }
        val consumed = legs.factLegs().map { checkNotNull(it.amountSource) }.toSet()
        val unused = facts.keys - consumed
        if (unused.isNotEmpty()) {
            throw InvalidOperationException(
                code = FACT_UNUSED,
                safeDetail = "The posting rule consumes none of: ${unused.sorted()}.",
            )
        }
        facts.values.forEach { requireStorablePositionReference(it.positionReference) }
        val allocations = mutableMapOf<Int, Allocation>()
        legs.factLegs().groupBy { it.amountSource to it.side }.forEach { (key, sideLegs) ->
            val fact =
                facts[key.first]
                    ?: throw InvalidOperationException(
                        code = FACT_MISSING,
                        safeDetail = "The intent supplies no amount for fact ${key.first}.",
                    )
            // A fact of zero moves nothing, so its legs write no line (#609).
            if (MoneyPolicy.requireSettledOrZero(fact.amount).amount.signum() > 0) {
                allocations.putAll(allocateSide(sideLegs, fact, functionalCurrency))
            }
        }
        val derived =
            legs.factLegs().filter { it.legNumber in allocations }.associate { leg ->
                val allocation = allocations.getValue(leg.legNumber)
                leg.legNumber to
                    PostingLeg(
                        accountId = leg.resolvedAccountId(),
                        side = checkNotNull(leg.side),
                        amount = allocation.amount,
                        narrative = leg.narrative,
                        subledgerReference = allocation.positionReference,
                        functionalPerUnitRate = allocation.rate,
                        functionalAmount = allocation.functionalAmount,
                        settlesAtCarrying = leg.settlesAtCarrying,
                        // The fact's branch, so a fact of another branch writes its legs there
                        // (V70). The rounding leg is derived below and keeps the origin's null.
                        branchId = facts.getValue(checkNotNull(leg.amountSource)).branchId,
                    )
            }
        val roundingLeg =
            rounding?.let {
                ExchangeRulePolicy.deriveRoundingLeg(
                    it,
                    derived.values.toList(),
                    functionalCurrency,
                )
            }
        return legs.sortedBy { it.legNumber }.mapNotNull { leg ->
            if (leg.isRounding) roundingLeg else derived[leg.legNumber]
        }
    }

    /** One side of one fact, keyed by leg number: shares first, then the residual. */
    private fun allocateSide(
        sideLegs: List<PostingRuleLeg>,
        fact: FactAmount,
        functionalCurrency: String,
    ): Map<Int, Allocation> {
        val settled = MoneyPolicy.requireSettled(fact.amount)
        val rate = fact.functionalPerUnitRate

        // round(amount x rate) at the functional minor unit, rounded once.
        fun toFunctional(amount: BigDecimal) =
            rate?.let { MoneyPolicy.roundToMinorUnit(amount.multiply(it), functionalCurrency) }
        val allocations = mutableMapOf<Int, Allocation>()
        var allocated = BigDecimal.ZERO
        var allocatedFunctional = BigDecimal.ZERO
        sideLegs.filter { !it.isResidual }.forEach { leg ->
            // movePointLeft(2), not divide(100, STORAGE_SCALE): dividing to six places first
            // and rounding again at the minor unit rounds twice. 0.01 KES at 50.001% is
            // exactly 0.0050001, which rounds once to 0.01 but twice to 0.00 - a leg the
            // engine then refuses as non-positive, or a cent handed to the residual.
            val share =
                MoneyPolicy.roundToMinorUnit(
                    settled.amount.multiply(leg.amountPercentage).movePointLeft(2),
                    settled.currency,
                )
            val functional = toFunctional(share)
            allocated += share
            allocatedFunctional += functional ?: BigDecimal.ZERO
            allocations[leg.legNumber] = Allocation(settled.currency, share, fact, functional)
        }
        val total = toFunctional(settled.amount)
        sideLegs.filter { it.isResidual }.forEach { leg ->
            val residual =
                MoneyPolicy.roundToMinorUnit(
                    settled.amount - allocated,
                    settled.currency,
                )
            allocations[leg.legNumber] =
                Allocation(settled.currency, residual, fact, total?.subtract(allocatedFunctional))
        }
        return allocations
    }

    /** What one leg receives from its fact: the share, and its conversion when the fact has one. */
    private class Allocation(
        currency: String,
        share: BigDecimal,
        fact: FactAmount,
        val functionalAmount: BigDecimal?,
    ) {
        val amount = MonetaryAmount(share, currency)
        val positionReference = fact.positionReference
        val rate = fact.functionalPerUnitRate
    }

    /**
     * A supplied position reference is something `journal_line.subledger_reference` can hold.
     *
     * Absent is legitimate - a posting that moves no subsidiary position, which is every manual
     * journal - but a blank string is not: it would occupy the partial index
     * `idx_journal_line_subledger` while identifying nothing to drill down to.
     */
    private fun requireStorablePositionReference(reference: String?) {
        if (reference == null) {
            return
        }
        // codePointCount, not length: `chk_journal_line_subledger_reference` counts characters
        // with char_length(), so measuring UTF-16 units would refuse a reference of supplementary
        // code points that the column accepts, and the two contracts would disagree.
        val characters = reference.codePointCount(0, reference.length)
        if (reference.isBlank() || characters > SUBLEDGER_REFERENCE_MAX_LENGTH) {
            throw InvalidOperationException(
                code = SUBLEDGER_REFERENCE_INVALID,
                safeDetail =
                    "A sub-ledger position reference is 1 to " +
                        "$SUBLEDGER_REFERENCE_MAX_LENGTH characters.",
            )
        }
    }

    /**
     * The rules among [others] that [rule] would tie with: another rule of the same event whose
     * selector has the same specificity and can match the same intent (#365).
     *
     * Structural on purpose - it never asks whether the tenant's functional currency equals a
     * pinned one - so the answer does not change when more than one currency can post.
     */
    fun sameSpecificityRivals(
        rule: PostingRule,
        others: List<PostingRule>,
    ): List<PostingRule> =
        others.filter {
            it.id != rule.id &&
                it.selector.specificity == rule.selector.specificity &&
                it.selector.canMatchSameIntentAs(rule.selector)
        }

    /**
     * Chooses the one rule that governs an intent, or names why none does.
     *
     * The most specific matching selector wins; two matches at the same specificity are a
     * configuration defect and fail fast rather than resolving arbitrarily.
     */
    fun select(
        candidates: List<PostingRule>,
        eventCode: String,
        productClass: String?,
        currencyCode: String,
    ): RuleSelection {
        val matching =
            candidates.filter { it.selector.matches(eventCode, productClass, currencyCode) }
        if (matching.isEmpty()) {
            return RuleSelection.None
        }
        val best = matching.maxOf { it.selector.specificity }
        val winners = matching.filter { it.selector.specificity == best }
        return if (winners.size == 1) {
            RuleSelection.Selected(winners.single())
        } else {
            RuleSelection.Ambiguous(winners.map { it.id })
        }
    }
}

/** The outcome of choosing a rule for an intent. */
sealed interface RuleSelection {
    /** Exactly one rule governs the intent. */
    data class Selected(
        val rule: PostingRule,
    ) : RuleSelection

    /** Several rules match at the same specificity, which is a configuration defect. */
    data class Ambiguous(
        val ruleIds: List<UUID>,
    ) : RuleSelection

    /** No rule matches. */
    data object None : RuleSelection
}
