package com.finaxis.platform.lifecycle.application.dayend

import com.finaxis.platform.accounting.AccountingCloseReadiness
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.dayend.DayEndChecks
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.lifecycle.application.BusinessDateSnapshot
import com.finaxis.platform.lifecycle.application.CobReadinessChecks
import com.finaxis.platform.lifecycle.application.CobReadinessView
import com.finaxis.platform.lifecycle.application.LifecycleErrorCodes
import com.finaxis.platform.lifecycle.application.OrganisationLifecycleProvisioningStore
import com.finaxis.platform.lifecycle.domain.EndOfDayOverrideStatus
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Who ends the day of which tenant, and by which act (the audit action of a refusal). */
data class DayEndStep(
    val organisationId: UUID,
    val actorId: UUID,
    val action: String,
)

/**
 * Whether a business day may end (#582, ADR 0067 M14): the readiness checks of this module, of
 * accounting and of every module that contributes [DayEndChecks].
 */
@Component
class EndOfDayGate(
    private val organisations: OrganisationLifecycleProvisioningStore,
    private val accounting: AccountingCloseReadiness,
    private val contributors: List<DayEndChecks>,
    private val overrides: EndOfDayOverrideStore,
    private val secondPerson: EndOfDaySecondPerson,
    private val record: EndOfDayRecorder,
) {
    /** Every check for the end of [current]'s day, when the next day is [nextDate]. */
    fun readiness(
        organisationId: UUID,
        current: BusinessDateSnapshot,
        nextDate: LocalDate = current.currentBusinessDate.plusDays(1),
    ): CobReadinessView {
        val day = current.currentBusinessDate
        return CobReadinessChecks.evaluate(
            day,
            current.status,
            organisations.lifecycleState(organisationId),
            accounting.snapshot(organisationId),
            accounting.postingPeriodAvailability(organisationId, nextDate),
            accounting.retainedEarningsReadiness(organisationId, day),
            contributors.flatMap { it.of(organisationId, day) },
        )
    }

    /**
     * Refuses [step] while a blocking check fails and no authorised override of the day covers
     * every failure. The caller holds the business-date row's lock, so nothing it reads can change
     * before the day ends. Answers the override it leaned on, or null when nothing failed.
     *
     * An override covers its day again after a reopening, since the date moves only from an open
     * day.
     */
    fun requireMayEnd(
        step: DayEndStep,
        current: BusinessDateSnapshot,
        nextDate: LocalDate,
    ): UUID? {
        val failing = readiness(step.organisationId, current, nextDate).failedCodes
        return if (failing.isEmpty()) null else useOverride(step, current, failing)
    }

    private fun useOverride(
        step: DayEndStep,
        current: BusinessDateSnapshot,
        failing: List<String>,
    ): UUID {
        val covering =
            overrides
                .lockAuthorised(step.organisationId, current.currentBusinessDate)
                .filter { it.covers(failing) }
        if (covering.isEmpty()) blocked(failing)
        val usable =
            if (secondPerson.required(step.organisationId)) {
                covering.firstOrNull { it.decidedBy != step.actorId }
            } else {
                covering.first()
            } ?: operatorAuthorised(step, covering.first())
        if (usable.status == EndOfDayOverrideStatus.APPROVED) {
            overrides.markUsed(usable, step.actorId)
        }
        return usable.id
    }

    private fun blocked(failing: List<String>): Nothing =
        throw ConflictException(
            code = LifecycleErrorCodes.END_OF_DAY_BLOCKED,
            safeDetail =
                "The day may not end yet. These checks fail: ${failing.joinToString(", ")}.",
        )

    private fun operatorAuthorised(
        step: DayEndStep,
        override: EndOfDayOverride,
    ): Nothing {
        val code = LifecycleErrorCodes.END_OF_DAY_OPERATOR_AUTHORISED
        record.refused(step.action, step.actorId, override, code)
        throw ForbiddenOperationException(
            code = code,
            safeDetail = "Whoever authorised the override may not end the day under it.",
        )
    }
}

/** Whether a tenant keeps the second person on an unsettled day's end. */
@Component
class EndOfDaySecondPerson(
    private val switches: MakerCheckerSwitches,
    private val overrideSwitch: EndOfDayOverrideSwitch,
) {
    /** Call inside the act's write transaction (see [MakerCheckerSwitches]). */
    fun required(organisationId: UUID): Boolean =
        switches.requiresSecondPerson(organisationId, overrideSwitch)
}
