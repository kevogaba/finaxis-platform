package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.GlAccountPostingPolicy
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.InvalidOperationException
import java.math.BigDecimal
import java.util.UUID

/**
 * Legs that passed eligibility, at storage scale, with the totals they balance to.
 *
 * Every leg carries its rate and functional amount. [totalDebit] and [totalCredit] are sums of
 * **functional** amounts (ADR 0050 decision 5), which is what the header's
 * `total_debit_functional` and `total_credit_functional` store. [currencyCode] is the header's
 * transaction currency (decision 7): the currency every leg shares, or the functional currency when
 * the legs are mixed.
 */
data class SettledLegs(
    val legs: List<PostingLeg>,
    val totalDebit: BigDecimal,
    val totalCredit: BigDecimal,
    val currencyCode: String,
)

/**
 * How the functional amounts of a set of legs came to be, which decides how settlement checks them
 * (ADR 0050 decision 4). Stated by the caller of [PostingLegsPolicy.settle], never inferred from
 * the legs, so a leg cannot choose the weaker check for itself.
 */
enum class LegConversion {
    /**
     * Written by a caller, as a manual journal's lines are: amount, rate and functional amount are
     * three declarations, and a leg whose functional amount is not `amount × rate` rounded at the
     * functional minor unit is refused.
     */
    DECLARED,

    /**
     * Derived by [com.finaxis.platform.accounting.domain.PostingRulePolicy.allocate] from a fact's
     * declared rate. The residual leg of a fact's side carries that side's converted total less the
     * other shares, which can differ from its own `amount × rate` by their rounding, so the
     * recomputation is not applied; the rate is still validated and the functional amount must be
     * positive and settled.
     */
    ALLOCATED,

    /**
     * A period-end revaluation's lines (`V54`, ADR 0055): declared by the revaluation as the
     * closing rate and the adjustment, recomputed like [DECLARED], except that a foreign leg may
     * carry a **zero** own-currency amount, because a revaluation changes a foreign balance's
     * functional value and leaves its own-currency amount alone. Never inferred: only the engine's
     * `REVALUATION` journal passes it.
     */
    REVALUATION,
}

/**
 * What a caller of [PostingLegsPolicy.settle] may vary beyond the legs themselves: whether the
 * `FX_ROUNDING` bound applies ([boundFxRounding], true for every journal but a reversal, a
 * revaluation or a year-end `CLOSING` one), the declared-rate check to run, if any ([rateCheck],
 * null for a tenant or entry type that is not checked) and the entry type the legs are settled for
 * ([entryType]), which decides whether the tenant's `FX_REVALUATION` account admits them
 * ([GlAccountPostingPolicy.requireAdmitsEntryType]); the dry run of a posting rule asks as a
 * [JournalEntryType.STANDARD] journal, the default.
 */
data class SettleOptions(
    val boundFxRounding: Boolean = true,
    val rateCheck: DeclaredRateCheck? = null,
    val entryType: JournalEntryType = JournalEntryType.STANDARD,
)

/**
 * Whether a set of legs is fit to become a journal: the eligibility pass, with no side effects.
 *
 * A **pure object** on purpose - no store, no lock, no Spring bean - so side-effect freedom is
 * structural rather than a property each call site has to be trusted to preserve. Accounts arrive
 * as an [settle] `accountOf` function, which is what lets [PostingEngine] hand it the snapshots it
 * already locked while
 * [com.finaxis.platform.accounting.application.rules.PostingRuleService.dryRun] hands it an
 * unlocked read. Neither caller can accidentally give this object a write handle, because it has
 * nowhere to put one.
 *
 * It exists because the engine and the dry run must agree. Before it, `dryRun` stopped at leg
 * resolution, so a posting whose facts arrived in a currency the tenant does not post in, or whose
 * rule named an account deactivated since the version was approved, dry-ran clean and posted red
 * (issue #95). One entry point does the whole pass - the minimum-leg count, every per-leg check,
 * the FX-rounding bound and the balance - so no caller can run half of it and believe it ran all of
 * it.
 *
 * **The per-leg order is contract, not incident** (ADR 0050 decision 2): the amount is settled,
 * then its narrative's length (PST-18), then its account is found and its postability checked,
 * then the leg's currency is compared with the account's, then the conversion is checked (decision
 * 4), then - for a control account - that the line names the sub-ledger position it moved (#365,
 * `INV-14`), one leg at a time in leg order. A leg defective in more than one way therefore reports
 * the same code whichever caller found it, which is the whole point of there being one validator.
 * What this does *not* decide is where and when a posting happens - tenant and branch postability,
 * fiscal-period status and posting-date admissibility are the engine's, because a dry run is asked
 * about a configuration and must stay answerable during tenant setup, at close of business, and for
 * a rule that takes effect tomorrow.
 *
 * ## Currency and rates (ADR 0050)
 *
 * A leg is in its account's currency ([PostingErrorCodes.LEG_CURRENCY_NOT_ACCOUNT_CURRENCY]) and
 * converts by [LegConversionPolicy]: at exactly `1` in the functional currency, from its declared
 * rate and functional amount otherwise, checked as the caller's [LegConversion] says. The balance
 * is on functional amounts, never on transaction amounts in different currencies.
 */
