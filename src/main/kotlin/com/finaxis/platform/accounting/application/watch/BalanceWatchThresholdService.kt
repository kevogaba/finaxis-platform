package com.finaxis.platform.accounting.application.watch

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.rates.recordSuccess
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.BalanceWatchThresholdStatus
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/**
 * The approved balance-watch thresholds (#449, `V56`): the largest absolute functional balance a
 * tenant accepts on a `SUSPENSE` or `CLEARING` account before the proof sweep counts it. A tenant
 * with no approved threshold for a kind is not watching that kind.
 *
 * The rate lifecycle of `V53` (a person proposes, a second approves or rejects, only the proposer
 * withdraws), and approving a threshold for a kind that already has one **supersedes** it in the
 * same transaction, so the watch never lapses between the two. The threshold is policy and never
 * input: it is not an application property, because a number that silences an alert must be as
 * controlled as the alert (ADR 0046's argument for the reconciliation tolerance, which a property
 * serves only for as long as no tenant needs its own).
 *
 * `balance_watch_threshold.propose` authorises propose and withdraw, `.approve` approve and
 * reject, and both need `gl_account.view`; reads need `gl_account.view`. Audit rows name the row
 * and its state, never the amount, which stays on the row.
 */
@Service
@Suppress("LongParameterList")
class BalanceWatchThresholdService(
    private val thresholds: BalanceWatchThresholdStore,
    private val permissions: AccountingPermissionGuard,
    private val controls: AccountingControls,
    private val auditService: AuditService,
    private val pagination: PaginationProperties,
    private val snapshots: SnapshotIsolationGuard,
) {
    /**
     * Proposes the threshold of [ProposeBalanceWatchThresholdCommand.watchKind]: an amount of at
     * least zero in the functional currency, at most six decimals.
     */
    @Transactional
    fun propose(command: ProposeBalanceWatchThresholdCommand): BalanceWatchThresholdSnapshot {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.BALANCE_WATCH_THRESHOLD_PROPOSE,
        )
        val attempt =
            attempt(
                command.actorId,
                command.organisationId,
                AccountingAuditActions.BALANCE_WATCH_THRESHOLD_PROPOSE,
                null,
            )
        controls.requireAccountableActor(attempt)
        if (!isAdmissible(command.thresholdAmount)) {
            throw BalanceWatchRefusals.invalid()
        }
        val proposed =
            try {
                thresholds.insert(
                    NewBalanceWatchThreshold(
                        organisationId = command.organisationId,
                        watchKind = command.watchKind,
                        thresholdAmount = command.thresholdAmount,
                        proposedBy = command.actorId,
                    ),
                )
            } catch (ex: DuplicateKeyException) {
                throw BalanceWatchRefusals.pending(ex)
            }
        auditService.recordSuccess(
            attempt.copy(resourceId = proposed.id),
            AuditSeverity.MEDIUM,
            facts(proposed),
        )
        return proposed
    }

    /**
     * Approves a pending threshold. A second person's act: the proposer is refused. The approved
     * threshold of the kind is superseded in the same transaction.
     */
    @Transactional
    fun approve(command: BalanceWatchThresholdDecisionCommand): BalanceWatchThresholdSnapshot {
        controls.reconcile(command.actorId, command.organisationId)
        requireApprovePermission(command)
        val attempt = attempt(command, AccountingAuditActions.BALANCE_WATCH_THRESHOLD_APPROVE)
        controls.requireAccountableActor(attempt)
        val pending = lockPending(command)
        controls.requireNotMaker(attempt, listOf(pending.proposedBy)) {
            BalanceWatchRefusals.selfApproval()
        }
        thresholds.lockApproved(command.organisationId, pending.watchKind)?.let { earlier ->
            check(thresholds.supersede(earlier, command.actorId)) {
                "A locked approved balance watch threshold changed under its lock."
            }
        }
        val approved = decide(pending, BalanceWatchThresholdStatus.APPROVED, command, null)
        auditService.recordSuccess(
            attempt,
            AuditSeverity.MEDIUM,
            facts(approved) + proposer(approved),
        )
        return approved
    }

    /**
     * Rejects a pending threshold. A second person's act: the proposer is refused. The reason is
     * required and kept on the row, never in the audit row.
     */
    @Transactional
    fun reject(command: BalanceWatchThresholdDecisionCommand): BalanceWatchThresholdSnapshot {
        controls.reconcile(command.actorId, command.organisationId)
        requireApprovePermission(command)
        val attempt = attempt(command, AccountingAuditActions.BALANCE_WATCH_THRESHOLD_REJECT)
        controls.requireAccountableActor(attempt)
        controls.requireReason(
            attempt,
            command.reason,
            failure = { BalanceWatchRefusals.reasonRequired() },
            tooLong = {
                AccountingControls.reasonTooLong(
                    PostingErrorCodes.BALANCE_WATCH_THRESHOLD_REASON_TOO_LONG,
                )
            },
        )
        val pending = lockPending(command)
        controls.requireNotMaker(attempt, listOf(pending.proposedBy)) {
            BalanceWatchRefusals.selfApproval()
        }
        val rejected =
            decide(pending, BalanceWatchThresholdStatus.REJECTED, command, command.reason)
        auditService.recordSuccess(
            attempt,
            AuditSeverity.MEDIUM,
            facts(rejected) + proposer(rejected) +
                AccountingAuditCommands.reasonLength(command.reason),
        )
        return rejected
    }

    /** Withdraws a pending threshold. Only its proposer may. */
    @Transactional
    fun withdraw(command: BalanceWatchThresholdDecisionCommand): BalanceWatchThresholdSnapshot {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.BALANCE_WATCH_THRESHOLD_PROPOSE,
        )
        val attempt = attempt(command, AccountingAuditActions.BALANCE_WATCH_THRESHOLD_WITHDRAW)
        controls.requireAccountableActor(attempt)
        val pending = lockPending(command)
        if (pending.proposedBy != command.actorId) {
            controls.refuse(attempt, BalanceWatchRefusals.notTheProposer())
        }
        val withdrawn = decide(pending, BalanceWatchThresholdStatus.WITHDRAWN, command, null)
        auditService.recordSuccess(attempt, AuditSeverity.MEDIUM, facts(withdrawn))
        return withdrawn
    }

    /**
     * One bounded page of the tenant's thresholds, newest proposal first. Gated by
     * `gl_account.view`. The page and its total are read in one `REPEATABLE READ` snapshot.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun list(query: ListBalanceWatchThresholdsQuery): HistoryPage<BalanceWatchThresholdSnapshot> {
        permissions.requireTenantPermission(
            query.actorId,
            query.organisationId,
            AccountingPermissions.GL_ACCOUNT_VIEW,
        )
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading balance watch thresholds",
        )
        return HistoryPage(
            items =
                thresholds.list(
                    query.organisationId,
                    query.status,
                    query.page.toLong() * size,
                    size,
                ),
            page = query.page,
            pageSize = size,
            totalItems = thresholds.count(query.organisationId, query.status),
        )
    }

    /** One threshold of the tenant, or a 404; gated by `gl_account.view`. */
    @Transactional(readOnly = true)
    @GatedRead
    fun get(
        organisationId: UUID,
        thresholdId: UUID,
        actorId: UUID,
    ): BalanceWatchThresholdSnapshot {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.GL_ACCOUNT_VIEW,
        )
        return thresholds.findById(organisationId, thresholdId)
            ?: throw BalanceWatchRefusals.notFound()
    }

    private fun requireApprovePermission(command: BalanceWatchThresholdDecisionCommand) =
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.BALANCE_WATCH_THRESHOLD_APPROVE,
        )

    private fun lockPending(
        command: BalanceWatchThresholdDecisionCommand,
    ): BalanceWatchThresholdSnapshot {
        val row =
            thresholds.lockForDecision(command.organisationId, command.thresholdId)
                ?: throw BalanceWatchRefusals.notFound()
        if (row.status != BalanceWatchThresholdStatus.PENDING) {
            throw BalanceWatchRefusals.notPending()
        }
        return row
    }

    private fun decide(
        row: BalanceWatchThresholdSnapshot,
        status: BalanceWatchThresholdStatus,
        command: BalanceWatchThresholdDecisionCommand,
        reason: String?,
    ): BalanceWatchThresholdSnapshot =
        thresholds.decide(row, BalanceWatchThresholdDecision(status, command.actorId, reason))
            ?: throw BalanceWatchRefusals.notPending()

    /** Not negative, six decimals at most, and inside `NUMERIC(23, 6)`. */
    private fun isAdmissible(amount: BigDecimal): Boolean =
        amount.signum() >= 0 && amount.stripTrailingZeros().scale() <= MAX_SCALE &&
            amount < LIMIT

    /** The row's state after the event: never the amount itself. */
    private fun facts(row: BalanceWatchThresholdSnapshot): Map<String, Any?> =
        mapOf(AccountingAuditCommands.STATUS to row.status.name)

    private fun proposer(row: BalanceWatchThresholdSnapshot): Map<String, Any?> =
        mapOf(AccountingAuditCommands.REQUESTED_BY to row.proposedBy.toString())

    private fun attempt(
        command: BalanceWatchThresholdDecisionCommand,
        action: String,
    ) = attempt(command.actorId, command.organisationId, action, command.thresholdId)

    private fun attempt(
        actorId: UUID,
        organisationId: UUID,
        action: String,
        thresholdId: UUID?,
    ) = ControlAttempt(
        actorId = actorId,
        organisationId = organisationId,
        action = action,
        resourceType = RESOURCE_TYPE,
        resourceId = thresholdId,
    )

    private companion object {
        const val RESOURCE_TYPE = "BALANCE_WATCH_THRESHOLD"
        const val MAX_SCALE = 6
        val LIMIT: BigDecimal = BigDecimal.TEN.pow(MAX_INTEGER_DIGITS)
    }
}

