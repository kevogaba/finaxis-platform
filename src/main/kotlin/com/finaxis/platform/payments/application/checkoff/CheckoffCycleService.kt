package com.finaxis.platform.payments.application.checkoff

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.documents.DocumentStore
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.member.application.checkoff.CheckOffPayroll
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentAuditCommands
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.invalid
import com.finaxis.platform.payments.application.profile.FileProfileStore
import com.finaxis.platform.payments.application.profile.ProfileLock
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.domain.CheckoffCycleStatus
import com.finaxis.platform.payments.domain.CheckoffPeriods
import com.finaxis.platform.payments.domain.CheckoffRemittanceStatus
import com.finaxis.platform.payments.domain.CheckoffScheduleRequested
import com.finaxis.platform.payments.domain.FileKind
import com.finaxis.platform.payments.domain.FileProfileStatus
import com.finaxis.platform.payments.domain.PaymentAuditActions
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** What a cycle must satisfy when it is opened and when its schedule is asked for (#575). */
@Component
class CheckoffChecks(
    private val tenants: PaymentTenantLookup,
    private val payroll: CheckOffPayroll,
    private val profiles: FileProfileStore,
    private val remittances: CheckoffRemittanceStore,
) {
    /** The business date, held open until the transaction ends. */
    fun today(organisationId: UUID): LocalDate =
        tenants.lockOpenBusinessDate(organisationId)
            ?: conflict(PaymentErrors.DAY_NOT_OPEN, "The business day is not open.")

    /** The currency the tenant keeps its books in. */
    fun currencyOf(organisationId: UUID): String =
        checkNotNull(tenants.functionalCurrency(organisationId)) { "Unknown organisation." }

    /** Requires an employer of the tenant that is in use. */
    fun requireEmployer(
        organisationId: UUID,
        employerId: UUID,
    ) {
        val employer =
            payroll.employer(organisationId, employerId) ?: throw ResourceNotFoundException()
        if (!employer.active) {
            conflict(PaymentErrors.CHECKOFF_EMPLOYER_INACTIVE, "The employer is not in use.")
        }
    }

    /** Requires that no remittance of the locked [cycle] waits for something. */
    fun requireNothingUndecided(cycle: CheckoffCycle) {
        if (remittances.isUndecided(cycle)) {
            conflict(
                PaymentErrors.REMITTANCE_WAITING,
                "Another remittance of the cycle is not finished.",
            )
        }
    }

    /** Requires an active layout of a file of [kind], and holds it so. */
    fun requireProfile(
        organisationId: UUID,
        profileId: UUID,
        kind: FileKind,
    ) {
        val profile = profiles.find(organisationId, profileId, ProfileLock.SHARE)
        if (profile?.kind != kind || profile.status != FileProfileStatus.ACTIVE) {
            invalid(
                PaymentErrors.PROFILE_NOT_USABLE,
                "No active file profile of the kind $kind has this id.",
            )
        }
    }
}

/**
 * Opens the month of an employer and asks for its deduction schedule (#575, ADR 0067 M15). Neither
 * needs a second person: a schedule moves no money, and the employer's payment is checked against
 * it. The schedule is built afterwards, by [CheckoffScheduleBuilding].
 */
@Service
@Transactional
@Suppress("LongParameterList") // The collaborators of three acts; each is used directly.
class CheckoffCycleService(
    private val guard: PaymentPermissionGuard,
    private val cycles: CheckoffStore,
    private val remittances: CheckoffRemittanceStore,
    private val checks: CheckoffChecks,
    private val documents: DocumentStore,
    private val events: TransitionEventPublisher,
    private val auditService: AuditService,
) {
    /** Opens the cycle of [employerId] for the month that starts on [period]. */
    fun open(
        actor: PaymentActor,
        employerId: UUID,
        period: LocalDate,
    ): CheckoffCycle {
        require(actor)
        checks.requireEmployer(actor.organisationId, employerId)
        if (!CheckoffPeriods.isOpenable(period, checks.today(actor.organisationId))) {
            invalid(
                PaymentErrors.CHECKOFF_PERIOD_INVALID,
                "The period is the first day of the business date's month, or of the next one.",
            )
        }
        val currency = checks.currencyOf(actor.organisationId)
        val cycle =
            try {
                cycles.insert(
                    actor.organisationId,
                    NewCheckoffCycle(employerId, period, currency),
                    actor.actorId,
                )
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = PaymentErrors.CHECKOFF_CYCLE_EXISTS,
                    safeDetail = "The employer has a check-off cycle for this month.",
                    cause = ex,
                )
            }
        audit(PaymentAuditActions.CHECKOFF_OPEN, actor, cycle)
        return cycle
    }

    /**
     * Asks for the schedule of the cycle in the layout [fileProfileId]. One that was built is
     * replaced, and its file destroyed, until the employer has answered it.
     */
    fun requestSchedule(
        actor: PaymentActor,
        cycleId: UUID,
        fileProfileId: UUID,
    ): CheckoffCycle {
        require(actor)
        val cycle =
            cycles.find(actor.organisationId, cycleId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        val today = checks.today(actor.organisationId)
        checks.requireProfile(
            actor.organisationId,
            fileProfileId,
            FileKind.CHECKOFF_SCHEDULE,
        )
        if (cycle.status !in REPLACEABLE) {
            conflict(PaymentErrors.CHECKOFF_STATE, "The cycle is not OPEN or SCHEDULED.")
        }
        if (cycle.period.isBefore(CheckoffPeriods.of(today))) {
            conflict(PaymentErrors.CHECKOFF_PERIOD_OVER, "The month of the cycle is over.")
        }
        checks.requireNothingUndecided(cycle)
        cycle.schedule?.let {
            documents.requestPurge(actor.organisationId, it.storedObjectId, actor.actorId)
        }
        val asOf = CheckoffPeriods.asOf(cycle.period, today)
        val building = cycles.markBuilding(cycle, fileProfileId, asOf, actor.actorId)
        events.publish(
            CheckoffScheduleRequested(
                building.organisationId,
                building.id,
                checkNotNull(building.request).run,
            ),
        )
        audit(PaymentAuditActions.CHECKOFF_REQUEST_SCHEDULE, actor, building)
        return building
    }

    /**
     * Closes the cycle for good once its month is over: it takes no remittance any more, and the
     * files it was made from and into are destroyed. What stayed unpaid is asked for again as
     * overdue on the next schedule.
     */
    fun close(
        actor: PaymentActor,
        cycleId: UUID,
    ): CheckoffCycle {
        require(actor)
        val cycle =
            cycles.find(actor.organisationId, cycleId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        if (cycle.status in UNFINISHED) {
            conflict(PaymentErrors.CHECKOFF_STATE, "The cycle is ${cycle.status}.")
        }
        checks.requireNothingUndecided(cycle)
        val today = checks.today(actor.organisationId)
        if (today.isBefore(CheckoffPeriods.lastDayOf(cycle.period))) {
            conflict(PaymentErrors.CHECKOFF_PERIOD_OPEN, "The month of the cycle is not over.")
        }
        val files =
            listOfNotNull(cycle.schedule?.storedObjectId) +
                remittances
                    .of(cycle)
                    .filter { it.status == CheckoffRemittanceStatus.CREDITED }
                    .map { it.storedObjectId }
        files.forEach { documents.requestPurge(actor.organisationId, it, actor.actorId) }
        val closed = cycles.mark(cycle, CheckoffCycleStatus.CLOSED, actor.actorId)
        audit(PaymentAuditActions.CHECKOFF_CLOSE, actor, closed)
        return closed
    }

    private fun require(actor: PaymentActor) {
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            PaymentPermissions.CHECKOFF_PREPARE,
        )
    }

    private fun audit(
        action: String,
        actor: PaymentActor,
        cycle: CheckoffCycle,
    ) = auditService.record(PaymentAuditCommands.checkoff(action, actor.actorId, cycle))

    private companion object {
        val REPLACEABLE = setOf(CheckoffCycleStatus.OPEN, CheckoffCycleStatus.SCHEDULED)
        val UNFINISHED = setOf(CheckoffCycleStatus.BUILDING, CheckoffCycleStatus.CLOSED)
    }
}
