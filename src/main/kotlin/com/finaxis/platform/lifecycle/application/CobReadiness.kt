package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.accounting.CloseReadinessSnapshot
import com.finaxis.platform.accounting.PostingPeriodAvailability
import com.finaxis.platform.accounting.RetainedEarningsReadiness
import com.finaxis.platform.common.dayend.DayEndCheck
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import java.time.LocalDate

/** Whether a failed check stops [CobReadinessView.ready] or only advises (ADR 0038). */
enum class CobCheckSeverity {
    /** A failed blocking check makes the tenant not ready. */
    BLOCKING,

    /** An advisory check can only warn; it never changes `ready`. */
    ADVISORY,
}

/** The outcome of one close-of-business readiness check. */
enum class CobCheckStatus {
    /** Nothing open for this check. */
    PASS,

    /** A blocking check found open work. */
    FAIL,

    /** An advisory check found open work; the tenant can still close. */
    WARN,
}

/**
 * One close-of-business readiness check.
 *
 * @property code stable machine-readable check name.
 * @property detail human-readable result; never carries ids or amounts.
 * @property count how many items the check found, for the checks that count items.
 */
data class CobReadinessCheck(
    val code: String,
    val severity: CobCheckSeverity,
    val status: CobCheckStatus,
    val detail: String,
    val count: Long? = null,
)

/**
 * A point-in-time answer to *"is this tenant ready to start close-of-business?"* (#168). A read of
 * it locks nothing; `cob/start` and an advance by hand ask again under the business date's lock and
 * refuse while a blocking check fails (#582, ADR 0067 M14).
 *
 * @property ready true when no [CobCheckSeverity.BLOCKING] check failed.
 */
data class CobReadinessView(
    val businessDate: LocalDate,
    val status: String,
    val ready: Boolean,
    val checks: List<CobReadinessCheck>,
) {
    /** The codes of the blocking checks that failed. */
    val failedCodes: List<String>
        get() = checks.filter { it.status == CobCheckStatus.FAIL }.map { it.code }
}

/** Builds the list of readiness checks from the facts read and what other modules contribute. */
internal object CobReadinessChecks {
    const val BUSINESS_DATE_OPEN = "business_date_open"
    const val ORGANISATION_ACTIVE = "organisation_active"
    const val MANUAL_JOURNALS_PENDING_APPROVAL = "manual_journals_pending_approval"
    const val MANUAL_JOURNALS_DRAFT = "manual_journals_draft"
    const val RECONCILIATION_BREAKS = "reconciliation_breaks"
    const val RECONCILIATION_TOLERANCE_MATCHES = "reconciliation_tolerance_matches"
    const val NEXT_BUSINESS_DATE_PERIOD_OPEN = "next_business_date_period_open"
    const val RETAINED_EARNINGS_ACCOUNT_DESIGNATED = "retained_earnings_account_designated"

    /**
     * Builds the checks. [nextPeriod] is what accounting says about the day after [businessDate]:
     * a day nobody can post on is an outage the moment the date reaches it, and nothing else
     * predicts it (#363, COA-14). [retainedEarnings] is the year-end advice (#370, ADR 0059): it
     * defaults to not due, which is what a caller that only wants `ready` passes, since the
     * check can only warn. [contributed] is what the other modules found ([DayEndCheck]). One fact
     * per check family, each read by its own port call, so a holder
     * type would only rename the parameter list.
     */
    @Suppress("LongParameterList")
    fun evaluate(
        businessDate: LocalDate,
        businessDateStatus: String,
        organisationState: OrganisationLifecycleState?,
        accounting: CloseReadinessSnapshot,
        nextPeriod: PostingPeriodAvailability,
        retainedEarnings: RetainedEarningsReadiness = RetainedEarningsReadiness.NOT_DUE,
        contributed: List<DayEndCheck> = emptyList(),
    ): CobReadinessView {
        val checks =
            listOf(
                businessDateOpen(businessDateStatus),
                organisationActive(organisationState),
                pendingApproval(accounting.pendingApprovalManualJournals),
                advisory(
                    MANUAL_JOURNALS_DRAFT,
                    accounting.draftManualJournals,
                    "No draft manual journals.",
                    "${accounting.draftManualJournals} draft manual journal(s) are not yet " +
                        "submitted.",
                ),
                advisory(
                    RECONCILIATION_BREAKS,
                    accounting.latestBreakRuns,
                    "No control account's latest reconciliation run is a break.",
                    "${accounting.latestBreakRuns} control account(s) have an unresolved " +
                        "reconciliation break.",
                ),
                advisory(
                    RECONCILIATION_TOLERANCE_MATCHES,
                    accounting.latestToleranceMatchedRuns,
                    "No control account's latest reconciliation run passed on a tolerance.",
                    "${accounting.latestToleranceMatchedRuns} control account(s) have a latest " +
                        "reconciliation run that matched only within a tolerance.",
                ),
                nextPeriodOpen(nextPeriod),
                retainedEarningsDesignated(retainedEarnings),
            ) + contributed.map(::contributed)
        val ready =
            checks.none {
                it.severity == CobCheckSeverity.BLOCKING && it.status == CobCheckStatus.FAIL
            }
        return CobReadinessView(businessDate, businessDateStatus, ready, checks)
    }

