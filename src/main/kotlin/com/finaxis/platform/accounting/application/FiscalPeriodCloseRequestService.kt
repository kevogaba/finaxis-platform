package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.config.AccountingProperties
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.persistence.TransactionLockBound
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.dao.CannotAcquireLockException
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Asking for a fiscal period's close, and ending that request without closing it (#379, ADR 0048):
 * request, reject, withdraw, and the period's request history. The approval, which **is** the
 * close, is [FiscalPeriodLifecycleService.approveCloseRequest], beside the direct close.
 *
 * Every act is authorised by `fiscal_period.close`, as the close is, and the two halves are told
 * apart by identity: the requester never rejects (`accounting.fiscal_period_close_self_approval`),
 * and only the requester withdraws (`accounting.fiscal_period_close_not_the_requester`), each
 * refusal audited `DENIED`. Every act takes the period's exclusive lock first, then the request's
 * (ADR 0048 decision 7), and reads the requester under them, so a concurrent decision cannot
 * change what the check compared against.
 *
 * A request is a statement of intent: readiness is **not** decided here. The books are proven
 * ready by the approval, under the lock, or not at all.
 */
@Service
@Suppress("LongParameterList")
class FiscalPeriodCloseRequestService(
    private val guard: FiscalPeriodStateChangeGuard,
    private val requests: FiscalPeriodCloseRequestStore,
    private val permissions: AccountingPermissionGuard,
    private val controls: AccountingControls,
    private val auditService: AuditService,
    private val closeLockBound: FiscalPeriodCloseLockBound,
    private val pagination: PaginationProperties,
    private val snapshots: SnapshotIsolationGuard,
) {
    /**
     * Asks for [RequestFiscalPeriodCloseCommand.key]'s close. The period must be `OPEN` and have
     * no pending request; the reason is required, at most [MAX_REASON_LENGTH] characters, and
     * becomes the close's reason when a second person approves.
     */
    @Transactional
    fun request(command: RequestFiscalPeriodCloseCommand): FiscalPeriodCloseRequestSnapshot {
        controls.reconcile(command.actorId, command.key.organisationId)
        requireClosePermission(command.actorId, command.key.organisationId)
        val attempt =
            attempt(
                command.actorId,
                command.key,
                AccountingAuditActions.FISCAL_PERIOD_CLOSE_REQUEST,
            )
        controls.requireAccountableActor(attempt)
        val reason = requireBoundedReason(attempt, command.reason)
        return closeLockBound.run {
            requireOpen(guard.beginStateChange(command.key))
            if (requests.findPending(command.key) != null) {
                throw FiscalPeriodCloseRequests.pending()
            }
            val request =
                requests.insert(
                    NewFiscalPeriodCloseRequest(
                        period = command.key,
                        closeBeforePeriodEnd = command.closeBeforePeriodEnd,
                        requestReason = reason,
                        requestedBy = command.actorId,
                    ),
                )
            audit(
                attempt,
                AuditSeverity.HIGH,
                AccountingAuditCommands.reasonLength(reason) +
                    mapOf(
                        AccountingAuditCommands.CLOSE_REQUEST_ID to request.id.toString(),
                        AccountingAuditCommands.PERIOD_END_OVERRIDDEN to
                            command.closeBeforePeriodEnd,
                    ),
            )
            request
        }
    }

    /**
     * Rejects a pending request, leaving its period `OPEN`. A second person's act: the requester
     * is refused. The rejection's reason is required and kept on the request, never in the audit
     * row.
     */
    @Transactional
    fun reject(command: FiscalPeriodCloseDecisionCommand): FiscalPeriodCloseRequestSnapshot {
        controls.reconcile(command.actorId, command.organisationId)
        requireClosePermission(command.actorId, command.organisationId)
        val key = periodOf(command)
        val attempt =
            attempt(command.actorId, key, AccountingAuditActions.FISCAL_PERIOD_CLOSE_REQUEST_REJECT)
        controls.requireAccountableActor(attempt)
        val reason = requireBoundedReason(attempt, command.reason)
        return closeLockBound.run {
            guard.beginStateChange(key)
            val request = FiscalPeriodCloseRequests.lockPending(requests, command)
            controls.requireNotMaker(attempt, listOf(request.requestedBy)) {
                FiscalPeriodCloseRequests.selfApproval()
            }
            val rejected =
                decide(
                    request,
                    FiscalPeriodCloseRequestStatus.REJECTED,
                    command.actorId,
                    reason,
                )
            audit(
                attempt,
                AuditSeverity.HIGH,
                AccountingAuditCommands.reasonLength(reason) + requestFacts(request),
            )
            rejected
        }
    }

    /** Withdraws a pending request, leaving its period `OPEN`. Only its requester may. */
    @Transactional
    fun withdraw(command: FiscalPeriodCloseDecisionCommand): FiscalPeriodCloseRequestSnapshot {
        controls.reconcile(command.actorId, command.organisationId)
        requireClosePermission(command.actorId, command.organisationId)
        val key = periodOf(command)
        val attempt =
            attempt(
                command.actorId,
                key,
                AccountingAuditActions.FISCAL_PERIOD_CLOSE_REQUEST_WITHDRAW,
            )
        controls.requireAccountableActor(attempt)
        return closeLockBound.run {
            guard.beginStateChange(key)
            val request = FiscalPeriodCloseRequests.lockPending(requests, command)
            if (request.requestedBy != command.actorId) {
                controls.refuse(
                    attempt,
                    ForbiddenOperationException(
                        code = PostingErrorCodes.PERIOD_CLOSE_NOT_THE_REQUESTER,
                        safeDetail = "Only the person who asked for a close may withdraw it.",
                    ),
                )
            }
            val withdrawn =
                decide(request, FiscalPeriodCloseRequestStatus.WITHDRAWN, command.actorId, null)
            audit(
                attempt,
                AuditSeverity.MEDIUM,
                mapOf(AccountingAuditCommands.CLOSE_REQUEST_ID to request.id.toString()),
            )
            withdrawn
        }
    }

    /**
     * One bounded page of the period's close requests, newest first, each with its reasons and
     * people. Gated by `fiscal_period.view`, the view `fiscal_period.close` is paired with: the
     * reasons are accounting text, readable where the period is and never through `audit.view`.
     * The page and its total are read in one `REPEATABLE READ` snapshot.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun list(
        query: ListFiscalPeriodCloseRequestsQuery,
    ): HistoryPage<FiscalPeriodCloseRequestSnapshot> {
        permissions.requireTenantPermission(
            query.actorId,
            query.key.organisationId,
            AccountingPermissions.FISCAL_PERIOD_VIEW,
        )
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading a fiscal period's close requests",
        )
        return HistoryPage(
            items = requests.listForPeriod(query.key, query.page.toLong() * size, size),
            page = query.page,
            pageSize = size,
            totalItems = requests.countForPeriod(query.key),
        )
    }

    /** One close request of the tenant, or a 404; gated by `fiscal_period.view`. */
    @Transactional(readOnly = true)
    @GatedRead
    fun get(
        organisationId: UUID,
        requestId: UUID,
        actorId: UUID,
    ): FiscalPeriodCloseRequestSnapshot {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.FISCAL_PERIOD_VIEW,
        )
        return requests.findById(organisationId, requestId)
            ?: throw FiscalPeriodCloseRequests.notFound()
    }

    private fun requireClosePermission(
        actorId: UUID,
        organisationId: UUID,
    ) = permissions.requireTenantPermission(
        actorId,
        organisationId,
        AccountingPermissions.FISCAL_PERIOD_CLOSE,
    )

    /**
     * The request's period, read without a lock: only to know which period to lock first. The
     * request's period never changes (`V47` grants no `UPDATE` of it), so the request locked after
     * the period is the same request.
     */
    private fun periodOf(command: FiscalPeriodCloseDecisionCommand): FiscalPeriodKey =
        requests.findById(command.organisationId, command.requestId)?.period
            ?: throw FiscalPeriodCloseRequests.notFound()

    /**
     * A required reason: blank is refused and audited `DENIED` through
     * [AccountingControls.requireReason]; over-long is a malformed request, refused unaudited, as
     * the reversal's and the rebuild's are.
     */
    private fun requireBoundedReason(
        attempt: ControlAttempt,
        reason: String?,
    ): String {
        controls.requireReason(attempt, reason) {
            InvalidOperationException(
                code = PostingErrorCodes.PERIOD_REASON_REQUIRED,
                safeDetail = "This fiscal-period operation requires a reason.",
            )
        }
        val text = requireNotNull(reason)
        if (text.codePointCount(0, text.length) > MAX_REASON_LENGTH) {
            throw InvalidOperationException(
                code = PostingErrorCodes.PERIOD_CLOSE_REASON_TOO_LONG,
                safeDetail = "A close request's reason is at most $MAX_REASON_LENGTH characters.",
            )
        }
        return text
    }

    private fun requireOpen(period: FiscalPeriodSnapshot) {
        when (period.status) {
            FiscalPeriodStatus.OPEN -> {
                Unit
            }

            FiscalPeriodStatus.LOCKED -> {
                throw ConflictException(
                    code = PostingErrorCodes.PERIOD_LOCKED,
                    safeDetail = "The fiscal period is locked and can no longer change state.",
                )
            }

            else -> {
                throw ConflictException(
                    code = PostingErrorCodes.PERIOD_TRANSITION_NOT_ALLOWED,
                    safeDetail = "Only an OPEN fiscal period can be asked to close.",
                )
            }
        }
    }

    private fun decide(
        request: FiscalPeriodCloseRequestSnapshot,
        status: FiscalPeriodCloseRequestStatus,
        actorId: UUID,
        reason: String?,
    ): FiscalPeriodCloseRequestSnapshot =
        requests.decide(request, FiscalPeriodCloseRequestDecision(status, actorId, reason))
            ?: throw FiscalPeriodCloseRequests.notPending()

    private fun requestFacts(request: FiscalPeriodCloseRequestSnapshot): Map<String, Any?> =
        mapOf(
            AccountingAuditCommands.CLOSE_REQUEST_ID to request.id.toString(),
            AccountingAuditCommands.REQUESTED_BY to request.requestedBy.toString(),
        )

    private fun attempt(
        actorId: UUID,
        key: FiscalPeriodKey,
        action: String,
    ) = ControlAttempt(
        actorId = actorId,
        organisationId = key.organisationId,
        action = action,
        resourceType = RESOURCE_TYPE_FISCAL_PERIOD,
        resourceId = key.fiscalPeriodId,
    )

    /**
     * The act's success row, in the act's transaction: `record`, not `recordIndependently`, so a
     * rolled-back act leaves no row claiming it happened. The reasons stay on the request (#366).
     */
    private fun audit(
        attempt: ControlAttempt,
        severity: AuditSeverity,
        facts: Map<String, Any?>,
    ) {
        auditService.record(
            AccountingAuditCommands.success(
                actorId = attempt.actorId,
                organisationId = attempt.organisationId,
                action = attempt.action,
                resourceType = attempt.resourceType,
                resourceId = checkNotNull(attempt.resourceId),
                severity = severity,
                facts = facts,
            ),
        )
    }

    private companion object {
        /** `chk_fiscal_period_close_request_reason`'s and `..._decision_reason`'s bound. */
        const val MAX_REASON_LENGTH = 500
        const val RESOURCE_TYPE_FISCAL_PERIOD = "FISCAL_PERIOD"
    }
}

