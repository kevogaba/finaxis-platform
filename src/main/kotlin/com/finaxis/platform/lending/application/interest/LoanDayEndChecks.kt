package com.finaxis.platform.lending.application.interest

import com.finaxis.platform.common.dayend.DayEndCheck
import com.finaxis.platform.common.dayend.DayEndChecks
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * Says at the end of the day that the interest of an earlier day is not posted (#616), such as for
 * a missing account. It never holds the day: the next run makes up for it, and an act on a loan
 * works out what it needs itself.
 */
@Component
class LoanDayEndChecks(
    private val runs: LoanInterestRunStore,
) : DayEndChecks {
    override fun of(
        organisationId: UUID,
        businessDate: LocalDate,
    ): List<DayEndCheck> =
        listOf(
            DayEndCheck(
                code = "loan_interest_posted",
                blocking = false,
                open =
                    runs
                        .scopes(organisationId)
                        .mapNotNull(runs::nextDay)
                        .count { it < businessDate }
                        .toLong(),
                detail =
                    "Loan products of a branch whose interest is not posted for every day before " +
                        "this one; it is made up for when the day ends.",
            ),
        )
}
