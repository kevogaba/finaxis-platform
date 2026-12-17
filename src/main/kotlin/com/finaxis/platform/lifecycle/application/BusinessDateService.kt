package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.accounting.AccountingCloseReadiness
import com.finaxis.platform.accounting.PostingPeriodAvailability
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.persistence.TransactionLockBound
import com.finaxis.platform.common.transitions.ExternalizedTransitionEvent
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionEventPublisher
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.dao.CannotAcquireLockException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * Manages the controlled organisation business date and its close-of-business status foundation.
 * Mutations require an active organisation, tenant-scoped permission, history, audit, and
 * externalized lifecycle-event records.
 *
 * **Every mutation of the row can now wait, and every mutation is therefore bounded.** Issue #125
 * gave the posting path a shared lock on `business_date`, so an advance, a `startCob`, a COB
 * completion and a reopen each queue behind the *current-dated* postings in flight for the tenant.
 * That is the point of the lock - a close-of-business that sails past postings already running is
 * the defect it closes - but an unbounded wait turns a fast status flip into a request that may
 * never return, and, because PostgreSQL queues incoming requests behind pending ones, stalls the
 * tenant's whole posting path while it waits. [BusinessDateProperties] sizes the bound; an expiry
 * surfaces as [LifecycleErrorCodes.BUSINESS_DATE_LOCK_TIMEOUT], which is retryable.
 *
 * Two things never make an operator wait here. `initialize` inserts a row that does not exist yet,
 * so it has nothing to wait on; and a **backdated** correction takes no lock on this row at all,
 * deliberately, because close-of-business must not deadlock corrections.
 */