/**
 * The bound on how long a close, an approval or a request act waits for the period's lock
 * (`finaxis.accounting.fiscal-period-close-lock-timeout`), shared so the five acts answer a busy
 * period the same way.
 *
 * A close queues behind every in-flight posting into the period, which is correct; unbounded, a
 * long posting transaction delays it forever and the caller simply hangs (ADR 0022).
 */
@Component
class FiscalPeriodCloseLockBound(
    private val lockTimeout: TransactionLockBound,
    private val properties: AccountingProperties,
) {
    /**
     * Runs [block] in the caller's transaction with the lock bound applied, answering
     * `accounting.fiscal_period_lock_timeout` when it expires.
     */
    fun <T> run(block: () -> T): T {
        lockTimeout.applyToCurrentTransaction(properties.fiscalPeriodCloseLockTimeout)
        return try {
            block()
        } catch (ex: CannotAcquireLockException) {
            // CannotAcquireLockException, not QueryTimeoutException. PostgreSQL raises SQLSTATE
            // 55P03 when `lock_timeout` expires, and Spring's PostgreSQL error codes list 55P03
            // under `cannotAcquireLockCodes` - QueryTimeoutException is a *sibling* under
            // TransientDataAccessException, never a supertype, so an earlier revision's catch was
            // dead code and PERIOD_LOCK_TIMEOUT was a published code nothing could raise.
            throw ConflictException(
                code = PostingErrorCodes.PERIOD_LOCK_TIMEOUT,
                safeDetail = "The fiscal period is busy with in-flight postings; retry shortly.",
                cause = ex,
            )
        }
    }
}

