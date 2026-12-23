package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.application.FiscalPeriodStateStore
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** A resolved reporting window, whichever way the caller named it. */
data class ReportWindow(
    val fromDate: LocalDate,
    val toDate: LocalDate,
    val fiscalPeriodId: UUID?,
)

/**
 * The window of a statement, named as **either** a fiscal period **or** both ends of a date range:
 * they are different questions, and a request carrying both would silently prefer one. It does not
 * authorise; a caller checks its permission first, since naming a period reads it.
 */
@Component
class ReportWindowResolver(
    private val periods: FiscalPeriodStateStore,
) {
    /**
     * The window of the named period, or of the two dates; refuses both, neither, an unknown
     * period and a window wider than a report may be.
     */
    fun resolve(
        organisationId: UUID,
        fiscalPeriodId: UUID?,
        fromDate: LocalDate?,
        toDate: LocalDate?,
    ): ReportWindow =
        fiscalPeriodId?.let { periodWindow(organisationId, it, fromDate, toDate) }
            ?: dateWindow(fromDate, toDate)

    /** The window a period defines, taken from the period itself and never from the caller. */
    private fun periodWindow(
        organisationId: UUID,
        fiscalPeriodId: UUID,
        fromDate: LocalDate?,
        toDate: LocalDate?,
    ): ReportWindow {
        if (fromDate != null || toDate != null) {
            throw InvalidOperationException(
                code = PostingErrorCodes.REPORT_SCOPE_INVALID,
                safeDetail = "Name either a fiscal period or a date range, not both.",
            )
        }
        val period =
            periods.findById(FiscalPeriodKey(organisationId, fiscalPeriodId))
                ?: throw ResourceNotFoundException(
                    code = PostingErrorCodes.PERIOD_NOT_FOUND,
                    safeDetail = "No such fiscal period exists for this organisation.",
                )
        // A period's own bounds are not self-evidently narrow: the calendar permits a fiscal year
        // and its periods to be any length, so naming one must not become the way to ask for a
        // report the explicit date path refuses (BAL-07).
        ReportWindowPolicy.require(period.startDate, period.endDate)
        return ReportWindow(period.startDate, period.endDate, fiscalPeriodId)
    }

    /** The window an explicit range defines, once both ends are present and sane. */
    private fun dateWindow(
        fromDate: LocalDate?,
        toDate: LocalDate?,
    ): ReportWindow {
        if (fromDate == null || toDate == null) {
            throw InvalidOperationException(
                code = PostingErrorCodes.REPORT_SCOPE_INVALID,
                safeDetail = "Name either a fiscal period or both ends of a date range.",
            )
        }
        ReportWindowPolicy.require(fromDate, toDate)
        return ReportWindow(fromDate, toDate, null)
    }
}
