package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.FiscalCalendarPlanner
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.FiscalYearLayout
import com.finaxis.platform.accounting.domain.FiscalYearTiling
import com.finaxis.platform.accounting.domain.PlannedPeriod
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Creates fiscal years and the periods that divide them.
 *
 * This is the **only** path that creates a calendar row, and that is what makes two invariants
 * enforceable at all. `ex_accounting_fiscal_period_no_overlap` stops two periods of one tenant
 * covering the same date, but no row-local constraint can say that a period lies inside its year,
 * or that a year's periods leave no gap - both are properties of a set of rows.
 *
 * The design record deferred them here and an earlier revision of this issue shipped only the
 * lifecycle transitions, so nothing created a calendar and nothing enforced either rule. A period
 * outside its year is not a harmless oddity: a year's closure is defined as *"every one of its
 * periods is closed"*, so a stray period makes that question unanswerable, and a posting dated
 * inside the stray period resolves to a year that was reported as closed.
 *
 * ## Two ways to build a year, one way to stay gapless
 *
 * [materialiseYear] plans a whole year from a [FiscalYearLayout] (calendar months, a named week
 * pattern or caller-supplied boundaries) and creates it in one transaction. [createYear] creates a
 * year with no periods, and [addPeriod] tiles it one period at a time. Either way a year is tiled
 * from its first day forward, each period beginning the day after the previous one ends, so a gap
 * is unrepresentable through this service. No live calendar was ever built with the equal-day-block
 * generator this replaced (the platform had no calendar caller), so there is no repair path.
 *
 * ## Bounds and records
 *
 * A year spans 1 to [FiscalCalendarPlanner.MAX_YEAR_DAYS] days (COA-17): a planned year is bounded
 * by the planner, an empty year by [createYear], and an appended period lies inside its year. Each
 * creation writes one `MEDIUM` audit row in its own transaction (#394), through
 * [AccountingAuditCommands] and so without free text: the year's or period's dates, number and
 * count, and its name's length, never the name or the code (both are typed).
 */
@Service
class FiscalCalendarService(
    private val calendar: FiscalCalendarStore,
    private val permissions: AccountingPermissionGuard,
    private val contexts: AccountingContextLookup,
    private val auditService: AuditService,
    private val statutory: StatutoryFiscalYearPolicy,
) {
    /**
     * Creates a fiscal year and all of its periods, planned from the command's layout.
     *
     * The layout derives the year's bounds, so a caller cannot supply a span that disagrees with
     * it. Every period starts `FUTURE`; opening one is a separate, audited transition.
     */
    @Transactional
    fun materialiseYear(command: MaterialiseFiscalYearCommand): MaterialisedFiscalYear {
        requireOpenPermission(command.actorId, command.organisationId)
        requireYearIdentity(command.code, command.name)
        val plan = FiscalCalendarPlanner.plan(command.code, command.layout)
        statutory.requireStatutory(
            command.organisationId,
            plan.startDate,
            plan.endDate,
            command.layout,
        )
        val newYear =
            NewFiscalYear(
                organisationId = command.organisationId,
                code = command.code,
                name = command.name,
                startDate = plan.startDate,
                endDate = plan.endDate,
                actorId = command.actorId,
            )

        return translatingConflicts {
            val yearId = insertYear(newYear)
            val periods =
                plan.periods.map { planned ->
                    calendar.createPeriod(
                        newPeriod(command.organisationId, yearId, planned, command.actorId),
                    )
                }
            MaterialisedFiscalYear(yearId, periods)
        }.also { year ->
            recordYear(
                newYear,
                AccountingAuditActions.FISCAL_YEAR_MATERIALISE,
                year.fiscalYearId,
                mapOf(
                    AccountingAuditCommands.PERIOD_COUNT to plan.periods.size,
                    AccountingAuditCommands.LAYOUT to layoutName(command.layout),
                ),
            )
        }
    }

    /**
     * Creates a fiscal year with no periods, to be tiled with [addPeriod].
     *
     * The year's bounds are the caller's. A year nobody has divided yet is a legitimate state, and
     * it is the only way a year can be built up month by month; a posting dated inside it finds no
     * period and is refused, exactly as for any gap.
     */
    @Transactional
    fun createYear(command: CreateFiscalYearCommand): UUID {
        requireOpenPermission(command.actorId, command.organisationId)
        requireYearIdentity(command.code, command.name)
        FiscalCalendarPlanner.requireYearBounds(command.startDate, command.endDate)
        statutory.requireStatutory(
            command.organisationId,
            command.startDate,
            command.endDate,
            layout = null,
        )
        val newYear =
            NewFiscalYear(
                organisationId = command.organisationId,
                code = command.code,
                name = command.name,
                startDate = command.startDate,
                endDate = command.endDate,
                actorId = command.actorId,
            )
        return translatingConflicts {
            insertYear(newYear)
        }.also { yearId ->
            recordYear(newYear, AccountingAuditActions.FISCAL_YEAR_CREATE, yearId, emptyMap())
        }
    }

    /**
     * Appends one period to a year that is not yet fully divided.
     *
     * The year's row is locked first, so two callers appending at once serialise and the second
     * sees the first's period instead of both claiming the same slot. The period must carry the
     * next number and begin on the day after the year's last period ends (or on the year's first
     * day when it has none), and must end inside the year: that is "contiguous with what exists",
     * and it is what keeps a partially divided year gapless. The first revision tiled whole years
     * only, so every period a caller added overlapped one that was already there.
     */
    @Transactional
    fun addPeriod(command: AddFiscalPeriodCommand): FiscalPeriodSnapshot {
        requireOpenPermission(command.actorId, command.organisationId)
        val year =
            calendar.lockYear(command.organisationId, command.fiscalYearId)
                ?: throw ResourceNotFoundException(
                    code = PostingErrorCodes.PERIOD_NOT_FOUND,
                    safeDetail = "The fiscal year does not exist.",
                )
        val tail = calendar.lastPeriodOf(command.organisationId, year.id)
        val slot =
            FiscalYearTiling.nextSlot(
                yearStart = year.startDate,
                yearEnd = year.endDate,
                lastNumber = tail?.number,
                lastEnd = tail?.endDate,
            )
        val period =
            PlannedPeriod(
                number = slot?.number ?: ((tail?.number ?: 0) + 1),
                name = command.name,
                startDate = command.startDate,
                endDate = command.endDate,
            )
        FiscalYearTiling.requireAppendable(slot, year.endDate, period)
        return translatingConflicts {
            calendar.createPeriod(
                newPeriod(command.organisationId, year.id, period, command.actorId),
            )
        }.also { created ->
            auditService.record(
                AccountingAuditCommands.success(
                    actorId = command.actorId,
                    organisationId = command.organisationId,
                    action = AccountingAuditActions.FISCAL_PERIOD_ADD,
                    resourceType = RESOURCE_TYPE_FISCAL_PERIOD,
                    resourceId = created.key.fiscalPeriodId,
                    severity = AuditSeverity.MEDIUM,
                    facts =
                        mapOf(
                            AccountingAuditCommands.FISCAL_YEAR_ID to year.id.toString(),
                            AccountingAuditCommands.PERIOD_NUMBER to period.number,
                            AccountingAuditCommands.START_DATE to created.startDate.toString(),
                            AccountingAuditCommands.END_DATE to created.endDate.toString(),
                        ) + nameLength(command.name),
                ),
            )
        }
    }

    /**
     * The audit row of [year]'s creation: its dates and its name's length, plus [extra]. The name
     * and the code are typed text, so neither is in the row; the year's `id` reaches both.
     */
    private fun recordYear(
        year: NewFiscalYear,
        action: String,
        yearId: UUID,
        extra: Map<String, Any?>,
    ) {
        auditService.record(
            AccountingAuditCommands.success(
                actorId = year.actorId,
                organisationId = year.organisationId,
                action = action,
                resourceType = RESOURCE_TYPE_FISCAL_YEAR,
                resourceId = yearId,
                severity = AuditSeverity.MEDIUM,
                facts =
                    mapOf(
                        AccountingAuditCommands.START_DATE to year.startDate.toString(),
                        AccountingAuditCommands.END_DATE to year.endDate.toString(),
                    ) + nameLength(year.name) + extra,
            ),
        )
    }

    private fun nameLength(name: String) =
        AccountingAuditCommands.lengthOf(AccountingAuditCommands.NAME_LENGTH, name)

    /** The layout as an enumeration name: the week pattern's own name, or the layout's kind. */
    private fun layoutName(layout: FiscalYearLayout): String =
        when (layout) {
            is FiscalYearLayout.CalendarMonths -> LAYOUT_CALENDAR_MONTHS
            is FiscalYearLayout.WeekPattern -> layout.pattern.name
            is FiscalYearLayout.Explicit -> LAYOUT_EXPLICIT
        }

    private fun insertYear(year: NewFiscalYear): UUID {
        if (calendar.findYearByCode(year.organisationId, year.code) != null) {
            throw ConflictException(
                code = FISCAL_YEAR_CODE_TAKEN,
                safeDetail = "A fiscal year with this code already exists.",
            )
        }
        val overlapping =
            calendar.findYearOverlapping(year.organisationId, year.startDate, year.endDate)
        if (overlapping != null) {
            throw ConflictException(
                code = FISCAL_YEAR_OVERLAPS,
                safeDetail = "The fiscal year overlaps an existing fiscal year.",
            )
        }
        return calendar.createYear(year)
    }

    private fun newPeriod(
        organisationId: UUID,
        fiscalYearId: UUID,
        planned: PlannedPeriod,
        actorId: UUID,
    ) = NewFiscalPeriod(
        organisationId = organisationId,
        fiscalYearId = fiscalYearId,
        number = planned.number,
        name = planned.name,
        startDate = planned.startDate,
        endDate = planned.endDate,
        status = FiscalPeriodStatus.FUTURE,
        actorId = actorId,
    )

    /** Reconciles the command with the request (#364), then requires `fiscal_period.open`. */
    private fun requireOpenPermission(
        actorId: UUID,
        organisationId: UUID,
    ) {
        contexts.reconcile(actorId, organisationId)
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.FISCAL_PERIOD_OPEN,
        )
    }

    private fun requireYearIdentity(
        code: String,
        name: String,
    ) {
        val codeValid = code.isNotBlank() && code.length <= MAX_YEAR_CODE_LENGTH
        val nameValid = name.isNotBlank() && name.length <= MAX_YEAR_NAME_LENGTH
        if (!codeValid || !nameValid) {
            throw InvalidOperationException(
                code = FISCAL_YEAR_IDENTITY_INVALID,
                safeDetail =
                    "A fiscal year needs a code of 1 to $MAX_YEAR_CODE_LENGTH characters and a " +
                        "name of 1 to $MAX_YEAR_NAME_LENGTH.",
            )
        }
    }

    /**
     * Turns a constraint the pre-checks could not see (two callers racing) into a named conflict.
     *
     * The pre-checks give the usual refusal a precise message; this is the backstop for the
     * interleaving they cannot cover, so a race is a retryable `409` and not a bare `500`.
     */
    private fun <T> translatingConflicts(block: () -> T): T =
        try {
            block()
        } catch (ex: DataIntegrityViolationException) {
            throw ConflictException(
                code = FISCAL_CALENDAR_CONFLICT,
                safeDetail =
                    "A concurrent change created an overlapping or duplicate calendar row.",
                cause = ex,
            )
        }

    private companion object {
        const val MAX_YEAR_CODE_LENGTH = 32
        const val MAX_YEAR_NAME_LENGTH = 100

        const val FISCAL_YEAR_CODE_TAKEN = "accounting.fiscal_year_code_taken"
        const val FISCAL_YEAR_OVERLAPS = "accounting.fiscal_year_overlaps"
        const val FISCAL_YEAR_IDENTITY_INVALID = "accounting.fiscal_year_identity_invalid"
        const val FISCAL_CALENDAR_CONFLICT = "accounting.fiscal_calendar_conflict"

        const val RESOURCE_TYPE_FISCAL_YEAR = "FISCAL_YEAR"
        const val RESOURCE_TYPE_FISCAL_PERIOD = "FISCAL_PERIOD"
        const val LAYOUT_CALENDAR_MONTHS = "CALENDAR_MONTHS"
        const val LAYOUT_EXPLICIT = "EXPLICIT"
    }
}

