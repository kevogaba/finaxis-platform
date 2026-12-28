package com.finaxis.platform.accounting.application.rates

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ExchangeRateToleranceStatus
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The approved tolerance on declared exchange rates (#444, ADR 0054 decisions 3 and 4): the band,
 * in basis points, a declared rate may differ from the reference by, and how old the reference may
 * be. The tenant default (no currency) turns the posting check on while approved; a currency
 * override widens or narrows it for one currency.
 *
 * The rate lifecycle plus retirement: a person proposes, a second approves or rejects, only the
 * proposer withdraws, and an approved band is retired by someone other than the person who approved
 * it. Approving a band for a scope that already has one **replaces** it in the same transaction,
 * so the check never lapses between the two, and the replacement needs the same second person as a
 * retirement: whoever approved the band being replaced cannot approve its successor
 * (`accounting.exchange_rate_tolerance_retirer_is_approver`). Loosening the control is as
 * controlled as tightening it.
 *
 * The tolerance codes are held by the administrator roles only (`V53`). `.propose` authorises
 * propose and withdraw; `.approve` approve, reject and retire; reads need `exchange_rate.view`. A
 * band is policy and never input (ADR 0046): no posting command carries one. Audit rows name the
 * row, its scope and its state, never the band, which stays on the row.
 */
@Service
@Suppress("LongParameterList")
class ExchangeRateToleranceService(
    private val tolerances: ExchangeRateToleranceStore,
    private val tenants: AccountingTenantLookup,
    private val permissions: AccountingPermissionGuard,
    private val controls: AccountingControls,
    private val auditService: AuditService,
    private val pagination: PaginationProperties,
    private val snapshots: SnapshotIsolationGuard,
) {
    /**
     * Proposes a band for [ProposeExchangeRateToleranceCommand.currencyCode]'s scope. The band is
     * 0 to 10000 basis points and the maximum reference age 0 to 31 days; a currency must be a
     * settlement currency other than the functional one.
     */
    @Transactional
    fun propose(command: ProposeExchangeRateToleranceCommand): ExchangeRateToleranceSnapshot {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.EXCHANGE_RATE_TOLERANCE_PROPOSE,
        )
        val attempt =
            attempt(
                command.actorId,
                command.organisationId,
                AccountingAuditActions.EXCHANGE_RATE_TOLERANCE_PROPOSE,
                null,
            )
        controls.requireAccountableActor(attempt)
        if (command.toleranceBps !in 0..MAX_BPS || command.maxRateAgeDays !in 0..MAX_AGE_DAYS) {
            throw ExchangeRateToleranceRefusals.invalid()
        }
        val currency = command.currencyCode?.let { requireForeign(command.organisationId, it) }
        val proposed =
            translatingPending {
                tolerances.insert(
                    NewExchangeRateTolerance(
                        organisationId = command.organisationId,
                        currencyCode = currency,
                        toleranceBps = command.toleranceBps,
                        maxRateAgeDays = command.maxRateAgeDays,
                        proposedBy = command.actorId,
                    ),
                )
            }
        auditService.recordSuccess(
            attempt.copy(resourceId = proposed.id),
            AuditSeverity.HIGH,
            facts(proposed),
        )
        return proposed
    }

    /**
     * Approves a pending band. A second person's act: the proposer is refused. A band already
     * approved for the scope is retired in the same transaction, and its approver is refused too.
     */
    @Transactional
    fun approve(command: ExchangeRateToleranceDecisionCommand): ExchangeRateToleranceSnapshot {
        controls.reconcile(command.actorId, command.organisationId)
        requireApprovePermission(command)
        val attempt = attempt(command, AccountingAuditActions.EXCHANGE_RATE_TOLERANCE_APPROVE)
        controls.requireAccountableActor(attempt)
        val pending = lockPending(command)
        controls.requireNotMaker(attempt, listOf(pending.proposedBy)) {
            ExchangeRateToleranceRefusals.selfApproval()
        }
        tolerances.lockApproved(command.organisationId, pending.currencyCode)?.let { earlier ->
            controls.requireNotMaker(attempt, listOf(earlier.decidedBy)) {
                ExchangeRateToleranceRefusals.retirerIsApprover()
            }
            check(tolerances.retire(earlier, command.actorId, reason = null)) {
                "A locked approved exchange rate tolerance changed under its lock."
            }
        }
        val approved = decide(pending, ExchangeRateToleranceStatus.APPROVED, command.actorId, null)
        auditService.recordSuccess(
            attempt,
            AuditSeverity.HIGH,
            facts(approved) + proposer(approved),
        )
        return approved
    }

    /**
     * Rejects a pending band. A second person's act: the proposer is refused. The reason is
     * required and kept on the row, never in the audit row.
     */
    @Transactional
    fun reject(command: ExchangeRateToleranceDecisionCommand): ExchangeRateToleranceSnapshot {
        controls.reconcile(command.actorId, command.organisationId)
        requireApprovePermission(command)
        val attempt = attempt(command, AccountingAuditActions.EXCHANGE_RATE_TOLERANCE_REJECT)
        controls.requireAccountableActor(attempt)
        requireToleranceReason(
            attempt,
            command.reason,
            "Rejecting an exchange rate tolerance requires a reason.",
        )
        val pending = lockPending(command)
        controls.requireNotMaker(attempt, listOf(pending.proposedBy)) {
            ExchangeRateToleranceRefusals.selfApproval()
        }
        val rejected =
            decide(pending, ExchangeRateToleranceStatus.REJECTED, command.actorId, command.reason)
        auditService.recordSuccess(
            attempt,
            AuditSeverity.HIGH,
            facts(rejected) + proposer(rejected) +
                AccountingAuditCommands.reasonLength(command.reason),
        )
        return rejected
    }

    /** Withdraws a pending band. Only its proposer may. */
    @Transactional
    fun withdraw(command: ExchangeRateToleranceDecisionCommand): ExchangeRateToleranceSnapshot {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.EXCHANGE_RATE_TOLERANCE_PROPOSE,
        )
        val attempt = attempt(command, AccountingAuditActions.EXCHANGE_RATE_TOLERANCE_WITHDRAW)
        controls.requireAccountableActor(attempt)
        val pending = lockPending(command)
        if (pending.proposedBy != command.actorId) {
            controls.refuse(attempt, ExchangeRateToleranceRefusals.notTheProposer())
        }
        val withdrawn =
            decide(pending, ExchangeRateToleranceStatus.WITHDRAWN, command.actorId, null)
        auditService.recordSuccess(attempt, AuditSeverity.MEDIUM, facts(withdrawn))
        return withdrawn
    }

    /**
     * Retires an approved band. Retiring the only default turns the posting check off, so it is a
     * second person's act: whoever approved the band is refused. The reason is required and kept on
     * the row, never in the audit row.
     */
    @Transactional
    fun retire(command: ExchangeRateToleranceDecisionCommand): ExchangeRateToleranceSnapshot {
        controls.reconcile(command.actorId, command.organisationId)
        requireApprovePermission(command)
        val attempt = attempt(command, AccountingAuditActions.EXCHANGE_RATE_TOLERANCE_RETIRE)
        controls.requireAccountableActor(attempt)
        requireToleranceReason(
            attempt,
            command.reason,
            "Retiring an exchange rate tolerance requires a reason.",
        )
        val approved = lockApprovedBand(command)
        controls.requireNotMaker(attempt, listOf(approved.decidedBy)) {
            ExchangeRateToleranceRefusals.retirerIsApprover()
        }
        if (!tolerances.retire(approved, command.actorId, command.reason)) {
            throw ExchangeRateToleranceRefusals.notApproved()
        }
        val retired = reread(command)
        auditService.recordSuccess(
            attempt,
            AuditSeverity.HIGH,
            facts(retired) + proposer(retired) +
                AccountingAuditCommands.reasonLength(command.reason),
        )
        return retired
    }

    private fun requireToleranceReason(
        attempt: ControlAttempt,
        reason: String?,
        missing: String,
    ) = controls.requireReason(
        attempt,
        reason,
        failure = {
            InvalidOperationException(
                code = PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_REASON_REQUIRED,
                safeDetail = missing,
            )
        },
        tooLong = {
            AccountingControls.reasonTooLong(
                PostingErrorCodes.EXCHANGE_RATE_TOLERANCE_REASON_TOO_LONG,
            )
        },
    )

    private fun lockApprovedBand(
        command: ExchangeRateToleranceDecisionCommand,
    ): ExchangeRateToleranceSnapshot {
        val band =
            tolerances.lockForDecision(command.organisationId, command.toleranceId)
                ?: throw ExchangeRateToleranceRefusals.notFound()
        if (band.status != ExchangeRateToleranceStatus.APPROVED) {
            throw ExchangeRateToleranceRefusals.notApproved()
        }
        return band
    }

    private fun reread(command: ExchangeRateToleranceDecisionCommand) =
        tolerances.findById(command.organisationId, command.toleranceId)
            ?: throw ExchangeRateToleranceRefusals.notFound()

    /**
     * One bounded page of the tenant's tolerances, newest proposal first. Gated by
     * `exchange_rate.view`. The page and its total are read in one `REPEATABLE READ` snapshot.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun list(query: ListExchangeRateTolerancesQuery): HistoryPage<ExchangeRateToleranceSnapshot> {
        permissions.requireTenantPermission(
            query.actorId,
            query.organisationId,
            AccountingPermissions.EXCHANGE_RATE_VIEW,
        )
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading exchange rate tolerances",
        )
        return HistoryPage(
            items =
                tolerances.list(
                    query.organisationId,
                    query.status,
                    query.page.toLong() * size,
                    size,
                ),
            page = query.page,
            pageSize = size,
            totalItems = tolerances.count(query.organisationId, query.status),
        )
    }

    /** One tolerance of the tenant, or a 404; gated by `exchange_rate.view`. */
    @Transactional(readOnly = true)
    @GatedRead
    fun get(
        organisationId: UUID,
        toleranceId: UUID,
        actorId: UUID,
    ): ExchangeRateToleranceSnapshot {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.EXCHANGE_RATE_VIEW,
        )
        return tolerances.findById(organisationId, toleranceId)
            ?: throw ExchangeRateToleranceRefusals.notFound()
    }

    private fun requireApprovePermission(command: ExchangeRateToleranceDecisionCommand) =
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.EXCHANGE_RATE_TOLERANCE_APPROVE,
        )

    /** [code] as a settlement currency that is not the tenant's functional one. */
    private fun requireForeign(
        organisationId: UUID,
        code: String,
    ): String {
        val currency = MoneyPolicy.requireSettlementCurrency(code).currencyCode
        val functional =
            tenants.functionalCurrencyOf(organisationId)
                ?: throw ConflictException(
                    code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                    safeDetail = "The organisation has no functional currency.",
                )
        if (currency == functional) {
            throw ExchangeRateRefusals.currencyFunctional()
        }
        return currency
    }

    private fun lockPending(
        command: ExchangeRateToleranceDecisionCommand,
    ): ExchangeRateToleranceSnapshot {
        val row =
            tolerances.lockForDecision(command.organisationId, command.toleranceId)
                ?: throw ExchangeRateToleranceRefusals.notFound()
        if (row.status != ExchangeRateToleranceStatus.PENDING) {
            throw ExchangeRateToleranceRefusals.notPending()
        }
        return row
    }

    private fun decide(
        row: ExchangeRateToleranceSnapshot,
        status: ExchangeRateToleranceStatus,
        actorId: UUID,
        reason: String?,
    ): ExchangeRateToleranceSnapshot =
        tolerances.decide(row, ExchangeRateToleranceDecision(status, actorId, reason))
            ?: throw ExchangeRateToleranceRefusals.notPending()

    /** The second pending proposal of a scope is the unique index's refusal; state it as a 409. */
    private fun <T> translatingPending(block: () -> T): T =
        try {
            block()
        } catch (ex: DuplicateKeyException) {
            throw ExchangeRateToleranceRefusals.pending(ex)
        }

    /** The row's scope and its state after the event: never the band itself. */
    private fun facts(row: ExchangeRateToleranceSnapshot): Map<String, Any?> =
        buildMap {
            row.currencyCode?.let { put(AccountingAuditCommands.CURRENCY_CODE, it) }
            put(AccountingAuditCommands.STATUS, row.status.name)
        }

    private fun proposer(row: ExchangeRateToleranceSnapshot): Map<String, Any?> =
        mapOf(AccountingAuditCommands.REQUESTED_BY to row.proposedBy.toString())

    private fun attempt(
        command: ExchangeRateToleranceDecisionCommand,
        action: String,
    ) = attempt(command.actorId, command.organisationId, action, command.toleranceId)

    private fun attempt(
        actorId: UUID,
        organisationId: UUID,
        action: String,
        toleranceId: UUID?,
    ) = ControlAttempt(
        actorId = actorId,
        organisationId = organisationId,
        action = action,
        resourceType = RESOURCE_TYPE,
        resourceId = toleranceId,
    )

    private companion object {
        const val RESOURCE_TYPE = "EXCHANGE_RATE_TOLERANCE"
        const val MAX_BPS = 10_000
        const val MAX_AGE_DAYS = 31
    }
}

/**
 * A proposal of a tolerance by [actorId]: [toleranceBps] around the reference for
 * [currencyCode]'s scope (null is the tenant default), the reference at most [maxRateAgeDays]
 * older than the posting date.
 */
data class ProposeExchangeRateToleranceCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val currencyCode: String?,
    val toleranceBps: Int,
    val maxRateAgeDays: Int = 0,
)

/** An act on one tolerance: approve, withdraw, or reject and retire with a [reason]. */
data class ExchangeRateToleranceDecisionCommand(
    val organisationId: UUID,
    val toleranceId: UUID,
    val actorId: UUID,
    val reason: String? = null,
)

/** A request for one page of the tenant's tolerances. [pageSize] null takes the default. */
data class ListExchangeRateTolerancesQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val status: ExchangeRateToleranceStatus? = null,
    val page: Int = 0,
    val pageSize: Int? = null,
)
