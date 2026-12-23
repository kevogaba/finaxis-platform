package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingCloseControls
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.yearend.ClosingJournal
import com.finaxis.platform.accounting.application.yearend.YearEndCloseService
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.FiscalPeriodAggregate
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodLifecycle
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.FiscalPeriodTransition
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.transitions.TransitionException
import com.finaxis.platform.common.transitions.TransitionExecution
import com.finaxis.platform.common.transitions.TransitionExecutor
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID
import com.finaxis.platform.accounting.application.observability.FiscalPeriodTransition as MeteredTransition

/**
 * Open, close, reopen and lock, as transitions on the fiscal-period state machine.
 *
 * Every one of them goes through [FiscalPeriodStateChangeGuard], which takes the exclusive row
 * lock and returns the period as read **under** that lock. That is what makes a close wait for
 * in-flight postings rather than race them, and it is the contract issue #35 shipped for exactly
 * this service to use.
 *
 * The order inside each operation is deliberate and is the same every time: check the permission,
 * validate the request's own shape, take the lock, re-read under it, validate every state- or
 * history-dependent control against **that** snapshot, then transition. Validating against
 * anything read before the lock is the race the whole design exists to prevent - and that includes
 * the maker-checker lookup, not only the period's status.
 */
@Service
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class FiscalPeriodLifecycleService(
    private val guard: FiscalPeriodStateChangeGuard,
    private val periods: FiscalPeriodStateStore,
    private val makers: FiscalPeriodMakerResolver,
    private val permissions: AccountingPermissionGuard,
    private val transitions: TransitionExecutor,
    private val closeLockBound: FiscalPeriodCloseLockBound,
    private val auditService: AuditService,
    private val closeReadiness: FiscalPeriodCloseReadinessPolicy,
    private val controls: AccountingControls,
    private val closeRequests: FiscalPeriodCloseRequestStore,
    private val closeControls: AccountingCloseControls,
    private val years: FiscalYearStructureStore,
    private val yearEndClose: YearEndCloseService,
    private val telemetry: AccountingTelemetry = AccountingTelemetry.disabled(),
) {
    /** Opens a provisioned period for posting. */
    @Transactional
    fun open(command: FiscalPeriodStateChangeCommand): FiscalPeriodSnapshot =
        telemetry.timedPeriodTransition(MeteredTransition.OPEN) {
            controls.reconcile(command.actorId, command.key.organisationId)
            permissions.requireTenantPermission(
                command.actorId,
                command.key.organisationId,
                AccountingPermissions.FISCAL_PERIOD_OPEN,
            )
            apply(command, FiscalPeriodTransition.OPEN)
        }

    /**
     * Closes an open period, waiting no longer than the configured bound for the lock.
     *
     * The bound is what ADR 0022 assigns to this issue. A close queues behind every in-flight
     * posting into the period, which is correct; unbounded, a long posting transaction delays it
     * forever and the caller simply hangs.
     *
     * **Whether the books may be closed is [FiscalPeriodCloseReadinessPolicy]'s question, asked
     * under the lock** (#363): the period has ended, the one before it is closed, no manual journal
     * is waiting to post into it, and its journals balance. The totals it proved are recorded on
     * the close's transition-log row. Closing before the period's last day takes an explicit
     * [FiscalPeriodStateChangeCommand.closeBeforePeriodEnd].
     *
     * **Every close takes a reason, and a person** (#364). Closing ends posting for a period, so a
     * close with no stated cause is refused, and the system-actor sentinel (which the ordinary
     * permission check authorises before consulting any grant) may not close one; each refusal is
     * audited `DENIED`. Close has **no second actor**: it is reversible by a reopen, which is the
     * two-actor control (the reopener is never the closer), and the irreversible step after it,
     * [lock], needs its own break-glass code and a second actor.
     *
     * **A tenant may make close a request and an approval** (#379, ADR 0048): while its switch is
     * on, this direct close is refused with `accounting.fiscal_period_close_requires_approval`,
     * and whatever the switch, a period with a pending close request is closed only by deciding
     * that request (`accounting.fiscal_period_close_request_pending`). Both are read under the
     * period's lock, the switch last, so a direct close and an approval never both close a period.
     */
    @Transactional
    fun close(command: FiscalPeriodStateChangeCommand): FiscalPeriodSnapshot =
        telemetry.timedPeriodTransition(MeteredTransition.CLOSE) {
            controls.reconcile(command.actorId, command.key.organisationId)
            permissions.requireTenantPermission(
                command.actorId,
                command.key.organisationId,
                AccountingPermissions.FISCAL_PERIOD_CLOSE,
            )
            val attempt = attempt(command, FiscalPeriodTransition.CLOSE)
            controls.requireAccountableActor(attempt)
            controls.requireReason(attempt, command.reason, ::reasonRequired)
            closeLockBound.run {
                apply(command, FiscalPeriodTransition.CLOSE, ::establishDirectClose)
            }
        }

    /**
     * Approves a pending close request, which closes its period (#379, ADR 0048 decision 5).
     *
     * The approval **is** the close: the same `CLOSE` transition, readiness decided by the same
     * [FiscalPeriodCloseReadinessPolicy] under the same lock, the same proof on the log row. The
     * approver is the transition's actor; the request's reason is the close's, and its
     * `close_before_period_end` the close's override. The log row and the audit row add the
     * request's id and its requester. Authorised by `fiscal_period.close`, as the direct close is;
     * the two halves are told apart by identity, so the requester never approves
     * (`accounting.fiscal_period_close_self_approval`, audited `DENIED`), decided against the
     * requester as read under the request's lock, which is taken under the period's.
     *
     * Approval needs a second person whatever the tenant's switch says: the switch decides whether
     * the direct path exists, not what a request means. A refusal by the readiness policy rolls the
     * approval back and leaves the request pending.
     */
    @Transactional
    fun approveCloseRequest(command: FiscalPeriodCloseDecisionCommand): FiscalPeriodSnapshot =
        telemetry.timedPeriodTransition(MeteredTransition.APPROVE_CLOSE) {
            controls.reconcile(command.actorId, command.organisationId)
            permissions.requireTenantPermission(
                command.actorId,
                command.organisationId,
                AccountingPermissions.FISCAL_PERIOD_CLOSE,
            )
            val key =
                closeRequests.findById(command.organisationId, command.requestId)?.period
                    ?: throw FiscalPeriodCloseRequests.notFound()
            val attempt =
                attempt(
                    FiscalPeriodStateChangeCommand(key, command.actorId),
                    FiscalPeriodTransition.CLOSE,
                )
            controls.requireAccountableActor(attempt)
            closeLockBound.run {
                // The period first, then the request (ADR 0048 decision 7). `apply` takes the
                // period's lock again, which this transaction already holds; the request is read
                // under it.
                guard.beginStateChange(key)
                val request = FiscalPeriodCloseRequests.lockPending(closeRequests, command)
                controls.requireNotMaker(attempt, listOf(request.requestedBy)) {
                    FiscalPeriodCloseRequests.selfApproval()
                }
                apply(
                    FiscalPeriodStateChangeCommand(
                        key = key,
                        actorId = command.actorId,
                        reason = request.requestReason,
                        closeBeforePeriodEnd = request.closeBeforePeriodEnd,
                    ),
                    FiscalPeriodTransition.CLOSE,
                ) { close, locked -> establishApprovedClose(close, locked, request) }
            }
        }

    /**
     * Reopens a closed period.
     *
     * Three controls, and each is required by a different rule. `fiscal_period.reopen` is a
     * `CRITICAL` break-glass code, so it is checked without the system-actor exemption an ordinary
     * permission check allows — a batch job must not reopen books. The reason is mandatory,
     * because a reopen with no stated cause is unauditable after the fact. And the actor must not
     * be the one who closed the period, which is how `INV-10`'s *"a checker whose identity is
     * persisted and who is not the maker"* is satisfied with the four codes `V5` seeded rather
     * than a `fiscal_period.submit` the catalogue does not have.
     */
    @Transactional
    fun reopen(command: FiscalPeriodStateChangeCommand): FiscalPeriodSnapshot =
        telemetry.timedPeriodTransition(MeteredTransition.REOPEN) {
            controls.reconcile(command.actorId, command.key.organisationId)
            val attempt = attempt(command, FiscalPeriodTransition.REOPEN)
            controls.requireBreakGlass(attempt, AccountingPermissions.FISCAL_PERIOD_REOPEN)
            controls.requireReason(attempt, command.reason, ::reasonRequired)
            // Under the lock, not before it. See `requireDifferentActorFromTheClose`.
            apply(
                command,
                FiscalPeriodTransition.REOPEN,
            ) { reopen, locked ->
                requireDifferentActorFromTheClose(reopen, attempt)
                requireYearAllowsReopen(locked)
                Established()
            }
        }

    /**
     * Locks a closed period permanently.
     *
     * Gated on its own code, `fiscal_period.lock` (`V41`, #364), checked through the
     * **break-glass** path rather than the ordinary tenant one, and subject to the different-actor
     * rule, so the stronger act is not the more weakly controlled one. Until `V41` a lock was
     * authorised by `fiscal_period.close`, which the default non-admin `ACCOUNTING_APPROVER` holds:
     * the ordinary checker could freeze a tenant's books for good. `fiscal_period.lock` is in
     * [AccountingPermissions.BREAK_GLASS], so no non-admin default bundle may hold it.
     */
    @Transactional
    fun lock(command: FiscalPeriodStateChangeCommand): FiscalPeriodSnapshot =
        telemetry.timedPeriodTransition(MeteredTransition.LOCK) {
            controls.reconcile(command.actorId, command.key.organisationId)
            // The break-glass check, not requireTenantPermission. The ordinary check authorises
            // the system-actor sentinel before consulting any grant, which is right for a
            // background job advancing a business date and wrong for the one transition nothing
            // reverses: a batch path could otherwise permanently finalise a tenant's books with no
            // principal holding the authority. Reopen is checked this way, and a lock is not the
            // weaker act.
            val attempt = attempt(command, FiscalPeriodTransition.LOCK)
            controls.requireBreakGlass(attempt, AccountingPermissions.FISCAL_PERIOD_LOCK)
            controls.requireReason(attempt, command.reason, ::reasonRequired)
            // The same different-actor control reopen carries, and for a stronger reason. Reopen
            // is reversible; a lock is not - nothing transitions out of LOCKED, so one actor
            // closing and then locking would permanently freeze a tenant's books with no second
            // pair of eyes and no recovery short of hand-written SQL. An earlier revision gated
            // the reversible act three ways and the irreversible one only by permission.
            apply(
                command,
                FiscalPeriodTransition.LOCK,
                checkOnly { requireDifferentActorFromTheClose(it, attempt) },
            )
        }

    /** Reads a period without locking it, permission-gated and tenant-scoped. */
    @Transactional(readOnly = true)
    @GatedRead
    fun get(
        key: FiscalPeriodKey,
        actorId: UUID,
    ): FiscalPeriodSnapshot {
        permissions.requireTenantPermission(
            actorId,
            key.organisationId,
            AccountingPermissions.FISCAL_PERIOD_VIEW,
        )
        // ResourceNotFoundException rather than the ConflictException the posting path raises for
        // the same code: on a read, a period that does not exist is a missing resource, and the
        // sibling chart-of-accounts service already answers 404 for exactly this.
        return periods.findById(key)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.PERIOD_NOT_FOUND,
                safeDetail = "The fiscal period does not exist.",
            )
    }

    /**
     * Takes the lock, validates against the snapshot read under it, and runs the transition.
     *
     * [FiscalPeriodStateChangeGuard.applyStatus] is what writes the new status, and the executor
     * is what writes the transition log — so the aggregate handed to the executor is already at
     * its new state and its `persist` step is a no-op. Doing it the other way round would have the
     * executor write the status through a path that never took the lock.
     */
    private fun apply(
        command: FiscalPeriodStateChangeCommand,
        transition: FiscalPeriodTransition,
        underLock: UnderLock = NO_CHECK,
    ): FiscalPeriodSnapshot {
        val current = guard.beginStateChange(command.key)
        val definition = requireLegal(current, transition)
        val established = underLock(command, current)

        guard.applyStatus(current, definition.to, command.actorId, command.reason)

        val aggregate = FiscalPeriodAggregate(current.key, current.status)
        transitions.execute(
            TransitionExecution(
                aggregate = aggregate,
                graph = FiscalPeriodLifecycle.GRAPH,
                transition = transition,
                actor = TransitionActor(type = ACTOR_TYPE_USER, id = command.actorId.toString()),
                command =
                    TransitionCommand(
                        reason = command.reason,
                        metadata =
                            mapOf(ORGANISATION_ID to command.key.organisationId.toString()) +
                                established.metadata,
                    ),
                persist = { it },
            ),
        )
        recordAudit(command, transition, current.status, definition.to, established.auditFacts)
        return current.copy(status = definition.to)
    }

    /**
     * What a check run under the lock establishes for the transition it guards: metadata for the
     * transition-log row and facts for the audit row. Both empty for a check that only refuses.
     */
    private data class Established(
        val metadata: Map<String, Any?> = emptyMap(),
        val auditFacts: Map<String, Any?> = emptyMap(),
    )

    /** A check run after the lock is held, against the period as read under it. */
    private fun interface UnderLock {
        operator fun invoke(
            command: FiscalPeriodStateChangeCommand,
            locked: FiscalPeriodSnapshot,
        ): Established
    }

    /** Adapts a check that only refuses, as the different-actor control does. */
    private fun checkOnly(check: (FiscalPeriodStateChangeCommand) -> Unit) =
        UnderLock { command, _ ->
            check(command)
            Established()
        }

    /**
     * Runs the close guards against the locked period and returns what they proved.
     *
     * The proof's totals go to the transition-log row, where accounting permissions gate them; the
     * audit row gets only whether the period-end guard was overridden, a flag and not an amount.
     */
    private fun establishReadinessToClose(
        command: FiscalPeriodStateChangeCommand,
        locked: FiscalPeriodSnapshot,
    ): Established {
        val evidence = closeReadiness.requireReady(locked, command.closeBeforePeriodEnd)
        // The final period of a year: its close is the year-end close, so the closing journals are
        // posted here, under the period's lock and in this transaction, before the CLOSE
        // transition (ADR 0059 decision 1). The ids and counts go on the log row; the audit row
        // gets the count only.
        val journals =
            evidence.yearEnd?.let { yearEndClose.post(locked, it, command.actorId) }.orEmpty()
        return Established(
            metadata =
                evidence.toMetadata() +
                    if (evidence.yearEnd == null) {
                        emptyMap()
                    } else {
                        mapOf(YEAR_END_CLOSE to closingProof(journals))
                    },
            auditFacts =
                mapOf(
                    AccountingAuditCommands.PERIOD_END_OVERRIDDEN to evidence.periodEndOverridden,
                ) +
                    if (evidence.yearEnd == null) {
                        emptyMap()
                    } else {
                        mapOf(AccountingAuditCommands.JOURNALS_POSTED to journals.size)
                    },
        )
    }

    /** The closing journals' ids and the accounts each cleared: identifiers and counts only. */
    private fun closingProof(journals: List<ClosingJournal>): Map<String, Any?> =
        mapOf(
            "journals" to
                journals.map {
                    mapOf(
                        "journalEntryId" to it.journalEntryId.toString(),
                        "branchId" to it.branchId?.toString(),
                        "accountsCleared" to it.accountsCleared,
                    )
                },
        )

    /**
     * The direct close's checks under the lock: no pending request, then the tenant's switch, then
     * readiness. The switch is read last because reading it takes the organisation row, and the
     * period's lock must come first (ADR 0048 decision 7).
     */
    private fun establishDirectClose(
        command: FiscalPeriodStateChangeCommand,
        locked: FiscalPeriodSnapshot,
    ): Established {
        if (closeRequests.findPending(command.key) != null) {
            throw FiscalPeriodCloseRequests.pending()
        }
        if (closeControls.periodCloseRequiresSecondActor(command.key.organisationId)) {
            throw ConflictException(
                code = PostingErrorCodes.PERIOD_CLOSE_REQUIRES_APPROVAL,
                safeDetail =
                    "This organisation closes a fiscal period only by approving a close request.",
            )
        }
        return establishReadinessToClose(command, locked)
    }

    /**
     * The approval's checks under the lock: readiness, then the request's decision, written in the
     * same transaction as the close so the two commit or roll back together. The log row and the
     * audit row name the request and its requester.
     */
    private fun establishApprovedClose(
        command: FiscalPeriodStateChangeCommand,
        locked: FiscalPeriodSnapshot,
        request: FiscalPeriodCloseRequestSnapshot,
    ): Established {
        val readiness = establishReadinessToClose(command, locked)
        closeRequests.decide(
            request,
            FiscalPeriodCloseRequestDecision(
                FiscalPeriodCloseRequestStatus.APPROVED,
                command.actorId,
                null,
            ),
        ) ?: throw FiscalPeriodCloseRequests.notPending()
        val facts =
            mapOf(
                AccountingAuditCommands.CLOSE_REQUEST_ID to request.id.toString(),
                AccountingAuditCommands.REQUESTED_BY to request.requestedBy.toString(),
            )
        return Established(
            metadata = readiness.metadata + facts,
            auditFacts = readiness.auditFacts + facts,
        )
    }

    /**
     * Resolves the transition, reporting an illegal one through the published error contract.
     *
     * The graph raises `TransitionNotAllowedException`, which is reusable-infrastructure vocabulary
     * rather than part of accounting's RFC 9457 contract, so a caller would see a framework type
     * with no stable code. `LOCKED` gets its own code because it is not merely an illegal
     * transition — it is the permanent one, and the distinction between a period that may come
     * back and one that may not is the reason the four-value status set exists.
     *
     * [FiscalPeriodStateChangeGuard.applyStatus] refuses `LOCKED` as well. That is not redundant:
     * the guard is the concurrency contract any caller may go through, and it must not depend on
     * every caller having consulted this graph first.
     */
    private fun requireLegal(
        current: FiscalPeriodSnapshot,
        transition: FiscalPeriodTransition,
    ) = if (current.status == FiscalPeriodStatus.LOCKED) {
        throw ConflictException(
            code = PostingErrorCodes.PERIOD_LOCKED,
            safeDetail = "The fiscal period is locked and can no longer change state.",
        )
    } else {
        try {
            FiscalPeriodLifecycle.GRAPH.requireDefinition(current.status, transition)
        } catch (ex: TransitionException) {
            // ConflictException rather than InvalidOperationException: this refusal is about the
            // period's current state, which is precisely what a conflict means here - and it is
            // the only member of the sealed family that carries a cause, so the underlying
            // transition failure is not discarded.
            throw ConflictException(
                code = PostingErrorCodes.PERIOD_TRANSITION_NOT_ALLOWED,
                safeDetail =
                    "A ${current.status} fiscal period cannot undergo ${transition.name}.",
                cause = ex,
            )
        }
    }

    private fun reasonRequired() =
        InvalidOperationException(
            code = PostingErrorCodes.PERIOD_REASON_REQUIRED,
            safeDetail = "This fiscal-period operation requires a reason.",
        )

    private fun attempt(
        command: FiscalPeriodStateChangeCommand,
        transition: FiscalPeriodTransition,
    ) = ControlAttempt(
        actorId = command.actorId,
        organisationId = command.key.organisationId,
        action = AUDIT_ACTIONS.getValue(transition),
        resourceType = RESOURCE_TYPE_FISCAL_PERIOD,
        resourceId = command.key.fiscalPeriodId,
    )

    /**
     * The year's two reopen rules (ADR 0059 decision 7), read under the period's lock: a period of
     * a year whose final period is `CLOSED` or `LOCKED` is not reopened until the final period is
     * (`accounting.fiscal_year_closed`), and a final period is not reopened while a later year has
     * a closed period (`accounting.fiscal_year_followed_by_closed_year`), because the later year's
     * balances and close proof would be wrong until the re-close. A year whose surplus has a posted
     * appropriation keeps its final period closed until the appropriation is reversed (#524).
     * Reopening reverses nothing.
     */
    private fun requireYearAllowsReopen(locked: FiscalPeriodSnapshot) {
        val year = years.positionOf(locked) ?: return
        val refusal =
            when {
                !year.isFinalPeriod && year.finalPeriodClosed -> {
                    PostingErrorCodes.FISCAL_YEAR_CLOSED to
                        "The final period of this fiscal year is closed; reopen it before any " +
                        "other period of the year."
                }

                year.isFinalPeriod && year.appropriated -> {
                    PostingErrorCodes.FISCAL_YEAR_APPROPRIATED to
                        "Reverse the year's surplus appropriation first."
                }

                year.isFinalPeriod && year.laterYearClosedPeriods > 0 -> {
                    PostingErrorCodes.FISCAL_YEAR_FOLLOWED_BY_CLOSED_YEAR to
                        "A later fiscal year has a closed period; reopen the later years first."
                }

                else -> {
                    return
                }
            }
        throw ConflictException(code = refusal.first, safeDetail = refusal.second)
    }

    /**
     * Rejects an actor who is the period's most recent closer.
     *
     * **Must run while the period's exclusive row lock is held**, which is why `apply` invokes it
     * after `beginStateChange` rather than each entry point calling it first. Resolved before the
     * lock, the answer can go stale between check and write: an actor B who passes against closer A
     * can have the period reopened and re-closed by B in the interim, and the original request then
     * completes against a period whose latest closer is B - self-approval through the front door.
     *
     * Holding the lock closes that window, and not only for the period row. Every state change goes
     * through [FiscalPeriodStateChangeGuard], so a transition-log row for this period can only be
     * written by a transaction that first took this same lock. While it is held, the latest `CLOSE`
     * row cannot change, so the maker resolved here is still the maker at write time.
     */
    private fun requireDifferentActorFromTheClose(
        command: FiscalPeriodStateChangeCommand,
        attempt: ControlAttempt,
    ) {
        val closer = makers.lastActorFor(command.key, FiscalPeriodTransition.CLOSE)
        controls.requireNotMaker(attempt, listOf(closer)) {
            ForbiddenOperationException(
                code = PostingErrorCodes.PERIOD_SELF_APPROVAL,
                safeDetail = "The actor who closed a period cannot reopen or lock it.",
            )
        }
    }

    /**
     * Records every transition, in the same transaction as the state change.
     *
     * `record`, not `recordIndependently`, and the difference is the point. An independent audit
     * commits immediately in a `REQUIRES_NEW` transaction, so a reopen whose enclosing transaction
     * later rolled back would leave a permanent `SUCCESS` row claiming the books were reopened
     * while the period was still `CLOSED`. The prior-period posting audit uses the independent
     * form for a genuinely different reason — there the audited fact is *authority was exercised*,
     * and the journal's own outcome is audited elsewhere — but here the audited fact **is** the
     * transition, so the two must stand or fall together.
     *
     * An earlier revision audited only `reopen`, which left `close` and `lock` — the operations
     * that determine what can still be posted and what has been permanently reported — with no
     * `audit_event` row at all.
     *
     * The reason is not copied into the row (#366): it is free text, it is already on the period's
     * `status_reason` and its transition log, which accounting permissions gate, and the audit row
     * is read by every `audit.view` holder and kept for seven years. The row carries its length.
     */
    private fun recordAudit(
        command: FiscalPeriodStateChangeCommand,
        transition: FiscalPeriodTransition,
        from: FiscalPeriodStatus,
        to: FiscalPeriodStatus,
        established: Map<String, Any?>,
    ) {
        auditService.record(
            AccountingAuditCommands.success(
                actorId = command.actorId,
                organisationId = command.key.organisationId,
                action = AUDIT_ACTIONS.getValue(transition),
                resourceType = RESOURCE_TYPE_FISCAL_PERIOD,
                resourceId = command.key.fiscalPeriodId,
                severity = SEVERITIES.getValue(transition),
                facts =
                    AccountingAuditCommands.reasonLength(command.reason) +
                        mapOf(
                            AccountingAuditCommands.FROM to from.name,
                            AccountingAuditCommands.TO to to.name,
                        ) + established,
            ),
        )
    }

    private companion object {
        /** A transition with no check beyond its legality and the lock. */
        val NO_CHECK = UnderLock { _, _ -> Established() }

        const val ACTOR_TYPE_USER = "USER"
        const val RESOURCE_TYPE_FISCAL_PERIOD = "FISCAL_PERIOD"
        const val ORGANISATION_ID = "organisationId"

        /** The `CLOSE` row's metadata key for the closing journals a year-end close posted. */
        const val YEAR_END_CLOSE = "yearEndClose"

        /** The audit action each transition records. */
        val AUDIT_ACTIONS =
            mapOf(
                FiscalPeriodTransition.OPEN to AccountingAuditActions.FISCAL_PERIOD_OPEN,
                FiscalPeriodTransition.CLOSE to AccountingAuditActions.FISCAL_PERIOD_CLOSE,
                FiscalPeriodTransition.REOPEN to AccountingAuditActions.FISCAL_PERIOD_REOPEN,
                FiscalPeriodTransition.LOCK to AccountingAuditActions.FISCAL_PERIOD_LOCK,
            )

        /**
         * Opening a period is `HIGH`; the three that end or reverse a reporting period are
         * `CRITICAL`, matching the severities `V5` seeded for their permissions.
         */
        val SEVERITIES =
            mapOf(
                FiscalPeriodTransition.OPEN to AuditSeverity.HIGH,
                FiscalPeriodTransition.CLOSE to AuditSeverity.CRITICAL,
                FiscalPeriodTransition.REOPEN to AuditSeverity.CRITICAL,
                FiscalPeriodTransition.LOCK to AuditSeverity.CRITICAL,
            )
    }
}

/**
 * A request to move one fiscal period to its next state.
 *
 * [closeBeforePeriodEnd] is read by a close only (#363): it overrides the guard that the business
 * date must have passed the period's last day, and nothing else. Every close needs a [reason]
 * (#364).
 */
data class FiscalPeriodStateChangeCommand(
    val key: FiscalPeriodKey,
    val actorId: UUID,
    val reason: String? = null,
    val closeBeforePeriodEnd: Boolean = false,
)

/**
 * A decision on one fiscal-period close request (#379): an approval, a rejection or a withdrawal.
 * The request names its period, so the command names only the request. [reason] is read by a
 * rejection only, which requires one.
 */
data class FiscalPeriodCloseDecisionCommand(
    val organisationId: UUID,
    val requestId: UUID,
    val actorId: UUID,
    val reason: String? = null,
)