/** A newly created fiscal year and the contiguous periods that divide it. */
data class MaterialisedFiscalYear(
    val fiscalYearId: UUID,
    val periods: List<FiscalPeriodSnapshot>,
)

/** Request to create a fiscal year and all its periods, planned from a [layout]. */
data class MaterialiseFiscalYearCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val code: String,
    val name: String,
    val layout: FiscalYearLayout,
)

/** Request to create a fiscal year with no periods, to be divided with `addPeriod`. */
data class CreateFiscalYearCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val code: String,
    val name: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
)

/**
 * Request to append one period to a fiscal year that is not yet fully divided.
 *
 * The period's number is not asked for, because there is only one it can have: the next. The first
 * day is, and must match the day after the year's last period ends, so a caller working from a
 * stale view of the year is refused instead of silently tiling a different slot.
 */
data class AddFiscalPeriodCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val fiscalYearId: UUID,
    val name: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
)

/** A fiscal year as the calendar service reads it. */
data class FiscalYearSnapshot(
    val id: UUID,
    val organisationId: UUID,
    val code: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
)

/** A fiscal year before the database has given it an identity. */
data class NewFiscalYear(
    val organisationId: UUID,
    val code: String,
    val name: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val actorId: UUID,
)

/** A fiscal period before the database has given it an identity. */
data class NewFiscalPeriod(
    val organisationId: UUID,
    val fiscalYearId: UUID,
    val number: Int,
    val name: String,
    val startDate: LocalDate,
    val endDate: LocalDate,
    val status: FiscalPeriodStatus,
    val actorId: UUID,
)

