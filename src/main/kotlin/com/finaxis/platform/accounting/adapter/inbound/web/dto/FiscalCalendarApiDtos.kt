package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.ExpectedRefusal
import com.finaxis.platform.accounting.application.FiscalPeriodCloseEvidence
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestSnapshot
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestStatus
import com.finaxis.platform.accounting.application.FiscalPeriodView
import com.finaxis.platform.accounting.application.FiscalYearSummary
import com.finaxis.platform.accounting.application.YearEndClosePreview
import com.finaxis.platform.accounting.domain.FiscalCalendarPlanner
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.WeekPatternKind
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.common.web.api.toResponse
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** The longest fiscal-year code a request may carry. */
const val FISCAL_YEAR_CODE_MAX_LENGTH = 32

/** The longest fiscal-year or fiscal-period name a request may carry. */
const val FISCAL_NAME_MAX_LENGTH = FiscalCalendarPlanner.MAX_PERIOD_NAME_LENGTH

/** How a fiscal year is laid out: the layouts of the planner, plus an undivided year. */
enum class FiscalYearLayoutKind {
    /** Twelve calendar months from a start month. */
    CALENDAR_MONTHS,

    /** A 4-4-5 or 13 x 4-week pattern from a start date. */
    WEEK_PATTERN,

    /** Periods the caller lists, validated and not generated. */
    EXPLICIT,

    /** A year with bounds and no periods, tiled later with the add-period route. */
    UNDIVIDED,
}

/**
 * The layout of a new fiscal year, one flat object whose [kind] decides which of the other
 * fields it needs. A field the kind does not use is refused, so a body never carries a value the
 * server would silently ignore.
 */
data class FiscalYearLayoutRequest(
    @field:NotNull
    val kind: FiscalYearLayoutKind? = null,
    @field:Min(FISCAL_START_YEAR_MIN)
    @field:Max(FISCAL_START_YEAR_MAX)
    @field:Schema(description = "CALENDAR_MONTHS: the calendar year the fiscal year starts in.")
    val startYear: Int? = null,
    @field:Min(1)
    @field:Max(MONTHS_IN_A_YEAR)
    @field:Schema(description = "CALENDAR_MONTHS: the starting month, 1 (January) to 12.")
    val startMonth: Int? = null,
    @field:Schema(description = "WEEK_PATTERN and UNDIVIDED: the first day, dd-MM-yyyy.")
    val startDate: LocalDate? = null,
    @field:Schema(description = "UNDIVIDED: the last day, dd-MM-yyyy.")
    val endDate: LocalDate? = null,
    @field:Schema(description = "WEEK_PATTERN: FOUR_FOUR_FIVE or THIRTEEN_FOUR_WEEK.")
    val pattern: WeekPatternKind? = null,
    @field:Schema(description = "WEEK_PATTERN: give the last period a 53rd week. Default false.")
    val fiftyThirdWeek: Boolean? = null,
    @field:Size(min = 1, max = FiscalCalendarPlanner.MAX_PERIODS_PER_YEAR)
    @field:Schema(description = "EXPLICIT: the periods, in order, at most 53.")
    val periods: List<
        @NotNull @Valid
        ExplicitPeriodRequest,
    >? = null,
)

/** One period of an `EXPLICIT` layout. */
data class ExplicitPeriodRequest(
    @field:NotNull
    val startDate: LocalDate? = null,
    @field:NotNull
    val endDate: LocalDate? = null,
    @field:Size(max = FISCAL_NAME_MAX_LENGTH)
    val name: String? = null,
)

/** Request payload for creating a fiscal year. */
data class CreateFiscalYearRequest(
    @field:NotBlank
    @field:Size(max = FISCAL_YEAR_CODE_MAX_LENGTH)
    @field:Schema(example = "FY2027")
    val code: String? = null,
    @field:NotBlank
    @field:Size(max = FISCAL_NAME_MAX_LENGTH)
    @field:Schema(example = "Financial year 2027")
    val name: String? = null,
    @field:NotNull
    @field:Valid
    val layout: FiscalYearLayoutRequest? = null,
)

/** Request payload for appending one period to a year that is not fully divided. */
data class AddFiscalPeriodRequest(
    @field:NotBlank
    @field:Size(max = FISCAL_NAME_MAX_LENGTH)
    val name: String? = null,
    @field:NotNull
    val startDate: LocalDate? = null,
    @field:NotNull
    val endDate: LocalDate? = null,
)

