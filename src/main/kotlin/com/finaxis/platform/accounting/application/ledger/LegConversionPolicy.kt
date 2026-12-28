package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.InvalidOperationException
import java.math.BigDecimal
import java.util.UUID

/**
 * How a leg converts into the functional currency (ADR 0050 decisions 3, 4 and 6): the rate's
 * shape, the check of a declared functional amount, and the bound on the `FX_ROUNDING` line.
 *
 * A **pure object**, like [PostingLegsPolicy], which runs it for every leg inside
 * [PostingLegsPolicy.settle]; a manual journal's draft and submission checks call it directly
 * so a maker meets the engine's own refusal before a checker does. A rate is functional units per
 * one unit of the leg's currency, positive and within `NUMERIC(20, 10)`, and refused rather than
 * rounded ([PostingErrorCodes.EXCHANGE_RATE_INVALID]). A leg in the functional currency converts at
 * exactly `1`. A leg in another currency declares its rate and its functional amount
 * ([PostingErrorCodes.EXCHANGE_RATE_REQUIRED]); the engine never converts at a rate it was not
 * given.
 */
object LegConversionPolicy {
    /** `journal_line.exchange_rate` is `NUMERIC(20, 10)`: ten fractional digits. */
    const val RATE_SCALE = 10

    /** `NUMERIC(20, 10)`: twenty digits less the ten fractional ones. */
    const val RATE_MAX_INTEGER_DIGITS = 10

    /** The rate of a leg in the functional currency, and the only one it may declare. */
    private val PAR: BigDecimal = BigDecimal.ONE

    /**
     * Validates a declared rate and returns it at [RATE_SCALE] (ADR 0050 decision 3): positive,
     * with at most [RATE_MAX_INTEGER_DIGITS] integer digits and [RATE_SCALE] fractional digits
     * once trailing zeros are stripped. A rate outside that is refused, never rounded, as
     * [MoneyPolicy.requireSettled] refuses an amount finer than its minor unit.
     */
    fun requireRate(rate: BigDecimal): BigDecimal {
        val stripped = rate.stripTrailingZeros()
        val fractionalDigits = maxOf(stripped.scale(), 0)
        val integerDigits = maxOf(stripped.precision() - stripped.scale(), 0)
        if (rate.signum() <= 0 ||
            fractionalDigits > RATE_SCALE ||
            integerDigits > RATE_MAX_INTEGER_DIGITS
        ) {
            throw InvalidOperationException(
                code = PostingErrorCodes.EXCHANGE_RATE_INVALID,
                safeDetail =
                    "An exchange rate is positive, with at most $RATE_MAX_INTEGER_DIGITS integer " +
                        "and $RATE_SCALE fractional digits.",
            )
        }
        // Exact: the scale only grows, because at most RATE_SCALE fractional digits remain.
        return stripped.setScale(RATE_SCALE, MoneyPolicy.ROUNDING)
    }

    /**
     * Applies ADR 0050 decision 4 to one caller-written leg, and nothing else: its amount settled,
     * its rate validated, and its declared functional amount compared with `amount × rate` rounded
     * `HALF_EVEN` at [functionalCurrency]'s minor unit. Returns the leg at storage scale carrying
     * both conversion values. A manual journal's submission calls it before the engine sees the
     * lines; [PostingLegsPolicy.settle] with [LegConversion.DECLARED] runs the same check again at
     * posting.
     */
    fun convertDeclared(
        leg: PostingLeg,
        functionalCurrency: String,
    ): PostingLeg =
        convert(
            leg.copy(amount = MoneyPolicy.requireSettled(leg.amount)),
            functionalCurrency,
            recompute = true,
        )