/** The latest period of a year: its number and the day it ends. */
data class FiscalPeriodTail(
    val number: Int,
    val endDate: LocalDate,
)

/**
 * The reads the statutory-year check makes of the years around a new one (#522).
 *
 * A port of its own, as [FiscalPeriodPredecessorStore] is: sequencing reads, not part of writing
 * the calendar. The production adapter is the calendar store's.
 */
interface FiscalYearHistory {
    /** The latest end date of a year of the tenant ending before [date], or null. */
    fun latestYearEndBefore(
        organisationId: UUID,
        date: LocalDate,
    ): LocalDate?

    /** The tenant's first year by start date that starts after [date], or null. */
    fun earliestYearStartingAfter(
        organisationId: UUID,
        date: LocalDate,
    ): FiscalYearSnapshot?
}

/**
 * Write port for the fiscal calendar.
 *
 * Reads of a single period by key stay on `FiscalPeriodStateStore`, which is the one that locks.
 * Listing years and periods for a person is [FiscalCalendarQueries]'s job, not this port's.
 */
interface FiscalCalendarStore {
    /** Creates a fiscal year and returns its generated identifier. */
    fun createYear(year: NewFiscalYear): UUID

    /** Creates a fiscal period and returns it as stored. */
    fun createPeriod(period: NewFiscalPeriod): FiscalPeriodSnapshot

    /** Finds a year within a tenant, or null. */
    fun findYear(
        organisationId: UUID,
        fiscalYearId: UUID,
    ): FiscalYearSnapshot?

    /**
     * Finds a year and takes its exclusive row lock, in one statement; null when it does not exist.
     * What serialises two callers tiling the same year. Requires an active transaction.
     */
    fun lockYear(
        organisationId: UUID,
        fiscalYearId: UUID,
    ): FiscalYearSnapshot?

    /** The tenant's year with this code, or null. */
    fun findYearByCode(
        organisationId: UUID,
        code: String,
    ): FiscalYearSnapshot?

    /** A year of the tenant covering any date of `[startDate, endDate]`, or null. */
    fun findYearOverlapping(
        organisationId: UUID,
        startDate: LocalDate,
        endDate: LocalDate,
    ): FiscalYearSnapshot?

    /** The year's latest period by end date, or null when it has none. */
    fun lastPeriodOf(
        organisationId: UUID,
        fiscalYearId: UUID,
    ): FiscalPeriodTail?

    /** Lists a year's periods in ordinal order. Bounded by the year, so never unbounded. */
    fun periodsOf(
        organisationId: UUID,
        fiscalYearId: UUID,
    ): List<FiscalPeriodSnapshot>
}