/**
 * Request payload of a fiscal-period act that needs a reason. The reason is optional on the wire
 * because the service owns which acts require one, records a missing one as a `DENIED` audit row
 * (#389) and bounds its length.
 */
data class FiscalPeriodReasonRequest(
    val reason: String? = null,
)

/** Request payload of a close or a close request: a reason and the period-end override. */
data class FiscalPeriodCloseActRequest(
    val reason: String? = null,
    @field:Schema(description = "Close before the period's last day. Default false.")
    val closeBeforePeriodEnd: Boolean? = null,
)

/**
 * Refuses a missing field of the layout's kind, or a field the kind does not use, with a 400
 * `validation_failed`. Value ranges are the annotations' and the planner's. The mapping to the
 * planner's layout is the controller's, because a web class may not hold the domain's layout type.
 */
fun FiscalYearLayoutRequest.requireConsistentFields() {
    val kind = requireNotNull(kind)
    val used =
        when (kind) {
            FiscalYearLayoutKind.CALENDAR_MONTHS -> setOf(START_YEAR, START_MONTH)
            FiscalYearLayoutKind.WEEK_PATTERN -> setOf(START_DATE, PATTERN, FIFTY_THIRD_WEEK)
            FiscalYearLayoutKind.EXPLICIT -> setOf(PERIODS)
            FiscalYearLayoutKind.UNDIVIDED -> setOf(START_DATE, END_DATE)
        }
    val present =
        mapOf(
            START_YEAR to startYear,
            START_MONTH to startMonth,
            START_DATE to startDate,
            END_DATE to endDate,
            PATTERN to pattern,
            FIFTY_THIRD_WEEK to fiftyThirdWeek,
            PERIODS to periods,
        ).filterValues { it != null }.keys
    val required = used - FIFTY_THIRD_WEEK
    if ((present - used).isNotEmpty() || (required - present).isNotEmpty()) {
        throw InvalidRequestException(
            "validation_failed",
            "A $kind layout needs ${required.sorted()} and allows no other field of the layout.",
        )
    }
}

private const val MONTHS_IN_A_YEAR = 12L
private const val FISCAL_START_YEAR_MIN = 1900L
private const val FISCAL_START_YEAR_MAX = 2200L
private const val START_YEAR = "start_year"
private const val START_MONTH = "start_month"
private const val START_DATE = "start_date"
private const val END_DATE = "end_date"
private const val PATTERN = "pattern"
private const val FIFTY_THIRD_WEEK = "fifty_third_week"
private const val PERIODS = "periods"

/** Public representation of a fiscal year, its status derived from its periods. */
data class FiscalYearResponse(
    val id: UUID,
    val code: String,
    val name: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val status: FiscalYearStatusResponse,
)

/** The status a fiscal year's periods imply. Derived on every read, never stored. */
data class FiscalYearStatusResponse(
    val periodCount: Int,
    val coveredDays: Long,
    val yearDays: Long,
    val fullyDivided: Boolean,
    val closed: Boolean,
    val locked: Boolean,
    val periodsByStatus: Map<FiscalPeriodStatus, Int>,
)

/** Public representation of a fiscal period as a listing shows it. */
data class FiscalPeriodResponse(
    val id: UUID,
    val fiscalYearId: UUID,
    val number: Int,
    val name: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val status: FiscalPeriodStatus,
    @field:Schema(
        description =
            "Who last closed it, who may neither reopen nor lock it. Null when nobody has, or " +
                "they are not a member of the tenant.",
    )
    val closedBy: ActorRefResponse?,
)

/** What a period's latest close recorded. Totals are decimal strings, never rescaled. */
data class FiscalPeriodCloseEvidenceResponse(
    val periodStart: LocalDate,
    val periodEnd: LocalDate,
    val businessDate: LocalDate,
    val debitTotal: String,
    val creditTotal: String,
    val accountsMoved: Int,
    val periodEndOverridden: Boolean,
    val accountsRevalued: Int,
)

/** Whether a period could close now, and everything that would refuse it. */
data class FiscalPeriodCloseReadinessResponse(
    val ready: Boolean,
    val problems: List<ExpectedRefusalResponse>,
)

