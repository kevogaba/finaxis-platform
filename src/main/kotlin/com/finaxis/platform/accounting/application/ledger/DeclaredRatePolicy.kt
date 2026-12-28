package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.common.application.InvalidOperationException
import java.math.BigDecimal
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * The check of a caller-declared rate against the approved reference (ADR 0054 decisions 3, 4 and
 * 6), the sibling of [LegConversionPolicy]'s ADR 0050 rules: a **pure object**, so the engine, the
 * dry run, the previews and a manual journal's submission cannot disagree about it. It is a
 * function of the leg's currency, its declared rate, the posting date and the
 * [ExchangeRateCheckSnapshot] the caller read, and it reads nothing itself. It is a separate object
 * from [LegConversionPolicy] only because that one is at the function budget.
 */
object DeclaredRatePolicy {
    /** Basis points per whole: a band of `bps` is `bps / 10000` of the reference. */
    private val BASIS_POINTS = BigDecimal(10_000)

    /** Business dates in an error text, `dd-MM-yyyy` like the public API. */
    private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")

    /**
     * Whether a journal of [entryType] has its declared rates checked against the approved
     * reference (ADR 0054 decision 6). A `REVERSAL` is exempt, because it mirrors lines that were
     * admitted when they were posted, and so is a `REVALUATION` (`V54`, ADR 0055 decision 4),
     * whose rate is the approved `CLOSING` rate itself. This `when` names every type and has no
     * `else`, so a new entry type does not compile until it answers (`CLOSING`, #370, is derived
     * from the ledger at par and answers `false`).
     */
    fun checksDeclaredRates(entryType: JournalEntryType): Boolean =
        when (entryType) {
            JournalEntryType.STANDARD, JournalEntryType.MANUAL, JournalEntryType.ACCRUAL -> true

            JournalEntryType.REVERSAL,
            JournalEntryType.REVALUATION,
            JournalEntryType.CLOSING,
            JournalEntryType.OPENING,
            JournalEntryType.APPROPRIATION,
            -> false
        }

    /**
     * Judges one foreign leg's [declaredRate] on [postingDate] against [snapshot], by pure
     * arithmetic (ADR 0054 decisions 3 and 4). Not enforcing is [RateCheckOutcome.NOT_ENFORCED]. A
     * reference is usable when it is the approved `DAILY` row the snapshot holds for the currency,
     * dated no later than [postingDate] and no earlier than the currency's `max_rate_age_days`
     * before it; none is [RateCheckOutcome.MISSING]. The rate is within when `|d - r| <= r * bps /
     * 10000`, computed exactly as `|d - r| * 10000 <= r * bps` (no division, so nothing rounds) and
     * the band edge is within. The comparison is on the declared rate, so an inverted rate (`1 /
     * 129.5`) is far outside any sane band against `129.5`.
     */
    fun checkDeclaredRate(
        currencyCode: String,
        declaredRate: BigDecimal,
        postingDate: LocalDate,
        snapshot: ExchangeRateCheckSnapshot,
    ): RateCheckOutcome {
        val tolerance = snapshot.toleranceFor(currencyCode)
        if (!snapshot.enforcing || tolerance == null) {
            return RateCheckOutcome.NOT_ENFORCED
        }
        val reference =
            referenceFor(currencyCode, postingDate, snapshot) ?: return RateCheckOutcome.MISSING
        val distance = declaredRate.subtract(reference.functionalPerUnitRate).abs()
        val allowance = reference.functionalPerUnitRate.multiply(BigDecimal(tolerance.toleranceBps))
        return if (distance.multiply(BASIS_POINTS) <= allowance) {
            RateCheckOutcome.WITHIN
        } else {
            RateCheckOutcome.OUTSIDE
        }
    }

    /**
     * The reference a declared rate of [currencyCode] on [postingDate] is judged against: the
     * snapshot's approved `DAILY` row, when it is dated no later than [postingDate] and no earlier
     * than the currency's `max_rate_age_days` before it (the widest bound there is when the tenant
     * does not enforce, whatever overrides it holds, which is what a product reading it for a
     * non-enforcing tenant is given).
     * The one lookup the engine's check and the product read port share.
     */
    fun referenceFor(
        currencyCode: String,
        postingDate: LocalDate,
        snapshot: ExchangeRateCheckSnapshot,
    ): ReferenceRate? {
        val maxAge =
            snapshot
                .takeIf { it.enforcing }
                ?.toleranceFor(currencyCode)
                ?.maxRateAgeDays
                ?: ExchangeRateCheckReader.MAX_RATE_AGE_DAYS
        return snapshot.references[currencyCode]?.takeIf {
            !it.rateDate.isAfter(postingDate) &&
                !it.rateDate.isBefore(postingDate.minusDays(maxAge.toLong()))
        }
    }

    /**
     * Applies [checkDeclaredRate] to a settled foreign leg of [currencyCode] declaring [rate],
     * reports the outcome to [check]'s observer, and refuses an outside or missing one with
     * [PostingErrorCodes.EXCHANGE_RATE_OUTSIDE_TOLERANCE] or
     * [PostingErrorCodes.EXCHANGE_RATE_REFERENCE_MISSING] (both 422). The detail names the
     * currency and the posting date, never a rate or an amount.
     */
    fun requireWithinReference(
        check: DeclaredRateCheck,
        currencyCode: String,
        rate: BigDecimal,
    ) {
        val outcome = checkDeclaredRate(currencyCode, rate, check.postingDate, check.snapshot)
        check.observe(outcome)
        val date = check.postingDate.format(DATE_FORMAT)
        when (outcome) {
            RateCheckOutcome.OUTSIDE -> {
                throw InvalidOperationException(
                    code = PostingErrorCodes.EXCHANGE_RATE_OUTSIDE_TOLERANCE,
                    safeDetail =
                        "The $currencyCode rate declared for $date is outside the tolerance " +
                            "of the approved reference rate.",
                )
            }

            RateCheckOutcome.MISSING -> {
                throw InvalidOperationException(
                    code = PostingErrorCodes.EXCHANGE_RATE_REFERENCE_MISSING,
                    safeDetail = "No approved $currencyCode reference rate is in range of $date.",
                )
            }

            RateCheckOutcome.WITHIN, RateCheckOutcome.NOT_ENFORCED -> {
                // Admitted: nothing to refuse.
            }
        }
    }
}