private const val MAX_INTEGER_DIGITS = 17

/**
 * A proposal by [actorId] that a [watchKind] account may hold up to [thresholdAmount] (functional
 * currency, absolute) before the sweep counts it.
 */
data class ProposeBalanceWatchThresholdCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val watchKind: BalanceWatchKind,
    val thresholdAmount: BigDecimal,
)

/** A decision on one threshold: approve, reject (with [reason]) or withdraw. */
data class BalanceWatchThresholdDecisionCommand(
    val organisationId: UUID,
    val thresholdId: UUID,
    val actorId: UUID,
    val reason: String? = null,
)

/** A request for one page of the tenant's thresholds. [pageSize] null takes the default. */
data class ListBalanceWatchThresholdsQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val status: BalanceWatchThresholdStatus? = null,
    val page: Int = 0,
    val pageSize: Int? = null,
)

/** The refusals the threshold acts share (#449). */
internal object BalanceWatchRefusals {
    fun invalid() =
        InvalidOperationException(
            code = PostingErrorCodes.BALANCE_WATCH_THRESHOLD_INVALID,
            safeDetail =
                "A balance watch threshold is zero or more, with at most six decimals.",
        )

    fun notFound() =
        ResourceNotFoundException(
            code = PostingErrorCodes.BALANCE_WATCH_THRESHOLD_NOT_FOUND,
            safeDetail = "The balance watch threshold does not exist.",
        )

    fun notPending() =
        ConflictException(
            code = PostingErrorCodes.BALANCE_WATCH_THRESHOLD_NOT_PENDING,
            safeDetail = "The balance watch threshold was already decided.",
        )

    fun pending(cause: Throwable? = null) =
        ConflictException(
            code = PostingErrorCodes.BALANCE_WATCH_THRESHOLD_PENDING,
            safeDetail =
                "A threshold for this kind is already pending; approve, reject or withdraw it.",
            cause = cause,
        )

    fun selfApproval() =
        ForbiddenOperationException(
            code = PostingErrorCodes.BALANCE_WATCH_THRESHOLD_SELF_APPROVAL,
            safeDetail = "The person who proposed a threshold cannot approve or reject it.",
        )

    fun notTheProposer() =
        ForbiddenOperationException(
            code = PostingErrorCodes.BALANCE_WATCH_THRESHOLD_NOT_THE_PROPOSER,
            safeDetail = "Only the person who proposed a threshold may withdraw it.",
        )

    fun reasonRequired() =
        InvalidOperationException(
            code = PostingErrorCodes.BALANCE_WATCH_THRESHOLD_REASON_REQUIRED,
            safeDetail = "Rejecting a balance watch threshold requires a reason.",
        )
}