@Service
// One cohesive business-date use-case service: every mutation shares the bounded lock wait, the
// state checks and the one recording path, and the scheduled advance (#277) must reuse them rather
// than copy them into a second service.
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("TooManyFunctions", "LongParameterList")
class BusinessDateService(
    private val lifecycleStore: OrganisationLifecycleProvisioningStore,
    private val businessDateStore: BusinessDateStore,
    private val historyStore: BusinessDateHistoryStore,
    private val permissionGuard: PermissionGuard,
    private val auditService: AuditService,
    private val eventPublisher: TransitionEventPublisher,
    private val dailyBalanceBuilds: DailyBalanceBuildScheduler,
    private val closeReadiness: AccountingCloseReadiness,
    private val settingsStore: OrganisationSettingsStore,
    private val lockTimeout: TransactionLockBound,
    private val properties: BusinessDateProperties,
    private val clock: Clock,
) {
    /** Initializes the singleton organisation business date in its OPEN state. */
    @Transactional
    fun initialize(command: InitializeBusinessDateCommand): BusinessDateView {
        requireActive(command.organisationId)
        requirePermission(command.actorId, command.organisationId, BUSINESS_DATE_ADVANCE_PERMISSION)
        if (!businessDateStore.initialize(
                command.organisationId,
                command.initialBusinessDate,
                command.actorId,
            )
        ) {
            throw ConflictException()
        }
        record(
            BusinessDateTransition(
                organisationId = command.organisationId,
                actorId = command.actorId,
                eventType = "INITIALIZED",
                target = BUSINESS_DATE_INITIALIZED_TARGET,
                transition = "INITIALIZE",
                fromStatus = null,
                toStatus = OPEN,
                fromBusinessDate = null,
                toBusinessDate = command.initialBusinessDate,
                action = "business_date.initialize",
                reason = command.reason,
                externalEventType = "BusinessDateInitialized",
            ),
        )
        return BusinessDateView(command.organisationId, command.initialBusinessDate, OPEN)
    }

    /** Advances an active, open organisation business date by one optimistic-locked step. */
    @Transactional
    fun advance(command: AdvanceBusinessDateCommand): BusinessDateAdvanceResult =
        withBoundedLockWait { advanceBounded(command) }

    private fun advanceBounded(command: AdvanceBusinessDateCommand): BusinessDateAdvanceResult {
        requireActive(command.organisationId)
        requirePermission(command.actorId, command.organisationId, BUSINESS_DATE_ADVANCE_PERMISSION)
        val current = requireCurrent(command.organisationId)
        conflictUnless(current.status == OPEN)
        invalidOperationUnless(command.newBusinessDate.isAfter(current.currentBusinessDate))
        conflictUnless(applyAdvance(command, current, USER_ACTOR))
        warnWhileNoOpenPeriod(command.organisationId, command.newBusinessDate)
        return BusinessDateAdvanceResult(
            command.organisationId,
            current.currentBusinessDate,
            command.newBusinessDate,
        )
    }

    /**
     * Advances [organisationId]'s business date by one day, from [from], for the scheduled advance
     * (#277, ADR 0041): the one caller is `BusinessDateAutoAdvance`, which an architecture rule
     * holds to that.
     *
     * **No actor permission is asked.** The authority is the tenant's own audited opt-in
     * (`business_date_auto_advance_enabled`, which only a holder of `business_date.advance` can
     * switch on), so the advance is recorded as the system actor, with actor type `SYSTEM` in the
     * audit row and the outbox event. That opt-in is read again in each day's transaction, under
     * the lock every writer of the setting takes, so an opt-out committed during a run stops the
     * next day. Every state rule of a manual [advance] still holds, and a date that fails one is
     * skipped, not refused: the organisation is `ACTIVE`, the date is
     * `OPEN`, it is still [from] (a manual advance or a concurrent run has not moved it), and no
     * BLOCKING close-of-business readiness check fails (ADR 0038's checks, which a manual advance
     * does not consult). A lost race on the row version is skipped the same way. The lock wait is
     * bounded as for a manual advance, and its expiry is the retryable `409` the caller skips.
     */
    @Transactional
    fun advanceAsSystem(
        organisationId: UUID,
        from: LocalDate,
        reason: String,
    ): ScheduledAdvanceOutcome =
        withBoundedLockWait {
            val current = businessDateStore.current(organisationId)
            val skipped = scheduledAdvanceSkip(organisationId, current, from)
            when {
                skipped != null -> {
                    skipped
                }

                applyAdvance(
                    AdvanceBusinessDateCommand(
                        organisationId,
                        from.plusDays(1),
                        SystemActor.ID,
                        reason,
                    ),
                    checkNotNull(current),
                    SYSTEM_ACTOR,
                ) -> {
                    ScheduledAdvanceOutcome.ADVANCED
                }

                else -> {
                    ScheduledAdvanceOutcome.MOVED
                }
            }
        }

    /**
     * What [advanceAsSystem] would decide for the day after [from], **writing nothing**: the
     * scheduled advance's `DRY_RUN` (#394), held to the same one caller by the same rule.
     *
     * It asks exactly the questions the real advance asks, in the same order and through the same
     * code: the opt-in (under its lock, as the real run reads it), the organisation's state, the
     * date's status, then the posting-period availability of the next day
     * (`AccountingCloseReadiness.postingPeriodAvailability`, the `NO_CALENDAR` exemption for a
     * tenant with no calendar and no approved chart included) and the BLOCKING readiness checks. It
     * returns [ScheduledAdvanceOutcome.ADVANCED] where the real run would advance. A dry run
     * walks several days without moving the stored date, so a [from] later than the stored date is
     * judged as if the days before it had been advanced; every other difference from the stored
     * row is the real run's `MOVED`.
     */
    @Transactional
    fun previewAdvanceAsSystem(
        organisationId: UUID,
        from: LocalDate,
    ): ScheduledAdvanceOutcome =
        withBoundedLockWait {
            val stored = businessDateStore.current(organisationId)
            val current =
                if (stored != null && stored.currentBusinessDate.isBefore(from)) {
                    stored.copy(currentBusinessDate = from)
                } else {
                    stored
                }
            scheduledAdvanceSkip(organisationId, current, from) ?: ScheduledAdvanceOutcome.ADVANCED
        }

    /** Why the scheduled advance leaves this date alone, or null when it may advance it. */
    private fun scheduledAdvanceSkip(
        organisationId: UUID,
        current: BusinessDateSnapshot?,
        from: LocalDate,
    ): ScheduledAdvanceOutcome? {
        val organisationState = lifecycleStore.lifecycleState(organisationId)
        return when {
            !stillOptedIn(organisationId) -> {
                ScheduledAdvanceOutcome.NOT_OPTED_IN
            }

            organisationState != OrganisationLifecycleState.ACTIVE -> {
                ScheduledAdvanceOutcome.NOT_ACTIVE
            }

            current == null || current.status != OPEN -> {
                ScheduledAdvanceOutcome.NOT_OPEN
            }

            current.currentBusinessDate != from -> {
                ScheduledAdvanceOutcome.MOVED
            }

            else -> {
                periodOrReadinessSkip(organisationId, current, organisationState)
            }
        }
    }

    /**
     * Whether the day the advance would arrive at can be posted on, and then whether a BLOCKING
     * readiness check fails. The period comes first and has its own outcomes (#363, COA-14): an
     * unattended advance onto a day with no open period is a tenant-wide posting outage that
     * nobody is present to see, and the outcome says which of the three it is so an alert can. A
     * tenant with **no fiscal calendar and no approved GL account** is not held back: it has not
     * adopted accounting, so there is no period to protect, and it falls through to the readiness
     * checks as it did before. One with an approved chart but no calendar is `MISSING` (#437).
     */
    private fun periodOrReadinessSkip(
        organisationId: UUID,
        current: BusinessDateSnapshot,
        organisationState: OrganisationLifecycleState?,
    ): ScheduledAdvanceOutcome? {
        val availability =
            closeReadiness.postingPeriodAvailability(
                organisationId,
                current.currentBusinessDate.plusDays(1),
            )
        return when {
            availability == PostingPeriodAvailability.MISSING -> {
                ScheduledAdvanceOutcome.NEXT_PERIOD_MISSING
            }

            availability == PostingPeriodAvailability.NOT_YET_OPEN -> {
                ScheduledAdvanceOutcome.NEXT_PERIOD_NOT_YET_OPEN
            }

            availability == PostingPeriodAvailability.CLOSED -> {
                ScheduledAdvanceOutcome.NEXT_PERIOD_CLOSED
            }

            !CobReadinessChecks
                .evaluate(
                    current.currentBusinessDate,
                    current.status,
                    organisationState,
                    closeReadiness.snapshot(organisationId),
                    availability,
                ).ready -> {
                ScheduledAdvanceOutcome.NOT_READY
            }

            else -> {
                null
            }
        }
    }

    /**
     * Whether the tenant still stores `business_date_auto_advance_enabled = true`, read under the
     * per-key lock every writer of that setting takes, which this transaction then holds: an
     * opt-out committed before this read stops the advance, and one made after it waits for this
     * day's advance to commit (ADR 0041).
     */
    private fun stillOptedIn(organisationId: UUID): Boolean =
        settingsStore
            .lockedCurrentSetting(
                organisationId,
                TenantSettingCatalog.BUSINESS_DATE_AUTO_ADVANCE_KEY,
            )?.value == AUTO_ADVANCE_ENABLED

    /**
     * Writes an advance the caller has already checked: the row (refused when its version moved),
     * its history, audit row and outbox event, and the daily-balance build for the date left.
     * Returns false, having written nothing, when the version check refused it.
     */
    private fun applyAdvance(
        command: AdvanceBusinessDateCommand,
        current: BusinessDateSnapshot,
        actorType: String,
    ): Boolean {
        val advanced =
            businessDateStore.advance(
                command.organisationId,
                command.newBusinessDate,
                current.rowVersion,
                command.actorId,
            )
        if (!advanced) {
            return false
        }
        record(
            BusinessDateTransition(
                organisationId = command.organisationId,
                actorId = command.actorId,
                eventType = "ADVANCED",
                target = BUSINESS_DATE_ADVANCED_TARGET,
                transition = "ADVANCE",
                fromStatus = current.status,
                toStatus = current.status,
                fromBusinessDate = current.currentBusinessDate,
                toBusinessDate = command.newBusinessDate,
                action = "business_date.advance",
                reason = command.reason,
                externalEventType = "BusinessDateAdvanced",
                eventFromState = current.currentBusinessDate.toString(),
                eventToState = command.newBusinessDate.toString(),
                actorType = actorType,
            ),
        )
        scheduleDailyBalanceBuild(command.organisationId, current.currentBusinessDate)
        return true
    }

    /**
     * A person's advance is never refused for want of an open period (ADR 0038: a person can choose
     * to advance past a readiness finding), but it is not silent either (#363, COA-14): a date with
     * no open period means every current-dated posting is refused from now on, so the advance logs
     * a `WARN` naming the organisation, the date and what accounting said, for an alert to read.
     * The readiness check `next_business_date_period_open` is what an operator reads beforehand. A
     * tenant that has not adopted accounting (no calendar and no approved GL account) is not
     * warned; one with an approved chart but no calendar is (#437).
     */
    private fun warnWhileNoOpenPeriod(
        organisationId: UUID,
        newBusinessDate: LocalDate,
    ) {
        val availability = closeReadiness.postingPeriodAvailability(organisationId, newBusinessDate)
        if (availability != PostingPeriodAvailability.OPEN &&
            availability != PostingPeriodAvailability.NO_CALENDAR
        ) {
            log.warn(
                "Business date of organisation {} advanced to {}, but no fiscal period is open " +
                    "for it ({}); current-dated postings will be refused",
                organisationId,
                newBusinessDate,
                availability,
            )
        }
    }

    /** Moves an open business date into CLOSING and captures its COB date. */
    @Transactional
    fun startCob(command: StartCobCommand): BusinessDateView =
        withBoundedLockWait { startCobBounded(command) }

    private fun startCobBounded(command: StartCobCommand): BusinessDateView {
        requireActive(command.organisationId)
        requirePermission(command.actorId, command.organisationId, COB_START_PERMISSION)
        val current = requireCurrent(command.organisationId)
        if (current.status != OPEN) {
            throw ConflictException()
        }
        val started =
            businessDateStore.startCob(
                command.organisationId,
                current.currentBusinessDate,
                current.rowVersion,
                command.actorId,
            )
        if (!started) {
            throw ConflictException()
        }
        record(
            BusinessDateTransition(
                organisationId = command.organisationId,
                actorId = command.actorId,
                eventType = "COB_STARTED",
                target = COB_STARTED_TARGET,
                transition = "START_COB",
                fromStatus = OPEN,
                toStatus = CLOSING,
                fromBusinessDate = current.currentBusinessDate,
                toBusinessDate = current.currentBusinessDate,
                action = "cob.start",
                reason = command.reason,
                externalEventType = "CobStarted",
            ),
        )
        return BusinessDateView(command.organisationId, current.currentBusinessDate, CLOSING)
    }

    /** Moves a CLOSING business date into CLOSED without changing its recorded COB date. */
    @Transactional
    fun completeCob(command: CompleteCobCommand): BusinessDateView =
        withBoundedLockWait { completeCobBounded(command) }

    private fun completeCobBounded(command: CompleteCobCommand): BusinessDateView {
        requireActive(command.organisationId)
        requirePermission(command.actorId, command.organisationId, COB_COMPLETE_PERMISSION)
        val current = requireCurrent(command.organisationId)
        if (current.status != CLOSING) {
            throw ConflictException()
        }
        val completed =
            businessDateStore.changeStatus(
                command.organisationId,
                CLOSED,
                current.rowVersion,
                command.actorId,
            )
        if (!completed) {
            throw ConflictException()
        }
        record(
            BusinessDateTransition(
                organisationId = command.organisationId,
                actorId = command.actorId,
                eventType = "COB_COMPLETED",
                target = COB_COMPLETED_TARGET,
                transition = "COMPLETE_COB",
                fromStatus = CLOSING,
                toStatus = CLOSED,
                fromBusinessDate = current.currentBusinessDate,
                toBusinessDate = current.currentBusinessDate,
                action = "cob.complete",
                reason = command.reason,
                externalEventType = "CobCompleted",
            ),
        )
        return BusinessDateView(command.organisationId, current.currentBusinessDate, CLOSED)
    }

    /** Reopens a CLOSED business date without changing its recorded COB date. */
    @Transactional
    fun reopen(command: ReopenBusinessDateCommand): BusinessDateView =
        withBoundedLockWait { reopenBounded(command) }

    private fun reopenBounded(command: ReopenBusinessDateCommand): BusinessDateView {
        requireActive(command.organisationId)
        requirePermission(command.actorId, command.organisationId, BUSINESS_DATE_REOPEN_PERMISSION)
        val current = requireCurrent(command.organisationId)
        if (current.status != CLOSED) {
            throw ConflictException()
        }
        val reopened =
            businessDateStore.changeStatus(
                command.organisationId,
                OPEN,
                current.rowVersion,
                command.actorId,
            )
        if (!reopened) {
            throw ConflictException()
        }
        record(
            BusinessDateTransition(
                organisationId = command.organisationId,
                actorId = command.actorId,
                eventType = "REOPENED",
                target = BUSINESS_DATE_REOPENED_TARGET,
                transition = "REOPEN",
                fromStatus = CLOSED,
                toStatus = OPEN,
                fromBusinessDate = current.currentBusinessDate,
                toBusinessDate = current.currentBusinessDate,
                action = "business_date.reopen",
                reason = command.reason,
                externalEventType = "BusinessDateReopened",
            ),
        )
        return BusinessDateView(command.organisationId, current.currentBusinessDate, OPEN)
    }

    /** Reads the current business date after verifying tenant-scoped view permission. */
    @Transactional(readOnly = true)
    @GatedRead
    fun get(query: GetBusinessDateQuery): BusinessDateView {
        requirePermission(query.actorId, query.organisationId, BUSINESS_DATE_VIEW_PERMISSION)
        val current = requireCurrent(query.organisationId)
        return BusinessDateView(query.organisationId, current.currentBusinessDate, current.status)
    }

    /** Lists bounded business-date history after verifying tenant-scoped view permission. */
    @Transactional(readOnly = true)
    @GatedRead
    fun listHistory(query: ListBusinessDateHistoryQuery): BusinessDateHistoryPage {
        requireValidPage(query.page, query.size)
        requirePermission(query.actorId, query.organisationId, BUSINESS_DATE_VIEW_PERMISSION)
        return historyStore.list(query.organisationId, query.page, query.size)
    }

    /**
     * Reports whether the tenant is ready to start close-of-business (#168), as advice only.
     *
     * Needs `cob.start` and, centrally, the `business_date.view` it is paired with: whoever may
     * start the close may ask whether to. The answer is a snapshot read without a lock, so a
     * posting or an approval can land after it, and `startCob` and `completeCob` deliberately do
     * not consult it (ADR 0038). The accounting facts come through [AccountingCloseReadiness], so
     * lifecycle reads no accounting table.
     */
    @Transactional(readOnly = true)
    @GatedRead
    fun cobReadiness(query: GetBusinessDateQuery): CobReadinessView {
        requirePermission(query.actorId, query.organisationId, COB_START_PERMISSION)
        val current = requireCurrent(query.organisationId)
        return CobReadinessChecks.evaluate(
            current.currentBusinessDate,
            current.status,
            lifecycleStore.lifecycleState(query.organisationId),
            closeReadiness.snapshot(query.organisationId),
            closeReadiness.postingPeriodAvailability(
                query.organisationId,
                current.currentBusinessDate.plusDays(1),
            ),
            closeReadiness.retainedEarningsReadiness(
                query.organisationId,
                current.currentBusinessDate,
            ),
        )
    }

    /**
     * Bounds this transaction's wait for the `business_date` row, and names the expiry.
     *
     * **Wrapped around the whole mutation, deliberately, because `SET LOCAL` is transaction-scoped
     * and the translation must be too.** An earlier revision wrapped only the store call, which
     * left the bound applying to every statement after it - the history insert, the audit insert,
     * the outbox write - while the `catch` covered none of them, so an expiry there would have
     * escaped as an uncategorised `500` instead of the retryable `409` this same method publishes.
     * A bound you cannot narrow has to be matched by a `catch` you widen.
     *
     * `CannotAcquireLockException`, not `QueryTimeoutException`: PostgreSQL raises `55P03` when
     * `lock_timeout` expires and Spring lists `55P03` under `cannotAcquireLockCodes`, while
     * `QueryTimeoutException` is a *sibling* under `TransientDataAccessException` and never a
     * supertype - the mistake `FiscalPeriodLifecycleService` made once and records in a comment,
     * where it left a published code nothing could raise. `40001` is *not* caught: a serialization
     * failure is a different decision and must keep propagating.
     */
    private fun <T> withBoundedLockWait(block: () -> T): T {
        lockTimeout.applyToCurrentTransaction(properties.businessDateLockTimeout)
        return try {
            block()
        } catch (ex: CannotAcquireLockException) {
            throw ConflictException(
                code = LifecycleErrorCodes.BUSINESS_DATE_LOCK_TIMEOUT,
                safeDetail =
                    "The organisation business date is busy with in-flight postings; " +
                        "retry shortly.",
                cause = ex,
            )
        }
    }

    /**
     * Hands the business date just left behind to accounting's derived balances.
     *
     * **Scheduled here, delivered after this transaction commits.** The adapter registers an
     * after-commit synchronisation rather than enqueueing inline, because JobRunr's storage
     * provider takes its own connection and an inline enqueue would survive a rolled-back advance -
     * scheduling a build for a business date the tenant never left, against which the build's
     * "this set is closed" reasoning does not hold. Running after the commit also keeps the rebuild
     * off the `business_date` row lock every current-dated posting queues behind.
     *
     * **The date left, not the date arrived at.** Once the tenant's business date has moved past a
     * day, no journal can ever again be recorded against it, so the set of journals the build
     * enumerates is closed. That is also why this sits on the advance rather than on
     * [completeCob]: a backdated posting into a still-open prior period is legal while the business
     * date is `CLOSED`, so at close-of-business the set is still filling.
     *
     * Inside a transaction the enqueue therefore cannot fail the advance: it runs after the date
     * has moved, so a failure there reaches the caller once the advance is already committed, and
     * a lost enqueue is picked up by the next build's trailing business-date re-scan
     * (`JobRunrDailyBalanceBuildScheduler`). Only a failure to register the callback would roll
     * the advance back.
     */
    private fun scheduleDailyBalanceBuild(
        organisationId: UUID,
        businessDateLeft: LocalDate,
    ) {
        dailyBalanceBuilds.scheduleBuild(organisationId, businessDateLeft)
    }

    private fun requireActive(organisationId: UUID) {
        if (lifecycleStore.lifecycleState(organisationId) != OrganisationLifecycleState.ACTIVE) {
            throw ConflictException()
        }
    }

    private fun requirePermission(
        actorId: UUID,
        organisationId: UUID,
        permissionCode: String,
    ) {
        permissionGuard.requirePermission(actorId, organisationId, permissionCode)
    }

    private fun requireCurrent(organisationId: UUID): BusinessDateSnapshot =
        businessDateStore.current(organisationId) ?: throw ResourceNotFoundException()

    private fun record(transition: BusinessDateTransition) {
        val occurredAt = clock.instant()
        historyStore.append(
            BusinessDateHistoryEntry(
                transition.organisationId,
                transition.eventType,
                transition.fromStatus,
                transition.toStatus,
                transition.fromBusinessDate,
                transition.toBusinessDate,
                transition.actorId,
                transition.reason,
                occurredAt,
            ),
        )
        auditService.recordSuccess(
            actorId = transition.actorId,
            tenantId = transition.organisationId,
            action = transition.action,
            resourceType = BUSINESS_DATE,
            resourceId = transition.organisationId.toString(),
            actorType = transition.actorType,
            reason = transition.reason,
            before = businessDateState(transition.fromStatus, transition.fromBusinessDate),
            after = businessDateState(transition.toStatus, transition.toBusinessDate),
            metadata = mapOf("eventType" to transition.externalEventType),
        )
        eventPublisher.publish(
            ExternalizedTransitionEvent(
                target = transition.target,
                aggregateType = BUSINESS_DATE,
                aggregateId = transition.organisationId.toString(),
                transition = transition.transition,
                fromState = transition.eventFromState,
                toState = transition.eventToState,
                actor = TransitionActor(transition.actorType, transition.actorId.toString()),
                occurredAt = occurredAt,
                metadata =
                    mapOf(
                        "organisationId" to transition.organisationId.toString(),
                        "eventType" to transition.externalEventType,
                    ),
            ),
        )
    }

    private fun businessDateState(
        status: String?,
        businessDate: LocalDate?,
    ): Map<String, Any?> = mapOf("status" to status, "businessDate" to businessDate?.toString())

    private companion object {
        val log: Logger = LoggerFactory.getLogger(BusinessDateService::class.java)
        const val BUSINESS_DATE = "BUSINESS_DATE"
        const val USER_ACTOR = "USER"
        const val SYSTEM_ACTOR = "SYSTEM"
        const val AUTO_ADVANCE_ENABLED = "true"
        const val OPEN = "OPEN"
        const val CLOSING = "CLOSING"
        const val CLOSED = "CLOSED"
        const val BUSINESS_DATE_ADVANCE_PERMISSION = "business_date.advance"
        const val BUSINESS_DATE_REOPEN_PERMISSION = "business_date.reopen"
        const val BUSINESS_DATE_VIEW_PERMISSION = "business_date.view"
        const val COB_START_PERMISSION = "cob.start"
        const val COB_COMPLETE_PERMISSION = "cob.complete"
        const val BUSINESS_DATE_INITIALIZED_TARGET =
            "finaxis.lifecycle.organisation.business-date-initialized"
        const val BUSINESS_DATE_ADVANCED_TARGET =
            "finaxis.lifecycle.organisation.business-date-advanced"
        const val COB_STARTED_TARGET = "finaxis.lifecycle.organisation.cob-started"
        const val COB_COMPLETED_TARGET = "finaxis.lifecycle.organisation.cob-completed"
        const val BUSINESS_DATE_REOPENED_TARGET =
            "finaxis.lifecycle.organisation.business-date-reopened"
    }
}

private fun conflictUnless(condition: Boolean) {
    if (!condition) throw ConflictException()
}

private fun invalidOperationUnless(condition: Boolean) {
    if (!condition) throw InvalidOperationException()
}

/** Descriptor for one business-date/COB state change, recorded as history, audit, and an event. */
private data class BusinessDateTransition(
    val organisationId: UUID,
    val actorId: UUID,
    val eventType: String,
    val target: String,
    val transition: String,
    val fromStatus: String?,
    val toStatus: String,
    val fromBusinessDate: LocalDate?,
    val toBusinessDate: LocalDate,
    val action: String,
    val reason: String?,
    val externalEventType: String,
    val eventFromState: String = fromStatus ?: "NONE",
    val eventToState: String = toStatus,
    /** `USER` for a person's request, `SYSTEM` for the scheduled advance (#277). */
    val actorType: String = "USER",
)
