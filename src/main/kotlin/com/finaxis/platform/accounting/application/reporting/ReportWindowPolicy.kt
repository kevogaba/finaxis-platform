package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.InvalidOperationException
import java.time.LocalDate

/**
 * How wide a report's window may be, in **one** place for every report that takes one (BAL-07).
 *
 * The trial balance, the chart roll-up, the account ledger and the income statement each carried
 * their own copy of this check, and the copies did not agree: the statement's admitted 367 days
 * while the others had been corrected to 366, and the income statement named by **fiscal period**
 * skipped the check altogether, so a year, or a period, the calendar permits to be any length
 * turned `incomeStatement(fiscalPeriodId)` into the unbounded journal scan the date path refuses
 * (`INV-15`). Every window, however it is named, now goes through [require].
 */
object ReportWindowPolicy {
    /**
     * The widest window, in days, both ends included: a year and a day, which is what a full fiscal
     * year and a comparative annual report need, and the point past which a request stops being a
     * report and starts being an export.
     */
    const val MAXIMUM_RANGE_DAYS: Int = 366

    /**
     * Refuses a window that ends before it starts, or covers more than [MAXIMUM_RANGE_DAYS].
     *
     * Inclusive of both ends, so the widest legal window is `from + (MAXIMUM_RANGE_DAYS - 1)`;
     * comparing against `from + MAXIMUM_RANGE_DAYS` admits one day more than the constant and the
     * message both promise.
     */
    fun require(
        fromDate: LocalDate,
        toDate: LocalDate,
    ) {
        if (toDate.isBefore(fromDate)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.REPORT_RANGE_INVALID,
                safeDetail = "The reporting range must end on or after it starts.",
            )
        }
        if (fromDate.plusDays(MAXIMUM_RANGE_DAYS.toLong() - 1).isBefore(toDate)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.REPORT_RANGE_TOO_WIDE,
                safeDetail = "A reporting range covers at most $MAXIMUM_RANGE_DAYS days.",
            )
        }
    }
}
