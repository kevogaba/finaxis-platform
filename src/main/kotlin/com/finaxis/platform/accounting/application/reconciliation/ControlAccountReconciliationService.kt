package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerAggregate
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.SubledgerProofQuery
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.balances.AccountBalanceQuery
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.observability.ReconciliationOutcome
import com.finaxis.platform.accounting.application.observability.RunTrigger
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * The detective control of `INV-14`: proves that a control account's general-ledger balance equals
 * the aggregate the owning module reports for its subsidiary ledger, and records the evidence.
 *
 * The preventive control is same-transaction posting; this is the proof that it held. A run reads
 * the GL side through [LedgerBalanceQuery], asks the one [SubledgerProofProvider] that supports the
 * account's control class through the public port - never the module's persistence - compares the
 * two in the ledger's sign convention, and writes a `control_account_reconciliation_run` row.
 * Exact equality is the only default: a tolerance is the deployment's policy
 * ([ReconciliationTolerancePolicy]), never something a caller supplies (#362), and each evidence
 * row records the tolerance it applied, where it came from, and the checkpoint the ledger side was
 * read from.
 *
 * **A run never mutates a journal.** A `BREAK` is corrected by a reversal or a fresh posting, after
 * which a new run proves the correction, and the break is marked `RESOLVED` by an actor other than
 * the one who ran it (`INV-10`), with a reason, audited at `CRITICAL`.
 *
 * Proofs are repeatable: the same account, scope and as-of date produce the same two numbers as
 * long as no posting into that scope has a posting date on or before the as-of date - which is what
 * makes running the proof at period close meaningful. This service defines the proof;
 * [ControlAccountProofSweep] schedules it, through [runAsSystem].
 */
@Service
@Suppress("LongParameterList")
class ControlAccountReconciliationService(
    private val accounts: GlAccountStore,
    private val ledger: LedgerBalanceQuery,
    private val balances: AccountBalanceQuery,
    private val providers: SubledgerProofProviderRegistry,
    private val snapshots: ProofSnapshot,
    private val tolerances: ReconciliationTolerancePolicy,
    private val runs: ReconciliationRunStore,
    private val tenants: AccountingTenantLookup,
    private val businessDates: AccountingBusinessDateLookup,
    private val permissions: AccountingPermissionGuard,
    private val auditService: AuditService,
    private val pagination: PaginationProperties,
    private val clock: Clock,
    private val controls: AccountingControls,
    private val telemetry: AccountingTelemetry = AccountingTelemetry.disabled(),
) {
    /**
     * Runs one proof and records it, matched or broken.
     *
     * `REPEATABLE READ`, because the two numbers this compares have to describe one instant. Under
     * the repository's default `READ COMMITTED` the general-ledger aggregate and the provider's
     * aggregate are separate snapshots, and a posting committing between them fabricates a `BREAK`
     * or - the worse direction - offsets a real one into a `MATCHED` that is recorded as evidence.
     * [ProofSnapshot] both proves the isolation took effect, which a Spring annotation alone does
     * not when this method joins an outer transaction, and yields the identity a provider reading
     * outside this transaction adopts.
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    fun run(command: RunReconciliationCommand): ReconciliationRun {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.RECONCILIATION_RUN,
        )
        val run =
            prove(
                command.organisationId,
                command.accountId,
                command.asOfDate,
                command.branchId,
                command.actorId,
            )
        telemetry.reconciliationRun(RunTrigger.MANUAL, ReconciliationOutcome.of(run.status))
        return run
    }

    /**
     * The scheduled proof of one control account, tenant-wide, as of [asOfDate]; asks no actor's
     * permission, because its caller is the platform's own sweep and there is no actor to ask.
     *
     * Only [ControlAccountScheduledProof] may call it (`ScheduledProofRuleTests`): its authority is
     * that the sweep reads which accounts to prove from the chart, and it can only ever record
     * evidence, never change a journal or resolve a break. The row is attributed to
     * [SystemActor], so any `reconciliation.resolve` holder may resolve a break it records:
     * `INV-10` bars only the actor who ran a proof, and nobody who can sign in is the system.
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    fun runAsSystem(
        organisationId: UUID,
        accountId: UUID,
        asOfDate: LocalDate,
    ): ReconciliationRun {
        val run = prove(organisationId, accountId, asOfDate, null, SystemActor.ID)
        telemetry.reconciliationRun(RunTrigger.SCHEDULED, ReconciliationOutcome.of(run.status))
        return run
    }

    private fun prove(
        organisationId: UUID,
        accountId: UUID,
        asOfDate: LocalDate,
        branchId: UUID?,
        actorId: UUID,
    ): ReconciliationRun {
        requireNotInTheFuture(organisationId, asOfDate)
        requireBranchInOrganisation(organisationId, branchId)
        val account = requireControlAccount(organisationId, accountId)
        val kind = requireNotNull(account.controlSubledgerKind)
        val functionalCurrency = requireFunctionalCurrency(organisationId)
        // The currency this control account controls (ADR 0056): the proof is in it, the provider
        // is asked for its aggregate in it, and the evidence row records it as the currency proven.
        val currency = account.currencyCode
        val provider = providers.providerFor(kind)
        val tolerance = tolerances.current(currency)

        val snapshotId = snapshots.currentSnapshotId()
        val reading =
            ledgerReading(
                organisationId,
                account.id,
                branchId,
                asOfDate,
                currency,
                functionalCurrency,
            )
        val glBalance = reading.balance
        val aggregate =
            askProvider(
                provider,
                SubledgerProofQuery(organisationId, branchId, kind, asOfDate, currency, snapshotId),
            )
        val subledgerBalance = storableBalance(aggregate?.balance ?: BigDecimal.ZERO)
        val difference = (glBalance - subledgerBalance).abs()
        val matched = difference <= tolerance.amount

        val run =
            runs.create(
                NewReconciliationRun(
                    organisationId = organisationId,
                    accountId = account.id,
                    branchId = branchId,
                    kind = kind,
                    asOfDate = asOfDate,
                    currencyCode = currency,
                    glBalance = glBalance,
                    subledgerBalance = subledgerBalance,
                    tolerance = tolerance.amount,
                    status =
                        if (matched) ReconciliationStatus.MATCHED else ReconciliationStatus.BREAK,
                    provider = provider.providerName,
                    detail = evidenceDetail(aggregate, snapshotId, tolerance, reading),
                    actorId = actorId,
                ),
            )
        if (matched && difference.signum() != 0) {
            auditToleranceMatch(run, tolerance, actorId)
        }
        return run
    }

    /**
     * The general-ledger side, in the account's own currency (ADR 0056 decision 3).
     *
     * A functional account is read exactly as before, through [ledger]. A foreign one is read from
     * [balances], which answers its own-currency balance from the same checkpoint and delta as the
     * functional one (ADR 0053), so the two sides of the proof describe one snapshot in one
     * currency. A foreign control account is not also compared in functional: its functional value
     * is revalued with no counterpart in a sub-ledger that holds the foreign currency.
     */
    private fun ledgerReading(
        organisationId: UUID,
        accountId: UUID,
        branchId: UUID?,
        asOfDate: LocalDate,
        currency: String,
        functionalCurrency: String,
    ): LedgerBalanceReading =
        if (currency == functionalCurrency) {
            ledger.readingAsOf(organisationId, accountId, branchId, asOfDate)
        } else {
            balances.balancesAsOf(organisationId, accountId, branchId, asOfDate).let {
                LedgerBalanceReading(it.accountCurrency, it.checkpointDate, it.projectionWatermark)
            }
        }

    /**
     * The evidence row's drill-down: the provider's detail, minus any key accounting writes itself,
     * then accounting's own facts, so a provider that happens to use the same key cannot contradict
     * them or forge a fact accounting has none of.
     *
     * `snapshotId` is the snapshot both balances were read from, so the row describes its own
     * provenance; without it a reader sees two numbers and has to take on trust that they were ever
     * true at the same instant. `toleranceSource` says where the tolerance on the row came from,
     * and `glCheckpointDate` and `glProjectionWatermark` which day of the derived daily-balance
     * projection the ledger side leaned on (#362, RUL-11), so a reader can tell a balance built
     * from a checkpoint from one summed straight from the journal.
     */
    private fun evidenceDetail(
        aggregate: SubledgerAggregate?,
        snapshotId: String,
        tolerance: ReconciliationTolerance,
        reading: LedgerBalanceReading,
    ): Map<String, Any?> =
        buildMap {
            aggregate
                ?.detail
                ?.filterKeys { it !in ReconciliationEvidenceKeys.ACCOUNTING_KEYS }
                ?.let(
                    ::putAll,
                )
            put(ReconciliationEvidenceKeys.POSITION_COUNT, aggregate?.positionCount ?: 0L)
            put(ReconciliationEvidenceKeys.SNAPSHOT_ID, snapshotId)
            put(ReconciliationEvidenceKeys.TOLERANCE_SOURCE, tolerance.source.name)
            reading.checkpointDate?.let {
                put(
                    ReconciliationEvidenceKeys.GL_CHECKPOINT_DATE,
                    it.toString(),
                )
            }
            reading.projectionWatermark?.let {
                put(ReconciliationEvidenceKeys.GL_PROJECTION_WATERMARK, it.toString())
            }
        }

    /**
     * Records that a tolerance, and not equality, made this run `MATCHED`. The row names the run,
     * whose own columns hold the difference and the tolerance; the audit row carries neither amount
     * (#366), only the source.
     */
    private fun auditToleranceMatch(
        run: ReconciliationRun,
        tolerance: ReconciliationTolerance,
        actorId: UUID,
    ) {
        val facts =
            mapOf(
                AccountingAuditCommands.ACCOUNT_ID to run.accountId.toString(),
                AccountingAuditCommands.AS_OF_DATE to run.asOfDate.toString(),
                AccountingAuditCommands.TOLERANCE_SOURCE to tolerance.source.name,
            )
        auditService.record(
            if (actorId == SystemActor.ID) {
                AccountingAuditCommands.system(
                    organisationId = run.organisationId,
                    branchId = run.branchId,
                    action = AccountingAuditActions.RECONCILIATION_TOLERANCE_MATCH,
                    resourceType = RESOURCE_TYPE,
                    resourceId = run.id,
                    severity = AuditSeverity.HIGH,
                    facts = facts,
                )
            } else {
                AccountingAuditCommands.success(
                    actorId = actorId,
                    organisationId = run.organisationId,
                    branchId = run.branchId,
                    action = AccountingAuditActions.RECONCILIATION_TOLERANCE_MATCH,
                    resourceType = RESOURCE_TYPE,
                    resourceId = run.id,
                    severity = AuditSeverity.HIGH,
                    facts = facts,
                )
            },
        )
    }

    /**
     * Signs off a `BREAK` after it has been investigated and corrected through ordinary postings.
     *
     * The resolver must not be the actor who ran the proof, and must say why. The run row is the
     * only thing this writes: the ledger was corrected, if it needed to be, by a reversal or a
     * fresh posting that a later run proves.
     */
    @Transactional
    fun resolve(command: ResolveReconciliationCommand): ReconciliationRun {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.RECONCILIATION_RESOLVE,
        )
        requireReason(command)
        val run =
            runs.lock(command.organisationId, command.runId)
                ?: throw ResourceNotFoundException(
                    code = PostingErrorCodes.RECONCILIATION_RUN_NOT_FOUND,
                    safeDetail = "The reconciliation run does not exist.",
                )
        requireResolvableBy(run, command.actorId)
        val resolvedAt = clock.instant()
        val resolved =
            runs.resolve(
                command.organisationId,
                run.id,
                command.reason,
                command.actorId,
                resolvedAt,
            )
        check(resolved) {
            "reconciliation run ${run.id} was locked as BREAK yet did not resolve"
        }
        // The sign-off reason is on the run row, which `reconciliation.view` reads, and so is the
        // difference. The audit row is read by every `audit.view` holder and kept for seven years,
        // so it names the run and carries neither the reason, only its length, nor the amount
        // (#366). The run id is the key to both.
        auditService.record(
            AccountingAuditCommands.success(
                actorId = command.actorId,
                organisationId = command.organisationId,
                branchId = run.branchId,
                action = AccountingAuditActions.RECONCILIATION_RESOLVE,
                resourceType = RESOURCE_TYPE,
                resourceId = run.id,
                severity = AuditSeverity.CRITICAL,
                facts =
                    AccountingAuditCommands.reasonLength(command.reason) +
                        mapOf(
                            AccountingAuditCommands.ACCOUNT_ID to run.accountId.toString(),
                            AccountingAuditCommands.AS_OF_DATE to run.asOfDate.toString(),
                        ),
            ),
        )
        return requireNotNull(runs.find(command.organisationId, run.id))
    }

    /**
     * Refuses a blank sign-off reason, recording the refusal as a `DENIED` row with its code and
     * no text (#389). Checked before the run is read, so the row names the run the caller asked
     * for and no branch.
     */
    private fun requireReason(command: ResolveReconciliationCommand) {
        controls.requireReason(
            ControlAttempt(
                actorId = command.actorId,
                organisationId = command.organisationId,
                action = AccountingAuditActions.RECONCILIATION_RESOLVE,
                resourceType = RESOURCE_TYPE,
                resourceId = command.runId,
            ),
            command.reason,
            failure = {
                InvalidOperationException(
                    code = PostingErrorCodes.RECONCILIATION_REASON_REQUIRED,
                    safeDetail = "Resolving a reconciliation break requires a reason.",
                )
            },
        )
    }

    /**
     * Only a `BREAK` resolves, never by the actor who produced it, and never by a system actor
     * (#364): the two sentinels are different ids, so without the sentinel refusal one could
     * accept a break the other's scheduled run produced. Both refusals go through
     * [AccountingControls.requireNotMaker], so each is recorded as an independent `DENIED` row.
     */
    private fun requireResolvableBy(
        run: ReconciliationRun,
        actorId: UUID,
    ) {
        if (run.status != ReconciliationStatus.BREAK) {
            throw ConflictException(
                code = PostingErrorCodes.RECONCILIATION_NOT_A_BREAK,
                safeDetail = "Only a BREAK can be resolved; this run is ${run.status}.",
            )
        }
        controls.requireNotMaker(
            ControlAttempt(
                actorId = actorId,
                organisationId = run.organisationId,
                action = AccountingAuditActions.RECONCILIATION_RESOLVE,
                resourceType = RESOURCE_TYPE,
                resourceId = run.id,
                branchId = run.branchId,
            ),
            listOf(run.runBy),
        ) {
            ForbiddenOperationException(
                code = PostingErrorCodes.RECONCILIATION_SELF_RESOLUTION,
                safeDetail = "The actor who ran a reconciliation cannot resolve its break.",
            )
        }
    }

    /**
     * The runs of one control account, newest first, one bounded page at a time.
     *
     * Gated by `reconciliation.view`, asked before the page size or any store is touched, and
     * marked [GatedRead] so the REST adapter may call it (ADR 0030 decision 6). An account the
     * tenant does not have, another tenant's included, is a 404 and one that is not a control
     * account a 422, as for a run, rather than an empty page.
     */
    @Transactional(readOnly = true)
    @GatedRead
    fun listRuns(query: ListReconciliationRunsQuery): ReconciliationRunPage {
        permissions.requireTenantPermission(
            query.actorId,
            query.organisationId,
            AccountingPermissions.RECONCILIATION_VIEW,
        )
        val pageSize = query.pageSize ?: pagination.defaultPageSize
        if (pageSize < 1 || pageSize > pagination.maxPageSize) {
            throw InvalidOperationException(
                code = PAGE_SIZE_OUT_OF_RANGE,
                safeDetail = "The page size must be between 1 and ${pagination.maxPageSize}.",
            )
        }
        requireControlAccount(query.organisationId, query.accountId)
        val items =
            runs.listForAccount(query.organisationId, query.accountId, query.cursor, pageSize)
        return ReconciliationRunPage(
            items,
            if (items.size < pageSize) null else items.last().id,
            pageSize,
        )
    }

    private fun requireControlAccount(
        organisationId: UUID,
        accountId: UUID,
    ): GlAccount {
        val account =
            accounts.findById(organisationId, accountId)
                ?: throw ResourceNotFoundException(
                    code = PostingErrorCodes.GL_ACCOUNT_NOT_FOUND,
                    safeDetail = "The general-ledger account does not exist.",
                )
        if (!account.isControlAccount) {
            throw InvalidOperationException(
                code = PostingErrorCodes.NOT_A_CONTROL_ACCOUNT,
                safeDetail = "Account ${account.code} is not a control account.",
            )
        }
        return account
    }

    private fun requireFunctionalCurrency(organisationId: UUID): String =
        tenants.functionalCurrencyOf(organisationId)
            ?: throw ConflictException(
                code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                safeDetail = "The organisation has no functional currency.",
            )

    /**
     * The provider's balance at the scale the evidence row stores, or a refusal.
     *
     * The verdict is computed from this value rather than the raw one, because the row is
     * `NUMERIC(23, 6)`: comparing at full precision and storing at six decimals could persist a
     * `BREAK` whose two stored balances are identical, which is evidence that contradicts itself.
     * Excess precision is refused rather than rounded, so a provider learns its contract is wrong
     * instead of having its number quietly changed.
     */
    private fun storableBalance(balance: BigDecimal): BigDecimal {
        if (balance.stripTrailingZeros().scale() > MoneyPolicy.STORAGE_SCALE) {
            throw InvalidOperationException(
                code = PostingErrorCodes.SUBLEDGER_BALANCE_PRECISION,
                safeDetail =
                    "A sub-ledger balance may carry at most " +
                        "${MoneyPolicy.STORAGE_SCALE} fractional digits.",
            )
        }
        return balance.setScale(MoneyPolicy.STORAGE_SCALE, MoneyPolicy.ROUNDING)
    }

    /**
     * A proof is of a date that has happened, never of one that has not.
     *
     * A future `as_of_date` would record a verdict before the postings for that date exist, and the
     * row would stay visible as evidence after they arrive and change the real balances. The
     * business date, not the wall clock, is the authority: it is what the ledger itself posts by.
     */
    private fun requireNotInTheFuture(
        organisationId: UUID,
        asOfDate: LocalDate,
    ) {
        val businessDate =
            businessDates.currentBusinessDate(organisationId)?.businessDate
                ?: throw ConflictException(
                    code = PostingErrorCodes.BUSINESS_DATE_UNAVAILABLE,
                    safeDetail = "The organisation has no initialised business date.",
                )
        if (asOfDate.isAfter(businessDate)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.RECONCILIATION_DATE_IN_FUTURE,
                safeDetail = "A reconciliation proves a date that has happened, not a future one.",
            )
        }
    }

    /**
     * Asks the owning module for its aggregate, in the scope and on the snapshot the proof read.
     *
     * A provider answering in another currency than the one asked is refused rather than converted:
     * the run row stores one currency for both balances, so a converted aggregate would be evidence
     * about a number nobody reported. A provider whose drill-down detail is not references,
     * counts, flags and dates is refused too ([SubledgerDetailPolicy]): the detail is stored on an
     * evidence row that cannot be edited and read by every `reconciliation.view` holder (#366).
     */
    private fun askProvider(
        provider: SubledgerProofProvider,
        query: SubledgerProofQuery,
    ): SubledgerAggregate? {
        val aggregate = provider.aggregate(query)
        if (aggregate != null && aggregate.currencyCode != query.currencyCode) {
            throw InvalidOperationException(
                code = PostingErrorCodes.CURRENCY_NOT_SUPPORTED,
                safeDetail =
                    "The sub-ledger reported ${aggregate.currencyCode}; " +
                        "the ledger is ${query.currencyCode}.",
            )
        }
        aggregate?.let { SubledgerDetailPolicy.requireWithinContract(it.detail) }
        return aggregate
    }

    /**
     * A scope names a branch of this organisation, or it names nothing at all.
     *
     * Existence, not postability: a proof is of a date that has happened, so a branch closed since
     * then is a legitimate subject of one. Checked before either side is read, so an unknown branch
     * is a named refusal rather than a foreign-key violation raised at the very end, after both
     * aggregates have been computed and a provider has been asked about a scope that never existed.
     */
    private fun requireBranchInOrganisation(
        organisationId: UUID,
        branchId: UUID?,
    ) {
        if (branchId == null) {
            return
        }
        if (!tenants.branchBelongsTo(organisationId, branchId)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION,
                safeDetail = "The branch does not belong to this organisation.",
            )
        }
    }

    private companion object {
        const val RESOURCE_TYPE = "CONTROL_ACCOUNT_RECONCILIATION_RUN"
        const val PAGE_SIZE_OUT_OF_RANGE = "accounting.page_size_out_of_range"
    }
}

/**
 * Runs one proof for a control account, optionally within one branch, as of a business date.
 *
 * There is **no tolerance here, on purpose** (#362, SEC-01): the tolerance a run applies is the
 * deployment's policy ([ReconciliationTolerancePolicy]), so no caller can choose how large a break
 * is forgiven.
 */
data class RunReconciliationCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val accountId: UUID,
    val asOfDate: LocalDate,
    val branchId: UUID? = null,
)

/** Signs off a break. */
data class ResolveReconciliationCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val runId: UUID,
    val reason: String,
)

/** Lists the runs of one account, keyset over the run id. */
data class ListReconciliationRunsQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val accountId: UUID,
    val pageSize: Int? = null,
    val cursor: UUID? = null,
)

/** One bounded page of runs, newest first, with the page size it was read at. */
data class ReconciliationRunPage(
    val items: List<ReconciliationRun>,
    val nextCursor: UUID?,
    val pageSize: Int,
)