    /**
     * A tenant that has not adopted accounting (no fiscal calendar and no approved GL account)
     * passes: there is no period for the next date to lack, and the check is not applicable until
     * it does.
     * A tenant with an approved chart but no calendar is `MISSING` and fails (#437).
     */
    private fun nextPeriodOpen(availability: PostingPeriodAvailability) =
        blocking(
            NEXT_BUSINESS_DATE_PERIOD_OPEN,
            availability == PostingPeriodAvailability.OPEN ||
                availability == PostingPeriodAvailability.NO_CALENDAR,
            when (availability) {
                PostingPeriodAvailability.OPEN -> {
                    "The fiscal period covering the next business date is OPEN."
                }

                PostingPeriodAvailability.NO_CALENDAR -> {
                    "Accounting is not in use; the next business date's period is not checked."
                }

                PostingPeriodAvailability.MISSING -> {
                    "No fiscal period covers the next business date; provision one before the " +
                        "date reaches it."
                }

                PostingPeriodAvailability.NOT_YET_OPEN -> {
                    "The fiscal period covering the next business date has not been opened; " +
                        "open it before the date reaches it."
                }

                PostingPeriodAvailability.CLOSED -> {
                    "The fiscal period covering the next business date is closed; postings " +
                        "dated then would be refused."
                }
            },
        )

    /**
     * Warns while a fiscal year is due to close and no account carries the retained-earnings
     * designation: the year's final period close would be refused. Advisory, because the account
     * can still be designated before the close, and never counted.
     */
    private fun retainedEarningsDesignated(readiness: RetainedEarningsReadiness) =
        CobReadinessCheck(
            RETAINED_EARNINGS_ACCOUNT_DESIGNATED,
            CobCheckSeverity.ADVISORY,
            if (readiness == RetainedEarningsReadiness.MISSING) {
                CobCheckStatus.WARN
            } else {
                CobCheckStatus.PASS
            },
            when (readiness) {
                RetainedEarningsReadiness.NOT_DUE -> {
                    "No fiscal year is due to close; no retained-earnings account is needed yet."
                }

                RetainedEarningsReadiness.DESIGNATED -> {
                    "An ACTIVE retained-earnings account is designated for the year-end close."
                }

                RetainedEarningsReadiness.MISSING -> {
                    "A fiscal year is due to close and no ACTIVE account is designated " +
                        "RETAINED_EARNINGS; its final period cannot close without one."
                }
            },
        )

    private fun contributed(check: DayEndCheck) =
        if (check.blocking) {
            blocking(check.code, check.open == 0L, check.detail, check.open)
        } else {
            advisory(check.code, check.open, check.detail, check.detail)
        }

    private fun businessDateOpen(status: String) =
        if (status == OPEN) {
            blocking(BUSINESS_DATE_OPEN, true, "The business date is OPEN.")
        } else {
            blocking(
                BUSINESS_DATE_OPEN,
                false,
                "The business date is $status; close-of-business starts only from OPEN.",
            )
        }

    private fun organisationActive(state: OrganisationLifecycleState?) =
        if (state == OrganisationLifecycleState.ACTIVE) {
            blocking(ORGANISATION_ACTIVE, true, "The organisation is ACTIVE.")
        } else {
            blocking(ORGANISATION_ACTIVE, false, "The organisation is ${state ?: "UNKNOWN"}.")
        }

    private fun pendingApproval(count: Long) =
        blocking(
            MANUAL_JOURNALS_PENDING_APPROVAL,
            count == 0L,
            if (count == 0L) {
                "No manual journals are awaiting approval."
            } else {
                "$count manual journal(s) await approval; decide them before closing."
            },
            count,
        )

    private const val OPEN = "OPEN"
}

private fun blocking(
    code: String,
    passed: Boolean,
    detail: String,
    count: Long? = null,
) = CobReadinessCheck(
    code,
    CobCheckSeverity.BLOCKING,
    if (passed) CobCheckStatus.PASS else CobCheckStatus.FAIL,
    detail,
    count,
)

private fun advisory(
    code: String,
    count: Long,
    passDetail: String,
    warnDetail: String,
) = CobReadinessCheck(
    code,
    CobCheckSeverity.ADVISORY,
    if (count == 0L) CobCheckStatus.PASS else CobCheckStatus.WARN,
    if (count == 0L) passDetail else warnDetail,
    count,
)