object PostingLegsPolicy {
    /** A journal needs a debit and a credit, so fewer than two legs cannot balance. */
    private const val MINIMUM_LEGS = 2

    /**
     * Validates [legs] against [functionalCurrency] and the accounts [accountOf] resolves, and
     * returns them at storage scale, converted, with the totals they balance to.
     *
     * [conversion] says where the functional amounts came from: a caller's declaration, which is
     * recomputed, or a posting rule's allocation, which is not (see [LegConversion]).
     *
     * [SettleOptions.boundFxRounding] is [LegConversionPolicy.boundsFxRoundingLine] for the
     * journal's entry type: true for every journal this function settles today, and the hook
     * through which a year-end `CLOSING` journal (#370) is exempted from the FX-rounding rules. The
     * dry run, which asks about a rule's legs, always applies them.
     *
     * [SettleOptions.rateCheck] is the snapshot-bound check of each foreign leg's declared rate
     * against the approved reference (ADR 0054), built by [DeclaredRateChecks.forLegs] for a
     * journal of an entry type that is not exempt ([DeclaredRatePolicy.checksDeclaredRates]); null
     * checks nothing. It runs for a leg right after its conversion, before the leg's
     * control-account reference, so the order stays contract.
     *
     * [accountOf] returning null is an account the caller could not read at all, refused as
     * `ACCOUNT_NOT_POSTABLE` - the same code and the same message the engine has always raised for
     * one it could not lock.
     */
    fun settle(
        legs: List<PostingLeg>,
        functionalCurrency: String,
        conversion: LegConversion,
        accountOf: (UUID) -> GlAccount?,
        options: SettleOptions = SettleOptions(),
    ): SettledLegs =
        settleWith(
            legs,
            functionalCurrency,
            accountOf,
            SettlementRules(
                eligibility = { account ->
                    // A revaluation restates a balance the account already holds, as a reversal
                    // takes one back, so it may name an account deactivated since (ADR 0055
                    // amendment): the period it revalues can still be open.
                    // A year-end close clears what an account held at the year end, active or
                    // deactivated since (ADR 0059 decision 2).
                    if (options.entryType == JournalEntryType.REVALUATION ||
                        options.entryType == JournalEntryType.CLOSING
                    ) {
                        GlAccountPostingPolicy.requireReversible(account)
                    } else {
                        GlAccountPostingPolicy.requirePostable(account)
                    }
                    GlAccountPostingPolicy.requireAdmitsEntryType(account, options.entryType)
                },
                requireControlReference = true,
                recomputeConversion = conversion != LegConversion.ALLOCATED,
                boundFxRounding = options.boundFxRounding,
                rateCheck = options.rateCheck,
                admitZeroForeignAmount = conversion == LegConversion.REVALUATION,
            ),
        )

    /**
     * The same pass for a **reversal**, whose legs may name an account deactivated since the
     * original was posted: each account is held to [GlAccountPostingPolicy.requireReversible]
     * instead of `requirePostable` (#357). The legs mirror posted lines - amount, rate and
     * functional amount copied - so the conversion is not recomputed (a rule's residual leg would
     * fail a recomputation it never had to pass, ADR 0050 decision 9) and the FX-rounding bound is
     * not applied; the leg's currency is still its account's, and the reversal still balances on
     * functional amounts. Only the engine calls it, and only for a `REVERSAL`; the dry run never
     * does.
     */
    fun settleReversal(
        legs: List<PostingLeg>,
        functionalCurrency: String,
        accountOf: (UUID) -> GlAccount?,
    ): SettledLegs = settleReversalWith(legs, functionalCurrency, accountOf, admitZero = false)

