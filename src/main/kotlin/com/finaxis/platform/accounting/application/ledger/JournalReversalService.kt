package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.AccountingAuditCommands
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.AuthorityLimitGuard
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.observability.PostingEntryKind
import com.finaxis.platform.accounting.application.observability.RejectionReason
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.ReversePostingCommand
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.authority.AuthorityOperationClass
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Reversal: the only correction of posted financial history (ADR 0020, `INV-6`).
 *
 * A reversal is a **new** journal with `entry_type = 'REVERSAL'`, its lines mirroring the
 * original's with the side flipped and the same positive amounts, linked by
 * `reverses_journal_entry_id`. The original is never touched; *"has this been reversed"* is
 * derived from the link. Negative-amount storno is not used, because a reversed 1,000 debit must
 * appear as 1,000 of debit turnover and 1,000 of credit turnover, not as zero.
 *
 * It goes through the same [PostingEngine] as every other journal, so the period lock, the
 * account eligibility check, the balance check, the idempotency claim, the gapless number and the
 * verification read all apply unchanged. What this service adds is the controls a reversal needs
 * over an ordinary posting, in this order: the caller's claimed context reconciled against the
 * ambient one; the `CRITICAL` permission; a mandatory, bounded reason; the per-journal
 * serialisation lock; the original exists and is not itself a reversal, decided **under** that
 * lock; the caller is operating in the branch the original was booked to; separation of duties
 * against the actor who posted the original; a posting date no earlier than the original's
 * (#357); and, still under the lock, an original already reversed answers a retry of that same
 * reversal with its receipt (audited `journal.reverse_replayed` when the retrying actor is not the
 * one who made it, #405) and any other reversal with `journal_already_reversed` (PST-20). A
 * reversal may name an account deactivated since the
 * original was posted - the engine holds a `REVERSAL` to
 * [com.finaxis.platform.accounting.application.GlAccountPostingPolicy.requireReversible] rather
 * than to `requirePostable` - because otherwise deactivating an account would make every error
 * booked to it uncorrectable.
 *
 * **The context is reconciled first, before the permission check and before any journal is read.**
 * [PostingService] is a cross-module port and its command context is not a trust boundary, so a
 * caller could otherwise name another tenant and learn from the difference between
 * `journal_not_found`, `journal_already_reversed` and `reversal_not_reversible` whether a journal
 * exists in it. The engine reconciles again when it posts; this is the earlier check that keeps the
 * refusals from being an oracle.
 *
 * **A reversal is booked to the branch the original was booked to, never the caller's.** The
 * mirrored legs must land in the ledger the original moved, or the two cancel tenant-wide while
 * leaving both branches wrong. The branch is therefore taken from `journal_entry.branch_id` rather
 * than from the command, and a caller whose active branch is a different one is refused rather
 * than silently re-attributed: you reverse where the journal was posted.
 *
 * **The reversing actor must not be the actor who posted the original.** `INV-10` asks for a
 * checker who is not the maker on a privileged operation, and the catalogue has no
 * `journal.reverse_request` code to build a submit/approve pair from - so, as the fiscal-period and
 * GL-account services do, the maker is resolved from the record itself: `journal_entry.created_by`,
 * and for a manual journal also the draft's maker (#364). A teller who mis-keys a deposit has it
 * reversed by a supervisor, which is the control most SACCO procedures already require. A
 * reversal request/approve pair (#43) is deliberately deferred: the reverser is a second person
 * against both the poster and the preparer, which closes the one-actor path PST-15 found, and the
 * pair needs a catalogue code and a pending state that are #43's to design.
 *
 * **A posting across branches reverses as one group (#519, ADR 0061 B2).** The named journal's
 * request is read and its primary (the journal the request's source reference names) is locked:
 * every journal of the request is reversed in its own branch, or none is. A new group reversal
 * needs `journal.post_inter_branch` in the primary's branch, checked for a new reversal only; a
 * reversal already made is answered by its replay whatever the actor holds now.
 *
 * **A reversal cannot be reversed.** Undoing a reversal is a fresh posting that names the
 * original's request in `corrects_posting_request_id`, which keeps *"has this journal been
 * reversed"* a one-index answer and the correction lineage on the mutable request.
 *
 * **Serialisation is an advisory lock, not a row lock.** `SELECT … FOR UPDATE` on `journal_entry`
 * needs the `UPDATE` privilege issue #54 revokes, so the race between two reversals is decided by
 * `pg_advisory_xact_lock` on the original's id, with `uq_journal_entry_reversal_once` as the
 * backstop that makes the second write impossible even if the lock were bypassed.
 */
@Service
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class JournalReversalService(
    private val engine: PostingEngine,
    private val contextLookup: AccountingContextLookup,
    private val journals: JournalReadStore,
    private val locks: JournalReversalLock,
    private val permissions: AccountingPermissionGuard,
    private val auditService: AuditService,
    private val preparers: ManualJournalPreparerLookup,
    private val controls: AccountingControls,
    private val authority: AuthorityLimitGuard,
    private val telemetry: AccountingTelemetry = AccountingTelemetry.disabled(),
) {
    /**
     * Reverses the named journal with an equal-and-opposite one; see the class KDoc.
     *
     * `MANDATORY`, because the transaction this runs in must be the `SERIALIZABLE` one that
     * [com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary] opened.
     * Declaring an isolation here instead would be dropped silently the moment this method joined
     * someone else's transaction; `MANDATORY` turns "the boundary was actually used" from a
     * convention a reader has to trust into an `IllegalTransactionStateException` at the first call
     * that bypasses it.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun reverse(command: ReversePostingCommand): PostingReceipt {
        val ambient = reconcileContext(command.context)
        val organisationId = command.context.organisationId
        permissions.requireTenantPermission(
            command.context.actorId,
            organisationId,
            AccountingPermissions.JOURNAL_REVERSE,
        )
        val attempt =
            ControlAttempt(
                actorId = command.context.actorId,
                organisationId = organisationId,
                action = AccountingAuditActions.JOURNAL_REVERSE,
                resourceType = RESOURCE_TYPE_JOURNAL_ENTRY,
                resourceId = command.originalJournalEntryId,
            )
        controls.requireAccountableActor(attempt)
        requireReason(command, attempt)

        // The group is read before the lock: a journal is immutable and a request's journals are
        // written together, so the group named here cannot change under the lock (#519, Task 5).
        val named = requireJournal(organisationId, command.originalJournalEntryId)
        val group = journals.findJournalEntriesForRequest(organisationId, named.postingRequestId)
        // Every reversal of a group is serialised and reached through its primary: the journal the
        // request's source reference names, which is first in entry-number order.
        val primary = group.first()
        locks.lockForReversal(organisationId, primary.id)
        val original =
            refusedBeforeEngine {
                val journal = requireReversible(organisationId, primary.id)
                requireDifferentActorFromTheMakers(journal, attempt)
                requireNotDatedBeforeOriginal(journal, command.dates.postingDate)
                journal
            }
        // The branch is judged before the limit, so a wrong-branch session gets the plain mismatch.
        val reversalContext = reversalContextFor(command.context, ambient, original)
        requireWithinReversalLimit(attempt, original, group)
        val request = reversalRequest(reversalContext, command, original, group)
        val existing = journals.findReversalOf(organisationId, original.id)
        if (existing != null) {
            return replayReversal(request).also { receipt ->
                if (existing.postedBy != command.context.actorId) {
                    recordReplayByAnotherActor(command, reversalContext, original.id, receipt)
                }
            }
        }
        // The primary is not reversed, so any reversal among the group is a counterpart's: a group
        // is reversed whole or not at all, and a partial one is never written.
        requireNewGroupReversal(command.context.actorId, organisationId, original, group)

        val legs = mirroredLegsOf(organisationId, original, group)
        val receipt =
            engine.post(request) { dates ->
                // The resolved date, for the one case the check above cannot see: an omitted date
                // defaults to the business date, which never precedes a journal already posted -
                // so this cannot fire, and says so rather than trusting it.
                requireNotDatedBeforeOriginal(original, dates.postingDate)
                ResolvedLegs(legs, postingRuleVersionId = null)
            }

        recordAudit(command, reversalContext, original.id, receipt)
        return receipt
    }

    /**
     * The mirrored lines of every journal in [group], the primary's first: each keeps the branch
     * of its journal, and the primary's are on the origin (null), so the engine splits them back
     * into the same journals with no balancing line of their own.
     */
    private fun mirroredLegsOf(
        organisationId: UUID,
        primary: JournalEntryView,
        group: List<JournalEntryView>,
    ): List<PostingLeg> {
        val lines = journals.findJournalLinesForEntries(organisationId, group.map { it.id })
        return group.flatMap { journal ->
            val branch = if (journal.id == primary.id) null else journal.branchId
            lines[journal.id].orEmpty().map { mirror(it, branch) }
        }
    }

    /**
     * The named journal, found in this tenant. Read before the lock to learn its group; the
     * refusal is the same as under the lock, because a journal that is not in the tenant is the
     * same answer whenever it is asked.
     */
    private fun requireJournal(
        organisationId: UUID,
        journalEntryId: UUID,
    ): JournalEntryView =
        journals.findJournalEntry(organisationId, journalEntryId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.JOURNAL_NOT_FOUND,
                safeDetail = "The journal entry does not exist.",
            )

    /**
     * The checks only a new group reversal needs, after the replay branch (ADR 0061 B2).
     *
     * A reversal that finds any journal of the group already reversed is refused, not partial.
     * Then, for a group of more than one journal, `journal.post_inter_branch` in the primary's
     * branch: the authority to post into each branch the group reverses. Checked for a new
     * reversal only, like a posting, so a faithful retry of a committed one is answered by its
     * replay whatever the actor holds now. A single journal needs no more than `journal.reverse`.
     */
    private fun requireNewGroupReversal(
        actorId: UUID,
        organisationId: UUID,
        original: JournalEntryView,
        group: List<JournalEntryView>,
    ) {
        if (journals.findReversalIds(organisationId, group.map { it.id }).isNotEmpty()) {
            throw alreadyReversed()
        }
        if (group.size <= 1) {
            return
        }
        permissions.requireBranchPermission(
            actorId = actorId,
            organisationId = organisationId,
            branchId = checkNotNull(original.branchId) { "a group across branches has a branch" },
            permissionCode = AccountingPermissions.JOURNAL_POST_INTER_BRANCH,
        )
    }

    /** The reversal's request: its identity is the primary's; each counterpart names its own. */
    private fun reversalRequest(
        context: AccountingContext,
        command: ReversePostingCommand,
        original: JournalEntryView,
        group: List<JournalEntryView>,
    ) = LedgerPostingRequest(
        context = context,
        source = reversalSource(original.id),
        eventCode = REVERSAL_EVENT,
        entryType = JournalEntryType.REVERSAL,
        dates = command.dates,
        narrative = command.reason,
        reversesJournalEntryId = original.id,
        reversesRevaluation = original.entryType == JournalEntryType.REVALUATION,
        counterpartReversals = counterpartReversalsOf(group),
    )

    /**
     * Runs the checks that refuse a reversal before [PostingEngine.post] is called, and counts a
     * refusal mapped to [RejectionReason.REVERSAL_REFUSED] once. The engine counts every refusal it
     * raises itself, so only what is thrown out here is recorded here (ADR 0052); the exception is
     * rethrown as the same instance.
     */
    private fun <T> refusedBeforeEngine(check: () -> T): T =
        try {
            check()
        } catch (refusal: ApplicationException) {
            if (RejectionReason.of(refusal.code) == RejectionReason.REVERSAL_REFUSED) {
                telemetry.refused(PostingEntryKind.REVERSAL, RejectionReason.REVERSAL_REFUSED)
            }
            throw refusal
        }

    /**
     * Answers a reversal of an already-reversed journal (PST-20, #398): the original receipt, with
     * `replayed = true`, when this is the same reversal, and `journal_already_reversed` when it is
     * another one.
     *
     * "The same" is the engine's own rule for every posting (ADR 0023): the reversal's source
     * reference derives from the original journal, so the engine's claim finds the reversal's
     * request, and its fingerprint over the asserted inputs (the dates as the caller gave them,
     * the branch, the lineage; never the reason, which is narrative) decides between a replay and
     * a conflicting reuse, which is reported as the reversal-specific refusal it is. Every control
     * above has already run under the advisory lock, so a retry is held to exactly what the
     * original was; the leg provider is never asked for legs on a replay, and refuses if it is,
     * because a reversal that exists under another key is not one this call may add to. Nothing is
     * written to the ledger. A retry by the actor who made the reversal (a lost response) adds no
     * audit row: the reversal's row was recorded when it was made. A replay by **another**
     * permitted actor adds one, [recordReplayByAnotherActor] (#405), so a second person who asked
     * for the same reversal is on the record rather than invisible.
     */
    private fun replayReversal(request: LedgerPostingRequest): PostingReceipt =
        try {
            engine.post(request) { throw alreadyReversed() }
        } catch (conflict: ConflictException) {
            if (conflict.code != PostingErrorCodes.POSTING_REQUEST_CONFLICT) throw conflict
            throw alreadyReversed()
        }

    /**
     * A reason is mandatory, and bounded by what the ledger can store.
     *
     * The reason becomes `posting_request.narrative` and `journal_entry.narrative`, both capped at
     * [AccountingControls.MAX_REASON_LENGTH] characters by `V7`. Checking it here means an
     * over-long reason is a named, audited application failure rather than a constraint violation
     * surfacing as a data-access exception.
     */
    private fun requireReason(
        command: ReversePostingCommand,
        attempt: ControlAttempt,
    ) {
        controls.requireReason(
            attempt,
            command.reason,
            failure = {
                InvalidOperationException(
                    code = PostingErrorCodes.REVERSAL_REASON_REQUIRED,
                    safeDetail = "A reversal requires a reason.",
                )
            },
            tooLong = {
                AccountingControls.reasonTooLong(PostingErrorCodes.REVERSAL_REASON_TOO_LONG)
            },
        )
    }

    /**
     * Reconciles the caller's claimed context against the ambient one and returns the ambient.
     *
     * Deliberately the first thing [reverse] does. The engine performs the same reconciliation when
     * it posts, but by then this service has already read the journal and could have answered with
     * a code that distinguishes another tenant's journals from nothing at all.
     */
    private fun reconcileContext(claimed: AccountingContext): AccountingContext {
        val ambient = contextLookup.require()
        val branchAgrees = claimed.branchId == null || claimed.branchId == ambient.branchId
        if (claimed.organisationId != ambient.organisationId ||
            claimed.actorId != ambient.actorId ||
            !branchAgrees
        ) {
            throw ForbiddenOperationException(
                code = PostingErrorCodes.CONTEXT_MISMATCH,
                safeDetail = "The posting context does not match the active request context.",
            )
        }
        return ambient
    }

    /**
     * The context the reversal posts under: the caller's, with the original's branch.
     *
     * A tenant-level original reverses at tenant level. A branch original reverses into that
     * branch, and only by a caller already operating in it - re-attributing the caller's branch
     * would leave the original's branch permanently out of balance, and silently accepting a
     * tenant-level caller would hide which branch the correction belongs to.
     */
    private fun reversalContextFor(
        claimed: AccountingContext,
        ambient: AccountingContext,
        original: JournalEntryView,
    ): AccountingContext {
        val branchId = original.branchId ?: return claimed.copy(branchId = null)
        if (ambient.branchId != branchId) {
            throw ForbiddenOperationException(
                code = PostingErrorCodes.REVERSAL_BRANCH_MISMATCH,
                safeDetail =
                    "A journal is reversed from the branch it was posted to; select that branch.",
            )
        }
        return claimed.copy(branchId = branchId)
    }

    /**
     * The original exists in this tenant and is not itself a reversal.
     *
     * Decided under the advisory lock, so a concurrent second reversal waits here and then finds
     * the first one's row rather than racing it to the unique index; whether it already has a
     * reversal is decided by [reverse] next, still under the lock.
     */
    private fun requireReversible(
        organisationId: UUID,
        primaryJournalEntryId: UUID,
    ): JournalEntryView {
        val original = requireJournal(organisationId, primaryJournalEntryId)
        requireNotAReversal(original)
        if (original.entryType == JournalEntryType.CLOSING) {
            throw InvalidOperationException(
                code = PostingErrorCodes.CLOSING_JOURNAL_NOT_REVERSIBLE,
                safeDetail =
                    "A year-end closing journal is not reversed; reopen the final period and " +
                        "close it again to clear what moved.",
            )
        }
        return original
    }

    /** A reversal is never reversed; a journal already reversed is answered by [replayReversal]. */
    private fun requireNotAReversal(original: JournalEntryView) {
        if (original.entryType == JournalEntryType.REVERSAL) {
            throw InvalidOperationException(
                code = PostingErrorCodes.REVERSAL_NOT_REVERSIBLE,
                safeDetail =
                    "A reversal cannot be reversed; post the correction afresh and name the " +
                        "original request it corrects.",
            )
        }
    }

    private fun alreadyReversed() =
        ConflictException(
            code = PostingErrorCodes.JOURNAL_ALREADY_REVERSED,
            safeDetail = "The journal entry has already been reversed.",
        )

    /**
     * The reverser's authority limit (ADR 0060 W5, #508): the functional debit total of the
     * group's largest journal, judged at the primary's branch under the advisory lock, before the
     * replay branch. For a single journal that is the journal itself, as it always was; a group
     * is one act, so its largest journal is the one a limit must cover.
     */
    private fun requireWithinReversalLimit(
        attempt: ControlAttempt,
        primary: JournalEntryView,
        group: List<JournalEntryView>,
    ) {
        val largest = group.maxBy { it.totalDebitFunctional }
        authority.requireWithinLimit(
            attempt.copy(branchId = primary.branchId),
            AuthorityOperationClass.JOURNAL_REVERSE,
            primary.branchId,
            largest.totalDebitFunctional,
            largest.functionalCurrencyCode,
        )
    }

    /**
     * A reversal is never dated before the journal it reverses (#357).
     *
     * On every day between the two dates the ledger would hold the correction without the error it
     * corrects: an as-of balance, a trial balance and the daily projection would all show the
     * account moved the wrong way on days nothing had happened yet. The same date is allowed - a
     * same-day reversal is the ordinary one. Checked here, before the engine, for an explicit date,
     * so the refusal precedes the break-glass gate a backdated date also meets and leaves no
     * break-glass audit row behind; checked again on the resolved date inside the leg provider.
     */
    private fun requireNotDatedBeforeOriginal(
        original: JournalEntryView,
        postingDate: LocalDate?,
    ) {
        if (postingDate != null && postingDate.isBefore(original.postingDate)) {
            throw InvalidOperationException(
                code = PostingErrorCodes.REVERSAL_DATE_BEFORE_ORIGINAL,
                safeDetail = "A reversal cannot be dated before the journal it reverses.",
            )
        }
    }

    /**
     * The reverser is neither the actor who posted the original nor, for a manual journal, the
     * maker who drafted it (PST-15, #364). A manual journal's `created_by` is its **approver** (the
     * engine stamps the posting actor), so without the second half the maker could reverse their
     * own approved journal alone. Decided under the advisory lock; a refusal is audited `DENIED`.
     */
    private fun requireDifferentActorFromTheMakers(
        original: JournalEntryView,
        attempt: ControlAttempt,
    ) {
        val preparer =
            if (original.entryType == JournalEntryType.MANUAL) {
                preparers.manualJournalMakerOf(attempt.organisationId, original.id)
            } else {
                null
            }
        controls.requireNotMaker(attempt, listOf(original.postedBy, preparer)) {
            ForbiddenOperationException(
                code = PostingErrorCodes.JOURNAL_SELF_REVERSAL,
                safeDetail = "The actor who posted or prepared a journal cannot reverse it.",
            )
        }
    }

    /**
     * The original line with its direction inverted, and with the module that owns its position.
     *
     * [PostingLeg.subledgerModule] is carried because a reversal is *requested* by accounting while
     * its legs move a **product module's** positions, and `journal_line.source_module` names the
     * owner of the position a line moved rather than the requester of the posting. Without it the
     * reversal's lines take `accounting` as their module, and the two halves of a reversed position
     * file under different keys of `idx_journal_line_subledger`: the sub-ledger drill-down returns
     * the original debit and not the credit that cancels it, while the control account's total
     * still agrees. That is the worse failure of the two, because it looks right in aggregate.
     *
     * The amount, the rate and the functional amount are all copied (ADR 0050 decision 9), so the
     * reversal negates the original exactly in both currencies, at the rate the original was posted
     * at rather than today's, and the engine settles it without recomputing the conversion.
     *
     * [branchId] is the journal's branch for a counterpart journal of a group, and null for the
     * primary's lines: null is the origin (R1), so the primary's legs keep the origin's branch.
     */
    private fun mirror(
        line: JournalLineView,
        branchId: UUID?,
    ) = PostingLeg(
        accountId = line.accountId,
        side =
            when (line.side) {
                PostingSide.DEBIT -> PostingSide.CREDIT
                PostingSide.CREDIT -> PostingSide.DEBIT
            },
        amount = MonetaryAmount(line.amount, line.currencyCode),
        narrative = line.narrative,
        subledgerReference = line.subledgerReference,
        subledgerModule = line.sourceModule.takeIf { line.subledgerReference != null },
        functionalPerUnitRate = line.exchangeRate,
        functionalAmount = line.functionalAmount,
        branchId = branchId,
    )

    /**
     * Records the reversal in the same transaction as the journal, so the audit and the ledger
     * stand or fall together. The metadata carries both ids so an auditor can walk from either
     * journal to the other without joining the ledger.
     *
     * The reason is not copied (#366): it is free text, and it is already the reversal journal's
     * narrative, which `journal.view` gates, while the audit row is read by every `audit.view`
     * holder and kept for seven years. The row says only how long it was.
     */
    private fun recordAudit(
        command: ReversePostingCommand,
        reversalContext: AccountingContext,
        originalId: UUID,
        receipt: PostingReceipt,
    ) {
        auditService.record(
            AccountingAuditCommands.success(
                actorId = command.context.actorId,
                organisationId = command.context.organisationId,
                branchId = reversalContext.branchId,
                action = AccountingAuditActions.JOURNAL_REVERSE,
                resourceType = RESOURCE_TYPE_JOURNAL_ENTRY,
                resourceId = originalId,
                severity = AuditSeverity.CRITICAL,
                facts =
                    AccountingAuditCommands.reasonLength(command.reason) +
                        mapOf(
                            AccountingAuditCommands.REVERSAL_JOURNAL_ENTRY_ID to
                                receipt.journalEntryId.toString(),
                            AccountingAuditCommands.REVERSAL_ENTRY_NUMBER to
                                receipt.journalReference,
                            AccountingAuditCommands.POSTING_DATE to
                                command.dates.postingDate?.toString(),
                        ) +
                        journalsPostedFact(receipt),
            ),
        )
    }

    /**
     * Records that [command]'s actor asked for a reversal another actor had already made, and was
     * answered with that reversal's receipt (#405). The original reverser is the reversal
     * journal's `created_by` (`JournalEntryView.postedBy`), which the reversal itself stamped; the
     * row names the reversal journal, so an auditor walks from it to the original `journal.reverse`
     * row and its actor.
     *
     * `HIGH`, one step below the reversal's `CRITICAL`: the request moved nothing, but it is a
     * second person exercising `journal.reverse` on a journal, which is what an auditor reviewing
     * that journal needs to see. Identifiers and enumerations only, like the reversal's row; the
     * reason is not copied and its length is (#366). Written through the same [AuditService] as
     * the reversal's row, in the caller's transaction, so it commits or rolls back with it.
     */
    private fun recordReplayByAnotherActor(
        command: ReversePostingCommand,
        reversalContext: AccountingContext,
        originalId: UUID,
        receipt: PostingReceipt,
    ) {
        auditService.record(
            AccountingAuditCommands.success(
                actorId = command.context.actorId,
                organisationId = command.context.organisationId,
                branchId = reversalContext.branchId,
                action = AccountingAuditActions.JOURNAL_REVERSE_REPLAYED,
                resourceType = RESOURCE_TYPE_JOURNAL_ENTRY,
                resourceId = originalId,
                severity = AuditSeverity.HIGH,
                facts =
                    AccountingAuditCommands.reasonLength(command.reason) +
                        mapOf(
                            AccountingAuditCommands.REVERSAL_JOURNAL_ENTRY_ID to
                                receipt.journalEntryId.toString(),
                            AccountingAuditCommands.REVERSAL_ENTRY_NUMBER to
                                receipt.journalReference,
                            AccountingAuditCommands.POSTING_DATE to
                                command.dates.postingDate?.toString(),
                        ),
            ),
        )
    }

    private companion object {
        const val RESOURCE_TYPE_JOURNAL_ENTRY = "JOURNAL_ENTRY"
        const val REVERSAL_EVENT = "JOURNAL_REVERSAL"
        const val REVERSAL_SOURCE_MODULE = AccountingSourceReference.ACCOUNTING_MODULE
        const val REVERSAL_SOURCE_TYPE = "JOURNAL_REVERSAL"

        /**
         * The reversal's own durable identity is the journal it reverses: there can only ever be
         * one, so `uq_posting_request_source` backs `uq_journal_entry_reversal_once` up at the
         * request level as well.
         */
        fun reversalSource(originalJournalEntryId: UUID) =
            AccountingSourceReference(
                sourceModule = REVERSAL_SOURCE_MODULE,
                sourceType = REVERSAL_SOURCE_TYPE,
                sourceId = originalJournalEntryId,
                idempotencyKey = "reversal:$originalJournalEntryId",
            )
    }
}

/**
 * The branch of each journal of a group other than the primary, mapped to that journal: the
 * engine's `counterpartReversals`, which names the journal each branch's journal reverses (R4 of
 * #519). A group is one journal per branch, so the keys are distinct; the primary comes first.
 */
private fun counterpartReversalsOf(group: List<JournalEntryView>): Map<UUID, UUID> =
    group.drop(1).associate { journal ->
        checkNotNull(journal.branchId) { "a counterpart journal of a group has a branch" } to
            journal.id
    }

/**
 * The count of journals a group reversal wrote, when it wrote more than one (#519, Task 5). A
 * single-journal reversal's audit row is unchanged, so nothing about it moves.
 */
private fun journalsPostedFact(receipt: PostingReceipt): Map<String, Any?> =
    if (receipt.journals.size > 1) {
        mapOf(AccountingAuditCommands.JOURNALS_POSTED to receipt.journals.size)
    } else {
        emptyMap()
    }

/**
 * Serialises reversals of one journal.
 *
 * Declared in the application layer and implemented over a PostgreSQL transaction advisory lock,
 * because a row lock on the immutable `journal_entry` is unavailable under the target privilege
 * model. Held for the remainder of the caller's transaction and released at commit or rollback.
 */
fun interface JournalReversalLock {
    /** Blocks until no other transaction is reversing [journalEntryId] in [organisationId]. */
    fun lockForReversal(
        organisationId: UUID,
        journalEntryId: UUID,
    )
}

/**
 * Who drafted the manual journal a posted journal came from (#364).
 *
 * A manual journal is posted by its **approver**, so `journal_entry.created_by` names the checker;
 * the reversal control also needs the maker, which only the draft (`manual_journal.created_by`,
 * found by its `journal_entry_id`) records. Implemented by the manual-journal store.
 */
fun interface ManualJournalPreparerLookup {
    /** The maker of the manual journal that produced [journalEntryId], or null when none did. */
    fun manualJournalMakerOf(
        organisationId: UUID,
        journalEntryId: UUID,
    ): UUID?
}
