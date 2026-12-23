package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.application.InvalidOperationException
import java.math.BigDecimal
import java.util.UUID

/**
 * The rules that make a posting rule an exchange between currencies (ADR 0057, #447): what a
 * version must satisfy against the chart at submission and approval, and the one line the engine
 * derives. Pure, like [PostingRulePolicy], which calls it.
 */
object ExchangeRulePolicy {
    /**
     * The legs that draw on one fact sit on accounts in more than one currency, so no amount of
     * the fact could post (a leg is in its account's currency, ADR 0050 decision 2), refused at
     * submission where the author can act (ADR 0057 decision 2).
     */
    const val FACT_CURRENCY_CONFLICT = "accounting.posting_rule_fact_currency_conflict"

    /**
     * A rounding leg names an account other than the tenant's `FX_ROUNDING` account. The code is
     * the leg set's own ([PostingRulePolicy]'s family of `posting_rule_legs_invalid`), because
     * the defect is in the legs the author wrote.
     */
    const val ROUNDING_ACCOUNT_INVALID = "accounting.posting_rule_legs_invalid"

    /**
     * A settlement leg and the tenant has no live `FX_REALISED` account (ADR 0058 decision 7); the
     * same code the engine raises at posting (`PostingErrorCodes.FX_REALISED_ACCOUNT_MISSING`).
     */
    const val REALISED_ACCOUNT_MISSING = "accounting.fx_realised_account_missing"

    /**
     * Refuses a version whose legs cannot be an exchange rule, reading each account through
     * [accountOf] (null for one that cannot be read, which the account checks refuse by their own
     * code):
     *
     * - the legs of one fact sit on accounts of one currency ([FACT_CURRENCY_CONFLICT]): a fact
     *   feeding a USD account and a KES account needs two amounts and a single declared one can
     *   post to only one of them. Facts in different currencies, each on accounts of its own, are
     *   an exchange and pass;
     * - a rounding leg names the tenant's `FX_ROUNDING` account and no other
     *   ([ROUNDING_ACCOUNT_INVALID]), so the engine's bound on that account is the bound on the
     *   leg.
     */
    fun requireExchangeShape(
        legs: List<PostingRuleLeg>,
        accountOf: (UUID) -> GlAccount?,
    ) {
        legs.factLegs().groupBy { checkNotNull(it.amountSource) }.forEach { (fact, factLegs) ->
            val currencies =
                factLegs.mapNotNull { accountOf(it.resolvedAccountId())?.currencyCode }.toSet()
            if (currencies.size > 1) {
                throw InvalidOperationException(
                    code = FACT_CURRENCY_CONFLICT,
                    safeDetail =
                        "The legs of fact $fact sit on accounts in more than one currency, so " +
                            "no amount of it could post.",
                )
            }
        }
        val misdirected =
            legs.any {
                it.isRounding &&
                    accountOf(it.resolvedAccountId())?.designation !=
                    GlAccountDesignation.FX_ROUNDING
            }
        if (misdirected) {
            throw InvalidOperationException(
                code = ROUNDING_ACCOUNT_INVALID,
                safeDetail = "A rounding leg names the tenant's FX-rounding account.",
            )
        }
    }

    /**
     * Refuses a version whose flagged legs cannot be settlements (ADR 0058 decision 6): each names
     * a foreign monetary account (`posting_rule_legs_invalid` otherwise), and the tenant holds a
     * live `FX_REALISED` account to book the realised gain or loss to
     * ([REALISED_ACCOUNT_MISSING], [hasRealisedAccount] false). Asked at
     * submission and approval, where the author can act; the engine re-checks at posting.
     */
    fun requireSettlementShape(
        legs: List<PostingRuleLeg>,
        functionalCurrency: String,
        hasRealisedAccount: Boolean,
        accountOf: (UUID) -> GlAccount?,
    ) {
        val flagged = legs.filter { it.settlesAtCarrying }
        if (flagged.isEmpty()) {
            return
        }
        // The engine restates one line per account and branch and refuses two
        // (settlement_lines_not_combined). A leg's branch is its fact's, so two flagged legs of one
        // fact on one account could never post; legs of different facts may be of different
        // branches, which only the posting knows.
        val misdirected =
            flagged.any {
                val account = accountOf(it.resolvedAccountId())
                account == null || !account.isMonetary || account.currencyCode == functionalCurrency
            } ||
                flagged.map { it.resolvedAccountId() to it.amountSource }.distinct().size !=
                flagged.size
        if (misdirected) {
            throw InvalidOperationException(
                code = ROUNDING_ACCOUNT_INVALID,
                safeDetail =
                    "A settlement leg names a foreign monetary account and is the only one on " +
                        "it for its fact.",
            )
        }
        if (!hasRealisedAccount) {
            throw InvalidOperationException(
                code = REALISED_ACCOUNT_MISSING,
                safeDetail = "A settlement leg needs the organisation's FX-realised account.",
            )
        }
    }

    /**
     * The rounding leg of an exchange (ADR 0057 decision 3): the functional difference between
     * the two sides of [others], on the side that restores balance, or null when there is none.
     *
     * A leg in the functional currency counts at its own amount, a foreign one at its declared
     * functional amount. A foreign leg that declares none is left out of the sum and the rounding
     * leg is not derived at all: the journal is refused for the missing rate before any balance
     * question is asked, so a gap here would only be a second, misleading answer. The line is
     * in the functional currency (its account is the `FX_ROUNDING` account) and converts at par;
     * whether it is rounding and not a real imbalance is the engine's `FX_ROUNDING` bound, not
     * decided here.
     */
    internal fun deriveRoundingLeg(
        leg: PostingRuleLeg,
        others: List<PostingLeg>,
        functionalCurrency: String,
    ): PostingLeg? {
        var gap = BigDecimal.ZERO
        for (other in others) {
            val functional =
                other.functionalAmount
                    ?: other.amount.amount.takeIf { other.amount.currency == functionalCurrency }
                    ?: return null
            gap += if (other.side == PostingSide.DEBIT) functional else functional.negate()
        }
        if (gap.signum() == 0) {
            return null
        }
        return PostingLeg(
            accountId = leg.resolvedAccountId(),
            side = if (gap.signum() > 0) PostingSide.CREDIT else PostingSide.DEBIT,
            amount = MonetaryAmount(gap.abs(), functionalCurrency),
            narrative = leg.narrative,
            isRounding = true,
        )
    }
}