/** Public representation of one close request. */
data class FiscalPeriodCloseRequestResponse(
    val id: UUID,
    val fiscalPeriodId: UUID,
    val status: FiscalPeriodCloseRequestStatus,
    val closeBeforePeriodEnd: Boolean,
    val requestReason: String,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    val rowVersion: Long,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
)

/** Projects a fiscal-year summary onto its public representation. */
fun FiscalYearSummary.toResponse() =
    FiscalYearResponse(
        id = id,
        code = code,
        name = name,
        startDate = startDate,
        endDate = endDate,
        status =
            FiscalYearStatusResponse(
                periodCount = status.periodCount,
                coveredDays = status.coveredDays,
                yearDays = status.yearDays,
                fullyDivided = status.fullyDivided,
                closed = status.closed,
                locked = status.locked,
                periodsByStatus = status.byStatus,
            ),
    )

/** Projects a period view onto its public representation. */
fun FiscalPeriodView.toResponse(closedBy: ActorRef? = null) =
    FiscalPeriodResponse(
        id = id,
        fiscalYearId = fiscalYearId,
        number = number,
        name = name,
        startDate = startDate,
        endDate = endDate,
        status = status,
        closedBy = closedBy.toResponse(),
    )

/** Projects the close evidence onto its public representation. */
fun FiscalPeriodCloseEvidence.toResponse() =
    FiscalPeriodCloseEvidenceResponse(
        periodStart = periodStart,
        periodEnd = periodEnd,
        businessDate = businessDate,
        debitTotal = debitTotal.toPlainString(),
        creditTotal = creditTotal.toPlainString(),
        accountsMoved = accountsMoved,
        periodEndOverridden = periodEndOverridden,
        accountsRevalued = accountsRevalued,
    )

/** Projects what would refuse a close onto its public representation. */
fun List<ExpectedRefusal>.toCloseReadiness() =
    FiscalPeriodCloseReadinessResponse(ready = isEmpty(), problems = map { it.toResponse() })

/** Projects a close request onto its public representation. */
fun FiscalPeriodCloseRequestSnapshot.toResponse(people: Map<UUID, ActorRef>? = null) =
    FiscalPeriodCloseRequestResponse(
        id = id,
        fiscalPeriodId = period.fiscalPeriodId,
        status = status,
        closeBeforePeriodEnd = closeBeforePeriodEnd,
        requestReason = requestReason,
        requestedBy = requestedBy,
        requestedAt = requestedAt,
        decidedBy = decidedBy,
        decidedAt = decidedAt,
        decisionReason = decisionReason,
        rowVersion = rowVersion,
        people = people?.namesOf(personIds()),
    )

/** Whom this record names by id. */
internal fun FiscalPeriodCloseRequestSnapshot.personIds() = listOf(requestedBy, decidedBy)

/** What the year-end close would post for one branch scope, as the ledger stands. */
data class YearEndCloseScopeResponse(
    @field:Schema(description = "The branch scope; null is head office, never every branch.")
    val branchId: UUID?,
    val accountsCleared: Int,
    @field:Schema(description = "Profit positive, loss negative, a decimal string.")
    val netEarnings: String,
    @field:Schema(description = "CREDIT for a profit, DEBIT for a loss, null when it breaks even.")
    val retainedEarningsSide: String?,
)

/** The preview of a fiscal year's close: indicative, as the close recomputes under its lock. */
data class YearEndClosePreviewResponse(
    val fiscalYearId: UUID,
    val asOf: LocalDate,
    val functionalCurrencyCode: String,
    val retainedEarningsDesignated: Boolean,
    val scopes: List<YearEndCloseScopeResponse>,
)

/** The wire form of [YearEndClosePreview]. */
fun YearEndClosePreview.toResponse() =
    YearEndClosePreviewResponse(
        fiscalYearId = fiscalYearId,
        asOf = asOf,
        functionalCurrencyCode = functionalCurrencyCode,
        retainedEarningsDesignated = retainedEarningsDesignated,
        scopes =
            plan.scopes.map {
                YearEndCloseScopeResponse(
                    branchId = it.branchId,
                    accountsCleared = it.lines.size,
                    netEarnings = it.netEarnings.toPlainString(),
                    retainedEarningsSide = it.retainedEarningsSide?.name,
                )
            },
    )
