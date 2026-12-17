package com.finaxis.platform.accounting.application.yearend

import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.FiscalYearStructureStore
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.YearEndClosePreview
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.InvalidOperationException
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The read half of the year-end close (ADR 0059 decision 6): the plan the close would post as the
 * ledger stands, for the preview route. The caller has already authorised the read and opened the
 * `REPEATABLE_READ` transaction this one insists on.
 */
@Component
class YearEndClosePreviewReader(
    private val planner: YearEndClosePlanner,
    private val tenants: AccountingTenantLookup,
    private val snapshots: SnapshotIsolationGuard,
    private val fiscalYears: FiscalYearStructureStore,
) {
    /** The preview of [fiscalYearId], whose last day is [yearEnd]. */
    fun read(
        organisationId: UUID,
        fiscalYearId: UUID,
        yearEnd: LocalDate,
    ): YearEndClosePreview {
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "A year-end close preview",
        )
        val functional =
            tenants.functionalCurrencyOf(organisationId)
                ?: throw InvalidOperationException(
                    code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                    safeDetail = "The organisation has no functional currency.",
                )
        return YearEndClosePreview(
            fiscalYearId = fiscalYearId,
            asOf = yearEnd,
            functionalCurrencyCode = functional,
            retainedEarningsDesignated = fiscalYears.hasActiveRetainedEarnings(organisationId),
            plan = planner.plan(organisationId, yearEnd, functional),
        )
    }
}
