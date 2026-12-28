package com.finaxis.platform.accounting.application.rates

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.HistoryPage
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.ledger.LegConversionPolicy
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.ExchangeRateStatus
import com.finaxis.platform.accounting.domain.ExchangeRateType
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
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Reference exchange rates as a request and an approval (#444, ADR 0054 decisions 1, 2 and 8): a
 * batch is proposed, a second person approves or rejects each rate, only the proposer withdraws,
 * and an approved rate is never edited. A correction for the same currency, type and date is a new
 * proposal whose approval moves the earlier approved rate to `SUPERSEDED` in the same transaction,
 * so at most one `APPROVED` rate exists per key. An approved rate with no correction is revoked by
 * someone other than its approver.
 *
 * `exchange_rate.propose` authorises propose and withdraw and `exchange_rate.approve` approve,
 * reject and revoke; reads need `exchange_rate.view`. The two halves are also told apart by
 * identity, each refusal audited `DENIED`. A rate is validated as a declared rate is
 * ([LegConversionPolicy.requireRate]): positive and fitting `NUMERIC(20, 10)`, refused and never
 * rounded. Audit rows name the rate's id, currency, type and date and never its value or a
 * rejection's reason, which stay on the rate (#366, ADR 0054 decision 7).
 *
 * Rates are reference data, not a balance-bearing write path: no journal is posted here, so the
 * financial-transaction atomicity probes (ADR 0018) do not apply.
 */
@Service
@Suppress("TooManyFunctions", "LongParameterList") // Every act on a rate, one or many at once.
class ExchangeRateService(
    private val rates: ExchangeRateStore,
    private val tenants: AccountingTenantLookup,
    private val permissions: AccountingPermissionGuard,
    private val controls: AccountingControls,
    private val auditService: AuditService,
    private val pagination: PaginationProperties,
    private val snapshots: SnapshotIsolationGuard,
) {
    /**
     * Proposes [ProposeExchangeRatesCommand.rates], at most [ExchangeRateRefusals.MAX_BATCH], all
     * or none: every rate is validated before the first is written, and a duplicate key within the
     * batch or against a pending proposal refuses the whole batch.
     */
    @Transactional
    fun propose(command: ProposeExchangeRatesCommand): List<ExchangeRateSnapshot> {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.EXCHANGE_RATE_PROPOSE,
        )
        val attempt = attempt(command.actorId, command.organisationId, PROPOSE, null)
        controls.requireAccountableActor(attempt)
        val functionalCurrency =
            tenants.functionalCurrencyOf(command.organisationId)
                ?: throw ConflictException(
                    code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                    safeDetail = "The organisation has no functional currency.",
                )
        return validated(command, functionalCurrency).mapIndexed { index, new ->
            val rate = aboutRate(index) { translatingPending { rates.insert(new) } }
            auditService.recordSuccess(
                attempt.copy(resourceId = rate.id),
                AuditSeverity.MEDIUM,
                facts(rate),
            )
            rate
        }
    }

    /**
     * Approves a pending rate, which makes it the one in force for its key. A second person's act:
     * the proposer is refused. An earlier approved rate for the same key is superseded first.
     */
    @Transactional
    fun approve(command: ExchangeRateDecisionCommand): ExchangeRateSnapshot {
        val attempt = beginDecision(command, AccountingAuditActions.EXCHANGE_RATE_APPROVE)
        return approvePending(attempt, lockPending(command))
    }

    /**
     * Approves every rate [command] names, all or none, each as [approve] does; answered in the
     * order they were named. A refusal about one names it as `rate_ids[n]`.
     */
    @Transactional
    fun approveAll(command: DecideExchangeRatesCommand): List<ExchangeRateSnapshot> {
        val attempt = beginDecision(command, AccountingAuditActions.EXCHANGE_RATE_APPROVE)
        return decideEach(command) { rate, field ->
            approvePending(attempt.copy(resourceId = rate.id), rate, field)
        }
    }

    /**
     * Rejects a pending rate. A second person's act: the proposer is refused. The reason is
     * required and kept on the rate, never in the audit row.
     */
    @Transactional
    fun reject(command: ExchangeRateDecisionCommand): ExchangeRateSnapshot {
        val attempt = beginDecision(command, AccountingAuditActions.EXCHANGE_RATE_REJECT)
        requireRateReason(attempt, command.reason, REJECTION_REASON)
        return rejectPending(attempt, lockPending(command), command.reason)
    }

    /** Rejects every rate [command] names for its one reason, as [approveAll] approves them. */
    @Transactional
    fun rejectAll(command: DecideExchangeRatesCommand): List<ExchangeRateSnapshot> {
        val attempt = beginDecision(command, AccountingAuditActions.EXCHANGE_RATE_REJECT)
        requireRateReason(attempt, command.reason, REJECTION_REASON)
        return decideEach(command) { rate, field ->
            rejectPending(attempt.copy(resourceId = rate.id), rate, command.reason, field)
        }
    }

    /**
     * Takes an approved rate out of force with nothing in its place. A second person's act: whoever
     * approved the rate is refused. The reason is required and kept on the rate. Journals already
     * posted keep the rate they declared, and a period whose closing rate was revoked cannot be
     * closed until another is approved.
     */
    @Transactional
    fun revoke(command: ExchangeRateDecisionCommand): ExchangeRateSnapshot {
        val attempt = beginDecision(command, AccountingAuditActions.EXCHANGE_RATE_REVOKE)
        requireRateReason(
            attempt,
            command.reason,
            "Revoking a reference exchange rate requires a reason.",
        )
        val approved = lock(command.organisationId, command.rateId)
        if (approved.status != ExchangeRateStatus.APPROVED) {
            throw ExchangeRateRefusals.notApproved()
        }
        controls.requireNotMaker(attempt, listOf(approved.decidedBy)) {
            ExchangeRateRefusals.revokerIsApprover()
        }
        val revoked =
            rates.revoke(approved, command.actorId, requireNotNull(command.reason))
                ?: throw ExchangeRateRefusals.notApproved()
        auditService.recordSuccess(
            attempt,
            AuditSeverity.HIGH,
            facts(revoked) + proposer(revoked) +
                AccountingAuditCommands.reasonLength(command.reason),
        )
        return revoked
    }

    /** Withdraws a pending rate. Only its proposer may. */
    @Transactional
    fun withdraw(command: ExchangeRateDecisionCommand): ExchangeRateSnapshot {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.EXCHANGE_RATE_PROPOSE,
        )
        val attempt = attempt(command, AccountingAuditActions.EXCHANGE_RATE_WITHDRAW)
        controls.requireAccountableActor(attempt)
        val rate = lockPending(command)
        if (rate.proposedBy != command.actorId) {
            controls.refuse(attempt, ExchangeRateRefusals.notTheProposer())
        }
        val withdrawn = decide(rate, ExchangeRateStatus.WITHDRAWN, command.actorId, null)
        auditService.recordSuccess(attempt, AuditSeverity.MEDIUM, facts(withdrawn))
        return withdrawn
    }

    /**
     * One bounded page of the tenant's rates, newest proposal first. Gated by
     * `exchange_rate.view`. The page and its total are read in one `REPEATABLE READ` snapshot.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun list(query: ListExchangeRatesQuery): HistoryPage<ExchangeRateSnapshot> {
        permissions.requireTenantPermission(
            query.actorId,
            query.organisationId,
            AccountingPermissions.EXCHANGE_RATE_VIEW,
        )
        val size = HistoryPage.requireBounded(query.page, query.pageSize, pagination)
        val from = query.filter.rateDateFrom
        val to = query.filter.rateDateTo
        if (from != null && to != null && to.isBefore(from)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.REPORT_RANGE_INVALID,
                safeDetail = "The rate date range must end on or after it starts.",
            )
        }
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Reading reference exchange rates",
        )
        return HistoryPage(
            items =
                rates.list(query.organisationId, query.filter, query.page.toLong() * size, size),
            page = query.page,
            pageSize = size,
            totalItems = rates.count(query.organisationId, query.filter),
        )
    }

    /** One reference rate of the tenant, or a 404; gated by `exchange_rate.view`. */
    @Transactional(readOnly = true)
    @GatedRead
    fun get(
        organisationId: UUID,
        rateId: UUID,
        actorId: UUID,
    ): ExchangeRateSnapshot {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.EXCHANGE_RATE_VIEW,
        )
        return rates.findById(organisationId, rateId) ?: throw ExchangeRateRefusals.notFound()
    }

    private fun beginDecision(
        command: ExchangeRateDecisionCommand,
        action: String,
    ) = beginDecision(command.actorId, command.organisationId, action, command.rateId)

    private fun beginDecision(
        command: DecideExchangeRatesCommand,
        action: String,
    ) = beginDecision(command.actorId, command.organisationId, action, null)

    /** What every second person's act checks before it reads a rate. */
    private fun beginDecision(
        actorId: UUID,
        organisationId: UUID,
        action: String,
        rateId: UUID?,
    ): ControlAttempt {
        controls.reconcile(actorId, organisationId)
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.EXCHANGE_RATE_APPROVE,
        )
        return attempt(actorId, organisationId, action, rateId).also {
            controls.requireAccountableActor(it)
        }
    }

    private fun requireRateReason(
        attempt: ControlAttempt,
        reason: String?,
        missing: String,
    ) = controls.requireReason(
        attempt,
        reason,
        failure = {
            InvalidOperationException(
                code = PostingErrorCodes.EXCHANGE_RATE_REASON_REQUIRED,
                safeDetail = missing,
            )
        },
        tooLong = {
            AccountingControls.reasonTooLong(PostingErrorCodes.EXCHANGE_RATE_REASON_TOO_LONG)
        },
    )

    /**
     * Locks every rate of [command] in one order, so two decisions over the same rates wait and
     * never deadlock, then runs [decide] on each and answers in the order they were named.
     */
    private fun decideEach(
        command: DecideExchangeRatesCommand,
        decide: (ExchangeRateSnapshot, String) -> ExchangeRateSnapshot,
    ): List<ExchangeRateSnapshot> {
        val ids = command.rateIds
        if (ids.isEmpty() || ids.size > ExchangeRateRefusals.MAX_BATCH) {
            throw ExchangeRateRefusals.decisionBatchInvalid()
        }
        val seen = HashSet<UUID>()
        ids.indexOfFirst { !seen.add(it) }.takeIf { it >= 0 }?.let {
            throw ExchangeRateRefusals.decisionBatchInvalid(rateField(it))
        }
        val locked =
            ids.withIndex().sortedBy { it.value }.map { (index, id) ->
                index to lockPending(command.organisationId, id, rateField(index))
            }
        return locked
            .map { (index, rate) -> index to decide(rate, rateField(index)) }
            .sortedBy { it.first }
            .map { it.second }
    }

    private fun approvePending(
        attempt: ControlAttempt,
        rate: ExchangeRateSnapshot,
        field: String? = null,
    ): ExchangeRateSnapshot {
        controls.requireNotMaker(attempt, listOf(rate.proposedBy)) {
            ExchangeRateRefusals.selfApproval(field)
        }
        rates.lockApprovedFor(rate)?.let { earlier ->
            check(rates.supersede(earlier, rate, attempt.actorId)) {
                "A locked approved exchange rate changed under its lock."
            }
        }
        val approved = decide(rate, ExchangeRateStatus.APPROVED, attempt.actorId, null)
        auditService.recordSuccess(
            attempt,
            AuditSeverity.HIGH,
            facts(approved) + proposer(approved),
        )
        return approved
    }

    private fun rejectPending(
        attempt: ControlAttempt,
        rate: ExchangeRateSnapshot,
        reason: String?,
        field: String? = null,
    ): ExchangeRateSnapshot {
        controls.requireNotMaker(attempt, listOf(rate.proposedBy)) {
            ExchangeRateRefusals.selfApproval(field)
        }
        val rejected = decide(rate, ExchangeRateStatus.REJECTED, attempt.actorId, reason)
        auditService.recordSuccess(
            attempt,
            AuditSeverity.HIGH,
            facts(rejected) + proposer(rejected) + AccountingAuditCommands.reasonLength(reason),
        )
        return rejected
    }

    /** The batch as new rows, each validated: size, key uniqueness, currency, rate. */
    private fun validated(
        command: ProposeExchangeRatesCommand,
        functionalCurrency: String,
    ): List<NewExchangeRate> {
        if (command.rates.isEmpty() || command.rates.size > ExchangeRateRefusals.MAX_BATCH) {
            throw ExchangeRateRefusals.batchInvalid()
        }
        val proposed =
            command.rates.mapIndexed { index, rate ->
                aboutRate(index) { newRow(command, rate, functionalCurrency) }
            }
        val keys = HashSet<Triple<String, ExchangeRateType, LocalDate>>()
        proposed.forEachIndexed { index, rate ->
            if (!keys.add(Triple(rate.currencyCode, rate.rateType, rate.rateDate))) {
                aboutRate(index) { throw ExchangeRateRefusals.batchInvalid() }
            }
        }
        return proposed
    }

    private fun newRow(
        command: ProposeExchangeRatesCommand,
        rate: ProposedExchangeRate,
        functionalCurrency: String,
    ): NewExchangeRate {
        val currency = MoneyPolicy.requireSettlementCurrency(rate.currencyCode).currencyCode
        if (currency == functionalCurrency) {
            throw ExchangeRateRefusals.currencyFunctional()
        }
        return NewExchangeRate(
            organisationId = command.organisationId,
            currencyCode = currency,
            functionalCurrencyCode = functionalCurrency,
            rateType = rate.rateType,
            rateDate = rate.rateDate,
            functionalPerUnitRate = LegConversionPolicy.requireRate(rate.rate),
            proposedBy = command.actorId,
        )
    }

    private fun lockPending(command: ExchangeRateDecisionCommand) =
        lockPending(command.organisationId, command.rateId)

    private fun lockPending(
        organisationId: UUID,
        rateId: UUID,
        field: String? = null,
    ): ExchangeRateSnapshot {
        val rate = lock(organisationId, rateId, field)
        if (rate.status != ExchangeRateStatus.PENDING) {
            throw ExchangeRateRefusals.notPending(field)
        }
        return rate
    }

    private fun lock(
        organisationId: UUID,
        rateId: UUID,
        field: String? = null,
    ): ExchangeRateSnapshot =
        rates.lockForDecision(organisationId, rateId)
            ?: throw ExchangeRateRefusals.notFound(field)

    private fun decide(
        rate: ExchangeRateSnapshot,
        status: ExchangeRateStatus,
        actorId: UUID,
        reason: String?,
    ): ExchangeRateSnapshot =
        rates.decide(rate, ExchangeRateDecision(status, actorId, reason))
            ?: throw ExchangeRateRefusals.notPending()

    /** Names the rate of the batch a refusal is about, as `rates[n]`, and never its value. */
    private fun <T> aboutRate(
        index: Int,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (ex: InvalidOperationException) {
            throw InvalidOperationException(ex.code, ex.safeDetail, "rates[$index]", ex)
        } catch (ex: ConflictException) {
            throw ConflictException(ex.code, ex.safeDetail, ex, "rates[$index]")
        }

    /** The second pending proposal of a key is the unique index's refusal; state it as a 409. */
    private fun <T> translatingPending(block: () -> T): T =
        try {
            block()
        } catch (ex: DuplicateKeyException) {
            throw ExchangeRateRefusals.pending(ex)
        }

    /** The rate's identity and its state after the event: no value, no reason (#366). */
    private fun facts(rate: ExchangeRateSnapshot): Map<String, Any?> =
        mapOf(
            AccountingAuditCommands.CURRENCY_CODE to rate.currencyCode,
            AccountingAuditCommands.RATE_TYPE to rate.rateType.name,
            AccountingAuditCommands.RATE_DATE to rate.rateDate.toString(),
            AccountingAuditCommands.STATUS to rate.status.name,
        )

    private fun proposer(rate: ExchangeRateSnapshot): Map<String, Any?> =
        mapOf(AccountingAuditCommands.REQUESTED_BY to rate.proposedBy.toString())

    private fun attempt(
        command: ExchangeRateDecisionCommand,
        action: String,
    ) = attempt(command.actorId, command.organisationId, action, command.rateId)

    private fun attempt(
        actorId: UUID,
        organisationId: UUID,
        action: String,
        rateId: UUID?,
    ) = ControlAttempt(
        actorId = actorId,
        organisationId = organisationId,
        action = action,
        resourceType = RESOURCE_TYPE,
        resourceId = rateId,
    )

    private companion object {
        const val RESOURCE_TYPE = "EXCHANGE_RATE"
        const val PROPOSE = AccountingAuditActions.EXCHANGE_RATE_PROPOSE
        const val REJECTION_REASON = "Rejecting a reference exchange rate requires a reason."

        fun rateField(index: Int) = "rate_ids[$index]"
    }
}

/** One rate in a proposal: [rate] is functional units per one unit of [currencyCode]. */
data class ProposedExchangeRate(
    val currencyCode: String,
    val rateType: ExchangeRateType,
    val rateDate: LocalDate,
    val rate: BigDecimal,
)

/** A proposal of 1 to 100 reference rates by [actorId] in [organisationId]. */
data class ProposeExchangeRatesCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val rates: List<ProposedExchangeRate>,
)

/** An act on one rate: approve, withdraw, or reject and revoke with a [reason]. */
data class ExchangeRateDecisionCommand(
    val organisationId: UUID,
    val rateId: UUID,
    val actorId: UUID,
    val reason: String? = null,
)

/** One decision on 1 to 100 pending rates, all or none: approve, or reject with [reason]. */
data class DecideExchangeRatesCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val rateIds: List<UUID>,
    val reason: String? = null,
)

/** A request for one page of the tenant's rates. [pageSize] null takes the default. */
data class ListExchangeRatesQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val filter: ExchangeRateFilter = ExchangeRateFilter(),
    val page: Int = 0,
    val pageSize: Int? = null,
)
