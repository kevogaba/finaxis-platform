package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.application.opening.OpeningBatchStore
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * When a tenant's books opened, so that a statement can tell a year before it from a year with
 * nothing in it.
 */
@Component
class BooksOpening(
    private val openings: OpeningBatchStore,
) {
    /** The date of the tenant's posted opening batch, or null when it has none. */
    fun openedOn(organisationId: UUID): LocalDate? =
        openings
            .list(organisationId, OpeningBatchStatus.POSTED, 0, 1)
            .firstOrNull()
            ?.openingDate

    /** The rule for a window, which needs no read. */
    companion object {
        /**
         * The first day of [fromDate]..[toDate] that the books cover, or null when they opened at
         * or after its end and so cover none of it.
         */
        fun coversFrom(
            fromDate: LocalDate,
            toDate: LocalDate,
            openedOn: LocalDate?,
        ): LocalDate? = listOfNotNull(fromDate, openedOn?.plusDays(1)).max().takeIf { it <= toDate }
    }
}