/** The refusals and the locked read the close-request acts share (#379). */
internal object FiscalPeriodCloseRequests {
    /**
     * Takes [command]'s request `FOR UPDATE`, which the caller does under the period's lock, and
     * requires it still `PENDING`.
     */
    fun lockPending(
        store: FiscalPeriodCloseRequestStore,
        command: FiscalPeriodCloseDecisionCommand,
    ): FiscalPeriodCloseRequestSnapshot {
        val request =
            store.lockForDecision(command.organisationId, command.requestId) ?: throw notFound()
        if (request.status != FiscalPeriodCloseRequestStatus.PENDING) {
            throw notPending()
        }
        return request
    }

    fun notFound() =
        ResourceNotFoundException(
            code = PostingErrorCodes.PERIOD_CLOSE_REQUEST_NOT_FOUND,
            safeDetail = "The fiscal-period close request does not exist.",
        )

    fun notPending() =
        ConflictException(
            code = PostingErrorCodes.PERIOD_CLOSE_REQUEST_NOT_PENDING,
            safeDetail = "The close request was already approved, rejected or withdrawn.",
        )

    fun pending() =
        ConflictException(
            code = PostingErrorCodes.PERIOD_CLOSE_REQUEST_PENDING,
            safeDetail =
                "The fiscal period has a pending close request; approve, reject or withdraw it.",
        )

    fun selfApproval() =
        ForbiddenOperationException(
            code = PostingErrorCodes.PERIOD_CLOSE_SELF_APPROVAL,
            safeDetail = "The person who asked for a close cannot approve or reject it.",
        )
}

/**
 * A request to close [key] (#379). [reason] is required and becomes the close's reason;
 * [closeBeforePeriodEnd] asks the approval to override the period-end guard, as a direct close's
 * flag does.
 */
data class RequestFiscalPeriodCloseCommand(
    val key: FiscalPeriodKey,
    val actorId: UUID,
    val reason: String?,
    val closeBeforePeriodEnd: Boolean = false,
)

/** A request for one page of a period's close requests. [pageSize] null takes the default. */
data class ListFiscalPeriodCloseRequestsQuery(
    val key: FiscalPeriodKey,
    val actorId: UUID,
    val page: Int = 0,
    val pageSize: Int? = null,
)