    /**
     * Bounds the line on the tenant's `FX_ROUNDING` account (ADR 0050 decision 6), so that it can
     * only ever carry rounding: at most one such line per journal, and the journal's **unrounded**
     * conversions must balance. `U` is the signed sum (debits positive, credits negative) over
     * every **other** leg of `amount × rate` before rounding, a leg in [functionalCurrency] at its
     * rate of `1`, and `|U|` must be less than half a minor unit of [functionalCurrency].
     *
     * With consistent rates `U` is exactly zero and the rounding line carries only the converted
     * legs' rounding. Two legs of one currency at different rates make `U` the FX difference
     * itself (EUR 1 at `1` against EUR 1 at `1.01` in a USD tenant is `U = -0.01`), refused
     * however small, because an FX difference belongs on an ordinary account. An exchange through
     * two foreign currencies can leave a `U` under half a minor unit, which cannot be told apart
     * from rounding and is not material, so it passes. [legs] are converted legs; a journal with
     * no line on the account passes untouched. Whether a journal is held to this at all is
     * [boundsFxRoundingLine].
     */
    fun requireFxRoundingLine(
        legs: List<PostingLeg>,
        functionalCurrency: String,
        accountOf: (UUID) -> GlAccount?,
    ) {
        val (rounding, others) =
            legs.partition {
                accountOf(it.accountId)?.designation == GlAccountDesignation.FX_ROUNDING
            }
        if (rounding.isEmpty()) {
            return
        }
        val unrounded =
            others.sumOf { leg ->
                val rate = requireNotNull(leg.functionalPerUnitRate) { "a converted leg" }
                val product = leg.amount.amount.multiply(rate)
                if (leg.side == PostingSide.DEBIT) product else product.negate()
            }
        val halfMinorUnit =
            BigDecimal("0.5").movePointLeft(
                MoneyPolicy.requireCurrency(functionalCurrency).defaultFractionDigits,
            )
        if (rounding.size > 1 || unrounded.abs() >= halfMinorUnit) {
            throw InvalidOperationException(
                code = PostingErrorCodes.FX_ROUNDING_LINE_INVALID,
                safeDetail =
                    "A journal carries at most one line on the FX-rounding account, and only " +
                        "when its other lines, converted before rounding, balance to within " +
                        "half a minor unit of $functionalCurrency; an FX difference goes to an " +
                        "ordinary account.",
            )
        }
    }

    /**
     * Whether a journal of [entryType] is held to [requireFxRoundingLine] (ADR 0050 decision 6),
     * which the engine passes to [PostingLegsPolicy.settle]. Two kinds of journal are exempt:
     *
     * - a `REVERSAL`, which mirrors lines that were admitted when they were posted (decision 9);
     * - a year-end `CLOSING` journal (ADR 0049, #370), which must clear the FX-rounding account's
     *   whole year - many journals' rounding - in a journal with no foreign line. That entry type
     *   does not exist yet. This `when` names every type and has no `else`, so the change that
     *   adds `CLOSING` to [JournalEntryType] does not compile until it answers `false` here.
     *
     * A `REVALUATION` journal (`V54`, ADR 0055) is exempt too: it carries no `FX_ROUNDING` line,
     * and its zero-amount lines are not conversions a rounding residue could belong to.
     */
    fun boundsFxRoundingLine(entryType: JournalEntryType): Boolean =
        when (entryType) {
            JournalEntryType.STANDARD,
            JournalEntryType.MANUAL,
            JournalEntryType.OPENING,
            JournalEntryType.APPROPRIATION,
            JournalEntryType.ACCRUAL,
            -> true

            JournalEntryType.REVERSAL,
            JournalEntryType.REVALUATION,
            JournalEntryType.CLOSING,
            -> false
        }

    /**
     * Fills or checks [leg]'s conversion, its amount already settled: at par for a leg in
     * [functionalCurrency], from its declarations otherwise. With [recompute] a foreign leg's
     * functional amount must be the rounded product exactly; without it (a rule's allocation,
     * [LegConversion.ALLOCATED]) it must still be positive, at the functional minor unit and
     * storable.
     */
    internal fun convert(
        leg: PostingLeg,
        functionalCurrency: String,
        recompute: Boolean,
    ): PostingLeg =
        if (leg.amount.currency == functionalCurrency) {
            convertAtPar(leg)
        } else {
            convertForeign(leg, functionalCurrency, recompute)
        }

