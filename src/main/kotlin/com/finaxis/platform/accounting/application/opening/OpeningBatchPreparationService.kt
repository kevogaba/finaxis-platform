package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.OpeningBatchDrafts
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.ledger.JournalReadStore
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.OpeningBatch
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import com.finaxis.platform.accounting.domain.OpeningBatchTransition
import com.finaxis.platform.accounting.domain.OpeningLine
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The maker's half of an opening-balance batch (#520, ADR 0061 D4, W3): create a draft, amend its
 * date and description, replace its lines by JSON or CSV, submit it, withdraw it, and let an
 * administrator cancel one stranded by a maker who has left (R3).
 *
 * Every act runs in the order constraint 6 states: reconcile the command with the request, the
 * permission, the accountable actor, the reasons, then the batch's lock. The lock is `FOR UPDATE`
 * and every decision reads the status under it. Only the maker changes a draft; nobody but the
 * approver posts (see [OpeningBatchPostingService]). Refusals are `DENIED` audit rows where a
 * control refused the act; validation refusals are plain 422s. Nothing here writes a
 * configuration change (R8).
 */
@Service
@Suppress("LongParameterList", "TooManyFunctions")
class OpeningBatchPreparationService(
    private val batches: OpeningBatchStore,
    private val lines: OpeningLineStore,
    private val accounts: GlAccountStore,
    private val tenants: AccountingTenantLookup,
    private val businessDates: AccountingBusinessDateLookup,
    private val journals: JournalReadStore,
    private val permissions: AccountingPermissionGuard,
    private val controls: AccountingControls,
    private val validator: OpeningBatchValidator,
    private val mover: OpeningBatchMover,
    private val auditService: AuditService,
    private val clock: Clock,
) : OpeningBatchDrafts {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun lockOwnDraft(
        context: AccountingContext,
        batchId: UUID,
    ): LocalDate {
        val attempt =
            prepared(context, AccountingAuditActions.OPENING_BALANCE_REPLACE_LINES, batchId)
        return lockOwnDraft(attempt, context, batchId, expectedRowVersion = null).openingDate
    }

    @Transactional(readOnly = true)
    @GatedRead
    override fun requireReadable(
        organisationId: UUID,
        actorId: UUID,
        batchId: UUID,
    ) {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.OPENING_BALANCE_VIEW,
        )
        batches.find(organisationId, batchId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.OPENING_BATCH_NOT_FOUND,
                safeDetail = "The opening batch does not exist.",
            )
    }

    @Transactional(readOnly = true)
    override fun unposted(organisationId: UUID): UUID? =
        listOf(OpeningBatchStatus.DRAFT, OpeningBatchStatus.PENDING_APPROVAL)
            .firstNotNullOfOrNull {
                batches
                    .list(
                        organisationId,
                        it,
                        offset = 0,
                        limit = 1,
                    ).firstOrNull()
            }?.id

    /**
     * Creates a draft. A null [openingDate] is the business date less one day. Refused once any
     * journal other than an opening exists, and while another open batch is held.
     */
    @Transactional
    fun create(
        context: AccountingContext,
        openingDate: LocalDate?,
        description: String?,
    ): OpeningBatch {
        controls.reconcile(context.actorId, context.organisationId)
        permissions.requireTenantPermission(
            context.actorId,
            context.organisationId,
            AccountingPermissions.OPENING_BALANCE_PREPARE,
        )
        val attempt = attempt(context, AccountingAuditActions.OPENING_BALANCE_CREATE, null)
        controls.requireAccountableActor(attempt)
        controls.boundReason(attempt, description, tooLong = ::descriptionTooLong)
        val business = businessDate(context.organisationId)
        val date = openingDate ?: business.minusDays(1)
        requireBefore(date, business)
        val functional = functionalCurrency(context.organisationId)
        requireNoTradingYet(context.organisationId)
        val batch =
            try {
                batches.create(
                    NewOpeningBatch(
                        organisationId = context.organisationId,
                        openingDate = date,
                        description = normalised(description),
                        functionalCurrencyCode = functional,
                        createdBy = context.actorId,
                    ),
                )
            } catch (ex: DuplicateKeyException) {
                throw ConflictException(
                    code = PostingErrorCodes.OPENING_BATCH_EXISTS,
                    safeDetail = "The tenant already holds an open opening-balance batch.",
                    cause = ex,
                )
            }
        audit(context, AccountingAuditActions.OPENING_BALANCE_CREATE, batch, AuditSeverity.HIGH)
        return batch
    }

    /**
     * Amends a draft's date and description. A null [openingDate] or [description] keeps the
     * stored value; a blank description clears it. Refused from a stale [expectedRowVersion].
     */
    @Transactional
    fun amend(
        context: AccountingContext,
        batchId: UUID,
        openingDate: LocalDate?,
        description: String?,
        expectedRowVersion: Long,
    ): OpeningBatch {
        val attempt = prepared(context, AccountingAuditActions.OPENING_BALANCE_AMEND, batchId)
        controls.boundReason(attempt, description, tooLong = ::descriptionTooLong)
        val draft = lockOwnDraft(attempt, context, batchId, expectedRowVersion)
        val date = openingDate ?: draft.openingDate
        requireBefore(date, businessDate(context.organisationId))
        val updated =
            draft.copy(
                openingDate = date,
                description =
                    if (description ==
                        null
                    ) {
                        draft.description
                    } else {
                        normalised(description)
                    },
            )
        mover.write(updated, context.actorId)
        audit(context, AccountingAuditActions.OPENING_BALANCE_AMEND, updated, AuditSeverity.HIGH)
        return reread(context, batchId)
    }

    /**
     * Replaces a draft's lines with [input] (the JSON route). Every line is judged, and nothing is
     * kept unless all of them pass; the rate and functional amount are computed here.
     */
    @Transactional
    fun replaceLines(
        context: AccountingContext,
        batchId: UUID,
        input: List<OpeningLineInput>,
        expectedRowVersion: Long,
    ): OpeningBatch {
        val attempt =
            prepared(context, AccountingAuditActions.OPENING_BALANCE_REPLACE_LINES, batchId)
        val draft = lockOwnDraft(attempt, context, batchId, expectedRowVersion)
        OpeningLinePolicy.requireSize(input.size)
        val accountsById =
            accounts.findByIds(context.organisationId, input.mapNotNull { it.accountId }.toSet())
        val knownBranches =
            tenants.branchIdsWithin(
                context.organisationId,
                input.mapNotNullTo(HashSet()) { it.branchId },
            )
        val problems =
            OpeningLinePolicy.validate(
                input,
                accountsById,
                knownBranches,
                draft.functionalCurrencyCode,
            )
        if (problems.isNotEmpty()) {
            throw invalid(
                PostingErrorCodes.OPENING_LINES_INVALID,
                problems.map {
                    it.lineNumber to
                        it.code
                },
            )
        }
        val derived =
            input.mapIndexed { index, line ->
                OpeningLinePolicy.derive(
                    line,
                    checkNotNull(
                        accountsById[line.accountId],
                    ) { "a validated line has its account" },
                    index + 1,
                    draft.functionalCurrencyCode,
                )
            }
        return store(context, draft, derived, AccountingAuditActions.OPENING_BALANCE_REPLACE_LINES)
    }

    /**
     * Replaces a draft's lines from a CSV file (the import route, R2). Any problem on any row
     * refuses the whole file, naming the rows and never a cell.
     */
    @Transactional
    fun importCsv(
        context: AccountingContext,
        batchId: UUID,
        csv: String,
        expectedRowVersion: Long,
    ): OpeningBatch {
        val attempt =
            prepared(context, AccountingAuditActions.OPENING_BALANCE_REPLACE_LINES, batchId)
        val draft = lockOwnDraft(attempt, context, batchId, expectedRowVersion)
        val parsed = OpeningCsvParser.parse(csv)
        if (parsed.problems.isNotEmpty()) {
            throw invalid(
                PostingErrorCodes.OPENING_IMPORT_INVALID,
                parsed.problems.map { it.row to it.code },
            )
        }
        OpeningLinePolicy.requireSize(parsed.rows.size)
        val byCode =
            accounts.findByCodes(context.organisationId, parsed.rows.map { it.accountCode }.toSet())
        val branchIds =
            tenants.branchIdsByCode(
                context.organisationId,
                parsed.rows.mapNotNull { it.branchCode }.toSet(),
            )
        val inputs = parsed.rows.map { rowInput(it, byCode, branchIds) }
        val accountsById = byCode.values.associateBy { it.id }
        val problems =
            OpeningLinePolicy.validate(
                inputs,
                accountsById,
                branchIds.values.toSet(),
                draft.functionalCurrencyCode,
            )
        if (problems.isNotEmpty()) {
            throw invalid(
                PostingErrorCodes.OPENING_IMPORT_INVALID,
                problems.map { it.lineNumber to it.code },
            )
        }
        val derived =
            inputs.mapIndexed { index, line ->
                OpeningLinePolicy.derive(
                    line,
                    checkNotNull(
                        accountsById[line.accountId],
                    ) { "a validated row has its account" },
                    index + 1,
                    draft.functionalCurrencyCode,
                )
            }
        return store(context, draft, derived, AccountingAuditActions.OPENING_BALANCE_REPLACE_LINES)
    }

    /**
     * Submits a draft for a checker. The maker's act: the batch is judged by
     * [OpeningBatchValidator] before it moves, and the submitter is recorded for the maker rule.
     */
    @Transactional
    fun submit(
        context: AccountingContext,
        batchId: UUID,
        expectedRowVersion: Long? = null,
    ): OpeningBatch {
        val attempt = prepared(context, AccountingAuditActions.OPENING_BALANCE_SUBMIT, batchId)
        val batch = lockOwnDraft(attempt, context, batchId, expectedRowVersion)
        validator.requirePostable(batch, lines.linesOf(context.organisationId, batchId))
        val now = Instant.now(clock)
        val moved =
            mover.move(context, batch, OpeningBatchTransition.SUBMIT, reason = null) {
                it.copy(
                    status = OpeningBatchStatus.PENDING_APPROVAL,
                    statusReason = null,
                    submittedBy = context.actorId,
                    submittedAt = now,
                    decidedBy = null,
                    decidedAt = null,
                )
            }
        audit(context, AccountingAuditActions.OPENING_BALANCE_SUBMIT, moved, AuditSeverity.HIGH)
        return moved
    }

    /**
     * Takes a batch that waits for a checker back to `DRAFT`, so its maker can correct it. The
     * maker's act, and the submission it undoes is no longer on the row; the transition log keeps
     * both. The checker's decision and this one lock the same row, so only one of them happens.
     */
    @Transactional
    fun withdraw(
        context: AccountingContext,
        batchId: UUID,
        expectedRowVersion: Long? = null,
    ): OpeningBatch {
        val attempt = prepared(context, AccountingAuditActions.OPENING_BALANCE_WITHDRAW, batchId)
        val batch = lockBatch(context, batchId)
        requireTheMaker(attempt, context, batch)
        requireTransition(batch.status, OpeningBatchTransition.WITHDRAW)
        batch.requireAsRead(expectedRowVersion)
        val moved =
            mover.move(context, batch, OpeningBatchTransition.WITHDRAW, reason = null) {
                it.copy(status = OpeningBatchStatus.DRAFT, submittedBy = null, submittedAt = null)
            }
        audit(context, AccountingAuditActions.OPENING_BALANCE_WITHDRAW, moved, AuditSeverity.HIGH)
        return moved
    }

    /** Withdraws a draft. The maker's act, terminal, with an optional reason kept on the row. */
    @Transactional
    fun cancel(
        context: AccountingContext,
        batchId: UUID,
        reason: String?,
    ): OpeningBatch {
        val attempt = prepared(context, AccountingAuditActions.OPENING_BALANCE_CANCEL, batchId)
        controls.boundReason(attempt, reason, tooLong = ::reasonTooLong)
        val batch = lockOwnDraft(attempt, context, batchId, expectedRowVersion = null)
        val moved =
            mover.move(context, batch, OpeningBatchTransition.CANCEL, reason) {
                it.copy(status = OpeningBatchStatus.CANCELLED, statusReason = normalised(reason))
            }
        audit(
            context,
            AccountingAuditActions.OPENING_BALANCE_CANCEL,
            moved,
            AuditSeverity.HIGH,
            AccountingAuditCommands.reasonLength(reason),
        )
        return moved
    }

    /**
     * Cancels a draft whose maker can no longer act (R3): an administrator's act, through the
     * break-glass `accounting_draft.cancel`, with a mandatory reason. Not the maker's check. It
     * also needs `opening_balance.view`, as a reversal does.
     */
    @Transactional
    fun cancelStranded(
        context: AccountingContext,
        batchId: UUID,
        reason: String,
    ): OpeningBatch {
        controls.reconcile(context.actorId, context.organisationId)
        controls.requireStrandedDraftCancellation(
            attempt(context, AccountingAuditActions.OPENING_BALANCE_CANCEL_STRANDED, batchId),
            reason,
        )
        // The answer is the whole batch, which only its view may read.
        permissions.requireTenantPermission(
            context.actorId,
            context.organisationId,
            AccountingPermissions.OPENING_BALANCE_VIEW,
        )
        val batch = lockBatch(context, batchId)
        val moved =
            mover.move(context, batch, OpeningBatchTransition.CANCEL, reason) {
                it.copy(status = OpeningBatchStatus.CANCELLED, statusReason = normalised(reason))
            }
        audit(
            context,
            AccountingAuditActions.OPENING_BALANCE_CANCEL_STRANDED,
            moved,
            AuditSeverity.HIGH,
            AccountingAuditCommands.reasonLength(reason),
        )
        return moved
    }

    // ---- mechanics --------------------------------------------------------------------------

    /** The prepare permission, reconciled and attributed to a person; the shared first steps. */
    private fun prepared(
        context: AccountingContext,
        action: String,
        batchId: UUID?,
    ): ControlAttempt {
        controls.reconcile(context.actorId, context.organisationId)
        permissions.requireTenantPermission(
            context.actorId,
            context.organisationId,
            AccountingPermissions.OPENING_BALANCE_PREPARE,
        )
        val attempt = attempt(context, action, batchId)
        controls.requireAccountableActor(attempt)
        return attempt
    }

    /**
     * The draft under its lock, the maker's own, in `DRAFT`, at [expectedRowVersion] when one is
     * given: the order is not found, not the maker, not editable, stale.
     */
    private fun lockOwnDraft(
        attempt: ControlAttempt,
        context: AccountingContext,
        batchId: UUID,
        expectedRowVersion: Long?,
    ): OpeningBatch {
        val batch = lockBatch(context, batchId)
        requireTheMaker(attempt, context, batch)
        if (batch.status != OpeningBatchStatus.DRAFT) {
            throw ConflictException(
                code = PostingErrorCodes.OPENING_BATCH_NOT_EDITABLE,
                safeDetail = "Only a draft opening batch can change.",
            )
        }
        batch.requireAsRead(expectedRowVersion)
        return batch
    }

    private fun requireTheMaker(
        attempt: ControlAttempt,
        context: AccountingContext,
        batch: OpeningBatch,
    ) {
        if (batch.createdBy != context.actorId) {
            controls.refuse(attempt, notTheMaker())
        }
    }

    private fun lockBatch(
        context: AccountingContext,
        batchId: UUID,
    ): OpeningBatch =
        batches.lock(context.organisationId, batchId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.OPENING_BATCH_NOT_FOUND,
                safeDetail = "The opening batch does not exist.",
            )

    /** Replaces the lines and bumps the batch's version, both in this transaction. */
    private fun store(
        context: AccountingContext,
        draft: OpeningBatch,
        derived: List<OpeningLine>,
        action: String,
    ): OpeningBatch {
        lines.replace(context.organisationId, draft.id, derived, context.actorId)
        mover.write(draft, context.actorId)
        audit(
            context,
            action,
            draft,
            AuditSeverity.HIGH,
            mapOf(AccountingAuditCommands.LINE_COUNT to derived.size),
        )
        return reread(context, draft.id)
    }

    /** One parsed CSV row as the line rules judge it, with its account and branch resolved. */
    private fun rowInput(
        row: OpeningCsvRow,
        byCode: Map<String, GlAccount>,
        branchIds: Map<String, UUID>,
    ): OpeningLineInput =
        OpeningLineInput(
            lineNumber = row.row,
            accountId = byCode[row.accountCode]?.id,
            branchId = row.branchCode?.let(branchIds::get),
            branchUnresolved = row.branchCode != null && branchIds[row.branchCode] == null,
            side = row.side,
            amount = row.amount,
            currencyCode = row.currency,
            exchangeRate = row.exchangeRate,
            subledgerItemCount = row.subledgerItemCount,
        )

    private fun reread(
        context: AccountingContext,
        batchId: UUID,
    ): OpeningBatch =
        checkNotNull(batches.find(context.organisationId, batchId)) { "a locked batch is found" }

    private fun businessDate(organisationId: UUID): LocalDate =
        businessDates.currentBusinessDate(organisationId)?.businessDate
            ?: throw ConflictException(
                code = PostingErrorCodes.BUSINESS_DATE_UNAVAILABLE,
                safeDetail = "The organisation has no business date yet.",
            )

    /** The opening date must lie strictly before the business date (ADR 0061 A8). */
    private fun requireBefore(
        date: LocalDate,
        business: LocalDate,
    ) {
        if (!date.isBefore(business)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.OPENING_DATE_NOT_BEFORE_BUSINESS_DATE,
                safeDetail = "The opening date must be before the business date.",
            )
        }
    }

    private fun functionalCurrency(organisationId: UUID): String =
        tenants.functionalCurrencyOf(organisationId)
            ?: throw ConflictException(
                code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                safeDetail = "The organisation has no functional currency.",
            )

    /** A journal other than an opening exists: the tenant has begun trading (ADR 0061 A8). */
    private fun requireNoTradingYet(organisationId: UUID) {
        if (journals.existsOutsideOpenings(organisationId)) {
            throw ConflictException(
                code = PostingErrorCodes.OPENING_AFTER_FIRST_JOURNAL,
                safeDetail = "The tenant has posted a journal that is not an opening.",
            )
        }
    }

    private fun notTheMaker() =
        ForbiddenOperationException(
            code = PostingErrorCodes.OPENING_BATCH_NOT_THE_MAKER,
            safeDetail = "Only the maker of an opening batch may change, submit or withdraw it.",
        )

    private fun invalid(
        code: String,
        problems: List<Pair<Int, String>>,
    ) = InvalidOperationException(
        code = code,
        safeDetail = OpeningProblemDetail.of(problems),
    )

    private fun descriptionTooLong(): ApplicationException =
        AccountingControls.reasonTooLong(PostingErrorCodes.OPENING_DESCRIPTION_TOO_LONG)

    private fun reasonTooLong(): ApplicationException = AccountingControls.reasonTooLong()

    private fun normalised(text: String?): String? = text?.trim()?.ifBlank { null }

    private fun attempt(
        context: AccountingContext,
        action: String,
        batchId: UUID?,
    ) = ControlAttempt(
        actorId = context.actorId,
        organisationId = context.organisationId,
        action = action,
        resourceType = RESOURCE_TYPE,
        resourceId = batchId,
    )

    /**
     * Records the act with its state and the date it concerns, never the description, the reason
     * or a cell (#366).
     */
    private fun audit(
        context: AccountingContext,
        action: String,
        batch: OpeningBatch,
        severity: AuditSeverity,
        extra: Map<String, Any?> = emptyMap(),
    ) {
        auditService.record(
            AccountingAuditCommands.success(
                actorId = context.actorId,
                organisationId = context.organisationId,
                action = action,
                resourceType = RESOURCE_TYPE,
                resourceId = batch.id,
                severity = severity,
                facts =
                    mapOf(
                        AccountingAuditCommands.STATUS to batch.status.name,
                        AccountingAuditCommands.POSTING_DATE to batch.openingDate.toString(),
                    ) + extra,
            ),
        )
    }

    private companion object {
        const val RESOURCE_TYPE = "OPENING_BALANCE_BATCH"
    }
}