    /**
     * [settleReversal] for the reversal of a **`REVALUATION`** journal (`V54`, ADR 0055 decision
     * 3): a foreign leg with a **zero** own-currency amount is admitted, because only then can the
     * line it mirrors be zero (a mirror copies the amount, so it never gains a zero the original
     * did not have). A reversal of any other journal goes through [settleReversal] and still
     * refuses one.
     */
    fun settleRevaluationReversal(
        legs: List<PostingLeg>,
        functionalCurrency: String,
        accountOf: (UUID) -> GlAccount?,
    ): SettledLegs = settleReversalWith(legs, functionalCurrency, accountOf, admitZero = true)

    private fun settleReversalWith(
        legs: List<PostingLeg>,
        functionalCurrency: String,
        accountOf: (UUID) -> GlAccount?,
        admitZero: Boolean,
    ): SettledLegs =
        settleWith(
            legs,
            functionalCurrency,
            accountOf,
            SettlementRules(
                eligibility = GlAccountPostingPolicy::requireReversible,
                requireControlReference = false,
                recomputeConversion = false,
                boundFxRounding =
                    LegConversionPolicy.boundsFxRoundingLine(JournalEntryType.REVERSAL),
                rateCheck = null,
                admitZeroForeignAmount = admitZero,
            ),
        )

    /**
     * The currency a posting's facts are in, as one value (ADR 0050 decision 7): the currency every
     * fact shares, or [functionalCurrency] when they are mixed or there are none (a manual journal,
     * a reversal). The rule selector's currency dimension and `posting_request.currency_code` are
     * both this value, so the request row says which currency selected its rule.
     */
    fun factsCurrency(
        facts: List<FinancialFact>,
        functionalCurrency: String,
    ): String = facts.map { it.amount.currency }.distinct().singleOrNull() ?: functionalCurrency

    /**
     * A leg is in its account's currency (ADR 0050 decision 2). The one place the rule is stated,
     * shared by the engine and by a manual journal's draft checks.
     */
    fun requireAccountCurrency(
        account: GlAccount,
        currency: String,
    ) {
        if (account.currencyCode != currency) {
            throw InvalidOperationException(
                code = PostingErrorCodes.LEG_CURRENCY_NOT_ACCOUNT_CURRENCY,
                safeDetail =
                    "Account ${account.code} holds ${account.currencyCode}; a line on it cannot " +
                        "be in $currency.",
            )
        }
    }

    private fun settleWith(
        legs: List<PostingLeg>,
        functionalCurrency: String,
        accountOf: (UUID) -> GlAccount?,
        rules: SettlementRules,
    ): SettledLegs {
        if (legs.size < MINIMUM_LEGS) {
            throw InvalidOperationException(
                code = PostingErrorCodes.UNBALANCED_POSTING,
                safeDetail = "A journal needs at least two legs.",
            )
        }
        val settled = legs.map { settleLeg(it, functionalCurrency, accountOf, rules) }
        if (rules.boundFxRounding) {
            LegConversionPolicy.requireFxRoundingLine(settled, functionalCurrency, accountOf)
        }
        return requireBalanced(settled, functionalCurrency)
    }

    private fun settleLeg(
        leg: PostingLeg,
        functionalCurrency: String,
        accountOf: (UUID) -> GlAccount?,
        rules: SettlementRules,
    ): PostingLeg {
        val amount =
            if (rules.admitZeroForeignAmount && leg.amount.currency != functionalCurrency) {
                MoneyPolicy.requireSettledOrZero(leg.amount)
            } else {
                MoneyPolicy.requireSettled(leg.amount)
            }
        PostingRequestBounds.requireLegNarrative(leg.narrative)
        val account =
            accountOf(leg.accountId)
                ?: throw InvalidOperationException(
                    code = PostingErrorCodes.ACCOUNT_NOT_POSTABLE,
                    safeDetail = "A referenced general-ledger account does not exist.",
                )
        rules.eligibility(account)
        requireAccountCurrency(account, amount.currency)
        val converted =
            LegConversionPolicy.convert(
                leg.copy(amount = amount),
                functionalCurrency,
                rules.recomputeConversion,
            )
        if (rules.rateCheck != null && converted.amount.currency != functionalCurrency) {
            DeclaredRatePolicy.requireWithinReference(
                rules.rateCheck,
                converted.amount.currency,
                requireNotNull(converted.functionalPerUnitRate) { "a converted leg has a rate" },
            )
        }
        // A revaluation line (zero own-currency amount) moves no sub-ledger position: the
        // reconciliation reads a control account in its own currency (ADR 0056 decision 3), which
        // the line leaves unchanged, so it has no position to name (ADR 0055 amendment).
        val movesNoPosition = rules.admitZeroForeignAmount && amount.amount.signum() == 0
        if (rules.requireControlReference && !movesNoPosition) {
            requireSubledgerPosition(account, leg)
        }
        return converted
    }