    /**
     * A leg in the functional currency: a declared rate must be exactly `1` and a declared
     * functional amount must equal the amount; either may be left out and is filled.
     */
    private fun convertAtPar(leg: PostingLeg): PostingLeg {
        val rate = leg.functionalPerUnitRate
        if (rate != null && rate.compareTo(PAR) != 0) {
            throw InvalidOperationException(
                code = PostingErrorCodes.EXCHANGE_RATE_INVALID,
                safeDetail = "A leg in the functional currency converts at a rate of exactly 1.",
            )
        }
        val declared = leg.functionalAmount
        if (declared != null && declared.compareTo(leg.amount.amount) != 0) {
            throw functionalAmountMismatch()
        }
        return leg.copy(functionalPerUnitRate = PAR, functionalAmount = leg.amount.amount)
    }

    /**
     * A leg in another currency declares both its rate and its functional amount. A recomputed
     * product that rounds to zero, or an allocated amount that is not positive, is refused by
     * name before `CHECK (functional_amount > 0)` could refuse it as a `23514`.
     */
    private fun convertForeign(
        leg: PostingLeg,
        functionalCurrency: String,
        recompute: Boolean,
    ): PostingLeg {
        if (leg.amount.amount.signum() == 0) {
            return convertZeroAmount(leg, functionalCurrency)
        }
        val declaredRate = leg.functionalPerUnitRate
        val declared = leg.functionalAmount
        if (declaredRate == null || declared == null) {
            throw InvalidOperationException(
                code = PostingErrorCodes.EXCHANGE_RATE_REQUIRED,
                safeDetail =
                    "A ${leg.amount.currency} leg declares its exchange rate and its functional " +
                        "amount; the engine never converts at a rate it was not given.",
            )
        }
        val rate = requireRate(declaredRate)
        val expected =
            if (recompute) {
                MoneyPolicy.roundToMinorUnit(leg.amount.amount.multiply(rate), functionalCurrency)
            } else {
                declared
            }
        requireFunctional(declared, expected)
        val functional = MoneyPolicy.requireSettled(MonetaryAmount(declared, functionalCurrency))
        return leg.copy(functionalPerUnitRate = rate, functionalAmount = functional.amount)
    }

    /** [declared] is [expected], and [expected] is positive. */
    private fun requireFunctional(
        declared: BigDecimal,
        expected: BigDecimal,
    ) {
        if (expected.signum() <= 0) {
            throw InvalidOperationException(
                code = PostingErrorCodes.FUNCTIONAL_AMOUNT_ROUNDS_TO_ZERO,
                safeDetail = "The amount converts to less than half a functional minor unit.",
            )
        }
        if (declared.compareTo(expected) != 0) {
            throw functionalAmountMismatch()
        }
    }
}

private fun functionalAmountMismatch() =
    InvalidOperationException(
        code = PostingErrorCodes.FUNCTIONAL_AMOUNT_MISMATCH,
        safeDetail =
            "The functional amount is not the amount times the exchange rate, rounded at " +
                "the functional currency's minor unit.",
    )

/**
 * A foreign leg with a **zero** own-currency amount, which only a `REVALUATION` journal and the
 * reversal of one reach (`V54`, ADR 0055 decision 3): it changes the functional value of a
 * foreign balance and leaves the own-currency amount alone. There is no product to recompute,
 * so the declared functional amount is the adjustment itself: positive, settled at the
 * functional minor unit and storable, at a validated rate (the closing rate, or the original's
 * on a reversal). A zero in both currencies is an empty line and is refused.
 */
private fun convertZeroAmount(
    leg: PostingLeg,
    functionalCurrency: String,
): PostingLeg {
    val declaredRate = leg.functionalPerUnitRate
    val declared = leg.functionalAmount
    if (declaredRate == null || declared == null) {
        throw InvalidOperationException(
            code = PostingErrorCodes.EXCHANGE_RATE_REQUIRED,
            safeDetail =
                "A ${leg.amount.currency} leg declares its exchange rate and its functional " +
                    "amount; the engine never converts at a rate it was not given.",
        )
    }
    if (declared.signum() <= 0) {
        throw InvalidOperationException(
            code = MoneyPolicy.AMOUNT_NOT_POSITIVE,
            safeDetail =
                "A leg with no amount in its own currency carries a functional amount.",
        )
    }
    val rate = LegConversionPolicy.requireRate(declaredRate)
    val functional = MoneyPolicy.requireSettled(MonetaryAmount(declared, functionalCurrency))
    return leg.copy(functionalPerUnitRate = rate, functionalAmount = functional.amount)
}
