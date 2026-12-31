package com.finaxis.platform.lending.domain

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.util.Currency

/** A charge of the product and what it comes to each time it is taken. */
data class QuotedCharge(
    val charge: LoanCharge,
    val amount: BigDecimal,
) {
    override fun toString(): String = "QuotedCharge(code=${charge.code})"
}

/** The loan the calculator is asked about. */
data class QuoteRequest(
    /** What the member asks for, before any charge. */
    val amount: BigDecimal,
    val instalments: Int,
    val paidOutOn: LocalDate,
) {
    override fun toString(): String = "QuoteRequest(instalments=$instalments)"
}

/**
 * A loan on the terms of a product, to the last instalment, when it is paid on time (ADR 0069 N4,
 * N6). The charge for clearing it early is no part of it.
 */
data class LoanQuote(
    val request: QuoteRequest,
    val charges: List<QuotedCharge>,
    val lines: List<ScheduleLine>,
    /** The first instalments that pay nothing. */
    val interestGrace: Int,
) {
    /** Held back from what the member gets. */
    val deducted: BigDecimal get() = chargesOf(ChargeTiming.DEDUCTED)

    /** Added to the principal. */
    val capitalised: BigDecimal get() = chargesOf(ChargeTiming.CAPITALISED)

    /** What the member owes from the first day. */
    val principal: BigDecimal get() = request.amount + capitalised

    /** What the member gets. */
    val received: BigDecimal get() = request.amount - deducted

    /** The interest over the whole term. */
    val totalInterest: BigDecimal get() = lines.sumOf { it.interestDue }

    /** The charges paid with the instalments over the whole term. */
    val totalFees: BigDecimal get() = lines.sumOf(::feesOf)

    /** Everything the member pays after the payout. */
    val totalPayable: BigDecimal get() = principal + totalInterest + totalFees

    /** What the loan costs a year with its interest and its charges, in percent. */
    val effectiveRatePercent: BigDecimal by lazy {
        EffectiveRate.percentOf(
            received,
            request.paidOutOn,
            lines.map { LoanPayment(it.period.dueOn, totalOf(it)) },
        )
    }

    /** The charges due with [line]: none while nothing is due. */
    fun feesOf(line: ScheduleLine): BigDecimal =
        if (line.number <= interestGrace) BigDecimal.ZERO else chargesOf(ChargeTiming.PERIODIC)

    /** Everything due with [line]. */
    fun totalOf(line: ScheduleLine): BigDecimal =
        line.principalDue + line.interestDue + feesOf(line)

    override fun toString(): String = "LoanQuote(instalments=${lines.size})"

    private fun chargesOf(timing: ChargeTiming): BigDecimal =
        charges.filter { it.charge.timing == timing }.sumOf { it.amount }
}

/** Works out what a loan would be. Pure: nothing is stored and nothing is read. */
object LoanQuotes {
    private val HUNDRED = BigDecimal(100)

    /** What is wrong with asking for [request] under [terms], or null. */
    fun problemWith(
        terms: LoanTerms,
        request: QuoteRequest,
        currencyCode: String,
    ): TermsProblem? =
        unless(
            isAmount(request.amount, currencyCode) &&
                request.amount in terms.amountMin..terms.amountMax,
            "amount",
            "The amount is not one that the product lends.",
        ) ?: unless(
            request.instalments in terms.repayment.instalmentsMin..terms.repayment.instalmentsMax,
            "instalments",
            "The product has no loan of so many instalments.",
        )

    /**
     * The loan [request] asks for under [terms], or null when the amount is too small for its
     * charges, or for so many instalments of so coarse a rounding step. A percent is of what was
     * asked for, or of [chargedOn] for a loan that already runs.
     */
    fun of(
        terms: LoanTerms,
        request: QuoteRequest,
        currencyCode: String,
        chargedOn: BigDecimal = request.amount,
    ): LoanQuote? {
        val scale = Currency.getInstance(currencyCode).defaultFractionDigits
        val amount = request.amount.setScale(scale)
        val charges =
            terms.charges
                .filter { it.timing != ChargeTiming.AT_PAYOFF }
                .map { QuotedCharge(it, chargeOn(chargedOn, it, scale)) }
        val repayment = terms.repayment
        val quote =
            LoanQuote(
                request = request.copy(amount = amount),
                charges = charges,
                lines = emptyList(),
                interestGrace = repayment.interestGrace,
            )
        if (quote.received.signum() <= 0) return null
        return LoanSchedule
            .of(
                ScheduleBasis(
                    principal = quote.principal,
                    interest = terms.interest,
                    periods = DueDates.of(repayment, request.paidOutOn, request.instalments),
                    principalGrace = repayment.principalGrace,
                    interestGrace = repayment.interestGrace,
                    roundingStep = repayment.roundingStep,
                    scale = scale,
                ),
            )?.let { quote.copy(lines = it) }
    }

    /**
     * What [charge] comes to on [amount]: a percent is of what was asked for, or of what is cleared
     * early.
     */
    fun chargeOn(
        amount: BigDecimal,
        charge: LoanCharge,
        scale: Int,
    ): BigDecimal {
        if (charge.basis == ChargeBasis.FLAT) return charge.value.setScale(scale)
        val part = (amount * charge.value).divide(HUNDRED, scale, RoundingMode.HALF_EVEN)
        val least = maxOf(part, charge.minimum ?: part)
        return minOf(least, charge.maximum ?: least).setScale(scale)
    }
}