    /** What differs between a posting's pass and a reversal's. */
    private class SettlementRules(
        val eligibility: (GlAccount) -> Unit,
        val requireControlReference: Boolean,
        val recomputeConversion: Boolean,
        val boundFxRounding: Boolean,
        val rateCheck: DeclaredRateCheck?,
        val admitZeroForeignAmount: Boolean = false,
    )
}

/**
 * A line on a control account names the sub-ledger position it moved (#365, `INV-14`): the
 * reference is what puts it in `idx_journal_line_subledger`, and so what lets a reconciliation
 * break be traced to the positions behind it.
 */
private fun requireSubledgerPosition(
    account: GlAccount,
    leg: PostingLeg,
) {
    if (account.isControlAccount && leg.subledgerReference == null) {
        throw InvalidOperationException(
            code = PostingErrorCodes.CONTROL_ACCOUNT_REFERENCE_REQUIRED,
            safeDetail =
                "Account ${account.code} is a control account; a line on it must name the " +
                    "sub-ledger position it moved.",
        )
    }
}

/**
 * Equal, positive **functional** totals (ADR 0050 decision 5), and storable ones: the header's
 * totals are `NUMERIC(23, 6)` like each line, so a balanced journal of storable lines can still
 * sum past what the header holds (PST-22, #398). Refused here by name, before any journal row
 * is written, rather than failing the header insert. Balance is proved over all of [legs]; the
 * bound is judged per leg branch, since each branch is a journal of its own (#519). Transaction
 * amounts in different currencies are never required to balance.
 *
 * Also run over the final list when the settlement pass appended or restated a line (ADR 0058), so
 * the header and the verification read see exactly what is written: a journal whose legs were in
 * one currency becomes mixed, and so a functional-currency header, when a realised line joins it.
 */
internal fun requireBalanced(
    legs: List<PostingLeg>,
    functionalCurrency: String,
): SettledLegs {
    fun total(
        of: List<PostingLeg>,
        side: PostingSide,
    ): BigDecimal =
        of
            .filter { it.side == side }
            .sumOf { requireNotNull(it.functionalAmount) { "a settled leg is converted" } }
    val debit = total(legs, PostingSide.DEBIT)
    val credit = total(legs, PostingSide.CREDIT)
    if (debit.compareTo(credit) != 0 || debit.signum() <= 0) {
        throw InvalidOperationException(
            code = PostingErrorCodes.UNBALANCED_POSTING,
            safeDetail = "Debit and credit totals must be equal and positive.",
        )
    }
    // The bound is a header column's, so it holds per journal, one per branch (ADR 0061 D3), not
    // over the request. A branch's journal totals the larger of its sides: the inter-branch line
    // only raises the smaller one to it.
    val largest =
        legs
            .groupBy { it.branchId }
            .values
            .maxOf { total(it, PostingSide.DEBIT).max(total(it, PostingSide.CREDIT)) }
    if (largest.precision() - largest.scale() > MoneyPolicy.MAX_INTEGER_DIGITS) {
        throw InvalidOperationException(
            code = PostingErrorCodes.JOURNAL_TOTAL_TOO_LARGE,
            safeDetail =
                "A journal's debit and credit totals may carry at most " +
                    "${MoneyPolicy.MAX_INTEGER_DIGITS} integer digits.",
        )
    }
    val shared = legs.map { it.amount.currency }.distinct().singleOrNull()
    return SettledLegs(legs, debit, credit, shared ?: functionalCurrency)
}
