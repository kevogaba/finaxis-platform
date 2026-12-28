package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.FunctionalCurrencyLock
import com.finaxis.platform.accounting.application.GlAccountPostingPolicy
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.PostingPeriodResolver
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.ResolvedPostingPeriod
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.observability.IntegrityCheck
import com.finaxis.platform.accounting.application.observability.PostingEntryKind
import com.finaxis.platform.accounting.application.observability.PostingStage
import com.finaxis.platform.accounting.application.port.outbound.AccountingContextLookup
import com.finaxis.platform.accounting.application.port.outbound.PostingMetadataLookup
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.ReceiptJournal
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingDates
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingDateRequest
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingRequestStatus
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.persistence.UuidLockOrder
import org.springframework.dao.DuplicateKeyException
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Everything the engine needs to record one journal, with the legs still to be supplied.
 *
 * [context] is what the caller claims; the engine reconciles it against the ambient request context
 * and refuses a mismatch, so a caller cannot name another tenant. [source] is the durable lineage
 * and idempotency identity. The legs are not a field but a [LegProvider], because a rule-resolved
 * posting cannot know its legs until the posting date - and therefore the rule version in force -
 * has been resolved, which the engine does, and only for a genuinely new posting (see
 * [PostingEngine.post]). [financialFacts] is what lets the idempotency fingerprint discriminate on
 * amount even though the legs cannot be resolved before the claim: the caller's own asserted
 * amounts, known before any rule ever runs. Empty for reversal and manual journals, whose source
 * reference already derives from an immutable record and so can never legitimately name two
 * different amounts (see [PostingFingerprint]). [productClass] is likewise a selector dimension the
 * fingerprint must see: it can route the same event code to a different posting rule
 * ([com.finaxis.platform.accounting.domain.PostingRuleSelector]), so two requests differing only in
 * it are not the same posting even when every financial fact matches.
 */
data class LedgerPostingRequest(
    val context: AccountingContext,
    val source: AccountingSourceReference,
    val eventCode: String,
    val entryType: JournalEntryType,
    val dates: PostingDateRequest = PostingDateRequest(),
    val narrative: String? = null,
    val reversesJournalEntryId: UUID? = null,
    val correctsPostingRequestId: UUID? = null,
    val reversesRevaluation: Boolean = false,
    val financialFacts: List<FinancialFact> = emptyList(),
    val productClass: String? = null,
    /** The account mapping set a role leg resolves through (#518); null when none is named. */
    val mappingSetId: UUID? = null,
    /**
     * For a group reversal (#519, Task 5): the branch of each journal the group reverses other than
     * the primary, mapped to that journal. Not hashed: the primary's source reference determines
     * it.
     */
    val counterpartReversals: Map<UUID, UUID> = emptyMap(),
    /**
     * The branches an accounting-owned posting writes to (`V71`, #520): the opening batch names the
     * branches it opens, so the split can cut their journals although no fact names them. Not
     * hashed: the legs are not hashed either, and the source is unique to the batch.
     */
    val counterpartBranchIds: Set<UUID> = emptySet(),
    /**
     * Whether this is the reversal of an opening (`V71`, #520). It waives, for a `REVERSAL` alone,
     * the backdate break-glass and the session-branch match, as a revaluation's own reversal does;
     * the service that reverses an opening batch checks `opening_balance.reverse` itself.
     */
    val reversesOpening: Boolean = false,
) {
    init {
        require(!reversesOpening || entryType == JournalEntryType.REVERSAL) {
            "only the reversal of an opening waives the session checks"
        }
    }
}

/**
 * Supplies the legs once the accounting dates are known.
 *
 * The public posting service wraps the posting-rule resolver here; reversal and manual journals
 * wrap an already explicit set of legs. The engine does not know which, and - since issue #89 -
 * does not call this at all for a request that turns out to replay one already posted.
 */
fun interface LegProvider {
    /** Returns the legs to record for a posting whose dates resolved to [dates]. */
    fun legsFor(dates: AccountingDates): ResolvedLegs
}

// Constructor injection of collaborators; splitting the class is a separate design change.

/**
 * The single synchronous path that turns resolved legs into an immutable, balanced journal.
 *
 * Module-internal: product modules reach it only through
 * [com.finaxis.platform.accounting.application.posting.PostingService]; reversal (#43) and manual
 * journals (#48) are accounting-owned callers. That is what "the same PostingEngine" means
 * mechanically - there is exactly one place a `journal_entry` row is created.
 *
 * It runs inside the **caller's** transaction and requires one to be active. The source
 * mutation, the product sub-ledger effect and the journal therefore commit or roll back together
 * (`INV-12`); nothing here uses a broker, a background job or `REQUIRES_NEW`.
 *
 * **The claim comes first, before anything that can drift.** [post] reconciles the caller's
 * context, validates a correction's target (if any) exists and has been reversed - immutable,
 * append-only facts that can only ever go from false to true, never back, so checking them is
 * never what breaks a replay - derives the accounting dates the claim row records, computes the
 * idempotency fingerprint from the caller's own inputs, its *asserted* dates included and never
 * the derived ones (#357), and claims `(organisation, source_module, source_reference)`, all before
 * it asks whether the business day is open, whether the fiscal period is open, whether the
 * organisation or branch may currently post, what the legs are, or whether the accounts they
 * reference are eligible. A
 * faithful retry of an already committed posting is answered by [replay] from that claim alone: it
 * never re-enters any of that validation, so a period that has since closed, an account that has
 * since been deactivated, a posting rule that has since changed, a tenant that has since been
 * suspended, a business date that has since advanced, or a close-of-business that has since started
 * can never turn a successful retry into a spurious failure (see
 * `docs/adr/0023-posting-idempotency-and-account-locking.md`). Only a request the claim finds
 * genuinely new - [postNew] - runs the state that *can* drift, in this order: the tenant's
 * functional-currency lock, taken shared and first so that a tenant's very first posting cannot
 * interleave with a change to the currency it is denominated in; a locking re-read of the
 * organisation row, which is what stops this posting acting on a currency another transaction has
 * already replaced; tenant and branch postability, the branch read under a shared row lock as the
 * organisation is (#357); the period lock, which takes the shared lock issue #35 requires before
 * the legs are resolved, because the rule version depends on the posting date; a lock on every
 * distinct account the legs reference, in ascending id order, which is what closes the
 * account-eligibility race from the posting side (`docs/adr/0023-...`); and the in-memory
 * eligibility pass over the legs - currency, account postability and the balance - which is
 * [PostingLegsPolicy], shared verbatim with the administrator's dry run so the two cannot disagree
 * (issue #95). The verification
 * read happens after the lines, before return, because a row-level `CHECK` cannot sum children.
 *
 * **Lock ordering**, stated once because a new flow has to be checked against it. A posting
 * acquires: the tenant-currency advisory lock (shared), the `organisation` row (`FOR SHARE`), the
 * caller's `branch` row (`FOR SHARE`, #357), then one of two mutually exclusive classes: the
 * `business_date` row (`FOR SHARE`) for a current-dated posting, or the `iam` grant rows
 * (`FOR SHARE`: the membership, then the permission and role rows the break-glass check reads) for
 * a backdated one; then the covering `accounting_fiscal_period` row (`FOR SHARE`), every
 * `gl_account` row the legs name (`FOR SHARE`, ascending id; the tenant's `FX_REALISED` account
 * joins that set when a leg settles at carrying value, ADR 0058, so no lock is added after it),
 * and finally the tenant's
 * `reference_sequence` row, which the gapless allocator updates. The numbered chain, with the locks
 * taken before the engine (the reversal advisory lock or the `manual_journal` row, then the
 * `posting_request` row of the claim), is in
 * `docs/adr/0026-real-time-gates-on-the-serializable-posting-path.md`. No cycle is introduced by
 * the organisation row, and the reason is worth writing down rather than assuming: nothing that
 * takes the tenant-currency advisory lock ever locks the organisation row exclusively. No
 * production path takes the currency advisory lock exclusively today: the `base_currency` setting
 * that once did is a read-only mirror that lifecycle refuses to write, and the only writer of
 * `organisation.base_currency_code` is the draft amendment, which refuses any organisation that is
 * not `DRAFT` and so can never overlap a posting at all.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class PostingEngine(
    private val contextLookup: AccountingContextLookup,
    private val metadata: PostingMetadataLookup,
    private val tenants: AccountingTenantLookup,
    private val currency: FunctionalCurrencyLock,
    private val periods: PostingPeriodResolver,
    private val accounts: GlAccountStore,
    private val journals: JournalStore,
    private val journalReads: JournalReadStore,
    private val numbers: JournalNumberAllocator,
    private val clock: Clock,
    private val snapshots: SnapshotIsolationGuard,
    private val rateChecks: DeclaredRateChecks,
    private val interBranch: InterBranchGate,
    private val telemetry: AccountingTelemetry = AccountingTelemetry.disabled(),
    private val carrying: SettlementCarryingReader = NoSettlementCarrying,
) {
    /**
     * Records one journal for [request] with the legs [legs] supplies, or records nothing.
     *
     * Returns the existing receipt when the same source reference was already posted with the same
     * fingerprint, so a retry after a lost response is a no-op rather than a duplicate (`INV-7`).
     * The whole call is one [AccountingTelemetry.posting] and each phase one stage observation;
     * the telemetry only wraps existing statements and never changes their order (ADR 0052).
     */
    fun post(
        submitted: LedgerPostingRequest,
        legs: LegProvider,
    ): PostingReceipt =
        telemetry.posting(kindOf(submitted.entryType)) {
            requireActiveTransaction()
            // An explicit origin is the origin (R1): normalised before anything is hashed or
            // claimed.
            val request = InterBranchSplit.normalise(submitted)
            // Second statement, and before the claim, for three reasons. The claim's
            // `ON CONFLICT DO NOTHING` is itself a statement whose semantics change with the
            // isolation level, so guarding after it would guard a decision already taken under
            // unknown rules. After the claim, whether a misconfigured caller is refused would
            // depend on whether this request happens to be a replay, and a misconfiguration that
            // fails the first time and succeeds on every retry is the worst signal available. And
            // because this engine always runs inside the caller's transaction - `MANDATORY` on the
            // public service - the transaction being judged is the *caller's*, the one holding the
            // source mutation that must commit with the journal or not at all (`INV-12`), so it has
            // to be judged before this method writes anything into it. Do not move this call later
            // as an optimisation: at `REPEATABLE READ` and above the guard's own `current_setting`
            // read pins the transaction snapshot, and moving it changes what every read after it
            // sees.
            snapshots.requireStableSnapshot(RequiredSnapshotIsolation.SERIALIZABLE, "A posting")
            val validated =
                telemetry.stage(PostingStage.VALIDATE) {
                    val context = reconcileContext(request)
                    requireAccountingOnlyType(request)
                    // Before the claim (PST-18): a value its column cannot store is a named 400
                    // here, where it used to fail the claim's insert or the header's as a 500.
                    // Pure, and a request that broke a bound never posted, so no replay can be
                    // refused by it.
                    PostingRequestBounds.requireRequest(request)
                    // The structural half of the inter-branch rules, before the claim (ADR 0061
                    // B2).
                    val counterparts = InterBranchSplit.counterparts(request)
                    interBranch.admit(request, context, counterparts)
                    requireValidCorrectionTarget(context.organisationId, request)
                    requireNamedMappingSetExists(context.organisationId, request.mappingSetId)
                    val dates = periods.resolveDates(context.organisationId, request.dates)
                    val functionalCurrency = requireFunctionalCurrency(context.organisationId)
                    val fingerprint =
                        PostingFingerprint.of(
                            request,
                            context.branchId,
                            functionalCurrency,
                        )
                    ValidatedPosting(context, dates, functionalCurrency, fingerprint, counterparts)
                }

            val claim =
                claim(
                    newRequest(
                        request,
                        validated.context,
                        validated.dates,
                        validated.functionalCurrency,
                        validated.fingerprint,
                    ),
                )
            when (claim) {
                is PostingRequestClaim.Existing -> {
                    replay(validated.context, claim.request, validated.fingerprint)
                }

                is PostingRequestClaim.Claimed -> {
                    postNew(request, validated, legs, claim.postingRequestId)
                }
            }
        }

    /**
     * Validates and writes a genuinely new posting, now that this transaction alone holds the
     * source reference.
     *
     * Nothing here runs for a replay, and that is the point: a faithful retry of an already
     * committed posting must return its receipt even when the organisation or branch has since been
     * suspended, the fiscal period has since closed, an account has since been deactivated, or the
     * posting rule that resolved it has since changed. None of that is re-decided on a replay
     * because none of it is re-decided-able - the journal already exists. Everything checked here
     * is state that can move backward over time; [requireValidCorrectionTarget] is checked in
     * [post] instead, before the claim, precisely because it cannot.
     */
    private fun postNew(
        request: LedgerPostingRequest,
        validated: ValidatedPosting,
        legs: LegProvider,
        postingRequestId: UUID,
    ): PostingReceipt {
        val context = validated.context
        val dates = validated.dates
        val functionalCurrency = validated.functionalCurrency
        // The authority to post into another branch, checked for a new claim only (R-REVIEW): a
        // replay has returned above, so a revoked permission refuses a new source reference alone.
        interBranch.requirePermission(context, request.entryType, validated.counterparts)
        // First lock of the chain, and shared, so postings do not wait on each other. It is a
        // genuinely new posting that can be a tenant's first, and therefore the one a concurrent
        // base_currency change must not interleave with; a replay takes no lock here at all. The
        // locking re-read on the next line does not make this redundant - see
        // [requireFunctionalCurrencyUnchanged] for which half of the race each one closes.
        currency.lockForPosting(context.organisationId)
        requireFunctionalCurrencyUnchanged(context.organisationId, functionalCurrency)
        requireTenantPostable(context, request.entryType, validated.counterparts)
        val period =
            periods.lockAndValidate(
                context.organisationId,
                context.actorId,
                dates,
                request.source,
                // fx_revaluation.run authorises a revaluation journal into the period being
                // revalued (ADR 0055 decision 6), and the final period's close authorises its
                // year-end journals (ADR 0059 decision 4): neither needs journal.post_prior_period.
                priorPeriodAuthorisedByCaller = request.postsWithoutSessionChecks(),
            )
        val resolved = telemetry.stage(PostingStage.RESOLVE_RULES) { legs.legsFor(period.dates) }
        // Leg branches are normalised like the facts (R1), then held to the branches the request
        // checked before the claim (R2, R3).
        val resolvedLegs = InterBranchSplit.normaliseLegs(resolved.legs, context.branchId)
        requireLegBranches(request, validated.counterparts, resolvedLegs)
        // The FX_REALISED account joins the locked set only when a leg is flagged as a settlement
        // (ADR 0058 decision 4): resolved by an unlocked designation read here and re-validated
        // under the lock below, in the same ascending-id order as every other account.
        val realisedId = realisedAccountId(request, context.organisationId, resolvedLegs)
        // The INTER_BRANCH account joins the same set when the legs span branches (ADR 0061 A1).
        val interBranchId =
            interBranch.accountId(
                context.organisationId,
                request.entryType,
                resolvedLegs.mapTo(linkedSetOf()) { it.branchId },
            )
        val lockedAccounts =
            telemetry.stage(PostingStage.LOCK_ACCOUNTS) {
                lockAccounts(
                    context.organisationId,
                    resolvedLegs.map { it.accountId } + listOfNotNull(realisedId, interBranchId),
                )
            }
        interBranchId?.let { requireInterBranchAccount(lockedAccounts.getValue(it)) }
        // [lockAccounts] has already refused every account it could not read, so this map is total
        // over the legs and [PostingLegsPolicy]'s missing-account branch cannot fire here. That
        // branch exists for the dry run, which looks accounts up without locking them.
        // A reversal may take back lines from an account deactivated since; every other journal
        // needs each account ACTIVE and POSTABLE (#357). Only JournalReversalService posts a
        // REVERSAL, only ManualJournalService a MANUAL journal, whose lines' conversions are the
        // maker's declarations and are recomputed; the public port always posts STANDARD, whose
        // legs the posting rule converted from the facts' rates (ADR 0050 decision 4).
        val branchJournals =
            telemetry.stage(PostingStage.SETTLE) {
                val settled =
                    settle(
                        request,
                        validated,
                        resolvedLegs,
                        period.dates,
                        lockedAccounts,
                        realisedId,
                    )
                // One balanced journal per branch (ADR 0061 D3). The rounding bound was judged over
                // the whole request above, so no branch is judged alone.
                InterBranchSplit.split(settled, context.branchId, functionalCurrency, interBranchId)
            }

        return writeJournal(
            Prepared(
                request = request,
                context = context,
                period = period,
                branchJournals = branchJournals,
                functionalCurrency = functionalCurrency,
                postingRuleVersionId = resolved.postingRuleVersionId,
            ),
            postingRequestId,
        )
    }

    /**
     * R2 and R3 (#519): the resolved legs name only branches the request checked before the claim,
     * and a standard posting across branches has a leg in its own branch, without which it would
     * have no primary journal. A leg outside the checked set is a defect in the resolution, so it
     * is a `check`, not a refusal.
     */
    private fun requireLegBranches(
        request: LedgerPostingRequest,
        counterparts: Set<UUID>,
        legs: List<PostingLeg>,
    ) {
        val named = legs.mapNotNullTo(linkedSetOf()) { it.branchId }
        check(counterparts.containsAll(named)) {
            "a resolved leg names a branch the posting did not check before its claim"
        }
        // A rounding leg is in the origin but is not a leg of the origin's own facts (M9): a
        // request whose every fact is in another branch is refused, as an origin with no leg.
        interBranch.requireOriginLeg(request.entryType, legs)
    }

    /**
     * The locked `INTER_BRANCH` account, still the one that holds the designation and still able to
     * receive a line: what the unlocked read found may have been deactivated or redesignated since.
     */
    private fun requireInterBranchAccount(account: GlAccount) {
        GlAccountPostingPolicy.requirePostable(account)
        if (account.designation != GlAccountDesignation.INTER_BRANCH) {
            throw ConflictException(
                code = PostingErrorCodes.INTER_BRANCH_ACCOUNT_MISSING,
                safeDetail = "The organisation's inter-branch account changed; retry the posting.",
            )
        }
    }

    /**
     * Writes one header, its lines and their verification for every journal of a claimed request,
     * then marks the request posted. The first journal is the primary (#519, ADR 0061 D3).
     *
     * `posted_at` is truncated to microseconds before it is written or returned: that is the
     * precision `TIMESTAMPTZ` holds, so the receipt of the original posting and the receipt a
     * retry reads back from the database are the same value rather than differing in nanoseconds.
     */
    private fun writeJournal(
        prepared: Prepared,
        postingRequestId: UUID,
    ): PostingReceipt {
        val context = prepared.context
        val period = prepared.period
        val postedAt = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val written =
            prepared.branchJournals.mapIndexed { index, journal ->
                val entryNumber =
                    telemetry.stage(PostingStage.NUMBER_ALLOCATION) {
                        allocateNumber(context.organisationId)
                    }
                val journalEntryId =
                    telemetry.stage(PostingStage.WRITE_VERIFY) {
                        val id =
                            journals.insertJournalEntry(
                                newJournalEntry(
                                    prepared,
                                    journal,
                                    reversesFor(prepared, index),
                                    postingRequestId,
                                    entryNumber,
                                    postedAt,
                                ),
                            )
                        journals.insertJournalLines(newJournalLines(prepared, journal, id))
                        verifyHeaderAgainstLines(context.organisationId, id, prepared, journal)
                        id
                    }
                ReceiptJournal(journalEntryId, entryNumber, journal.branchId)
            }
        journals.markPosted(
            context.organisationId,
            postingRequestId,
            postedAt,
            prepared.postingRuleVersionId,
            context.actorId,
        )

        val primary = written.first()
        return PostingReceipt(
            postingRequestId = postingRequestId,
            journalEntryId = primary.journalEntryId,
            journalReference = primary.entryNumber.toString(),
            businessDate = period.dates.businessDate,
            postedAt = postedAt,
            lineCount = prepared.branchJournals.sumOf { it.settled.legs.size },
            replayed = false,
            journals = written,
        )
    }

    /**
     * The journal a header reverses (R4 of #519's group reversal): the request's own for the
     * primary, and for any other journal the one the request names for its branch. A standard
     * posting names none.
     */
    private fun reversesFor(
        prepared: Prepared,
        index: Int,
    ): UUID? {
        if (index == 0) {
            return prepared.request.reversesJournalEntryId
        }
        val branchId = prepared.branchJournals[index].branchId
        val reversed = prepared.request.counterpartReversals[branchId]
        check(reversed != null || prepared.request.entryType != JournalEntryType.REVERSAL) {
            "a reversal of a posting across branches names the journal of every branch it reverses"
        }
        return reversed
    }

    private fun newJournalEntry(
        prepared: Prepared,
        journal: BranchJournal,
        reversesJournalEntryId: UUID?,
        postingRequestId: UUID,
        entryNumber: Long,
        postedAt: Instant,
    ) = NewJournalEntry(
        organisationId = prepared.context.organisationId,
        branchId = journal.branchId,
        postingRequestId = postingRequestId,
        fiscalPeriodId = prepared.period.period.key.fiscalPeriodId,
        entryNumber = entryNumber,
        entryType = prepared.request.entryType,
        reversesJournalEntryId = reversesJournalEntryId,
        dates = prepared.period.dates,
        // The currency every line shares, or the functional one when they are mixed (ADR 0050
        // decision 7).
        currencyCode = journal.settled.currencyCode,
        functionalCurrencyCode = prepared.functionalCurrency,
        totalDebitFunctional = journal.settled.totalDebit,
        totalCreditFunctional = journal.settled.totalCredit,
        lineCount = journal.settled.legs.size,
        narrative = prepared.request.narrative,
        postedAt = postedAt,
        actorId = prepared.context.actorId,
    )

    private fun newJournalLines(
        prepared: Prepared,
        journal: BranchJournal,
        journalEntryId: UUID,
    ) = journal.settled.legs.mapIndexed { index, leg ->
        NewJournalLine(
            organisationId = prepared.context.organisationId,
            journalEntryId = journalEntryId,
            lineNumber = index + 1,
            entryLineCount = journal.settled.legs.size,
            leg = leg,
            branchId = journal.branchId,
            fiscalPeriodId = prepared.period.period.key.fiscalPeriodId,
            postingDate = prepared.period.dates.postingDate,
            functionalCurrencyCode = prepared.functionalCurrency,
            // What [PostingLegsPolicy] settled: the declared, allocated or mirrored conversion, `1`
            // and the amount itself for a leg in the functional currency (ADR 0050 decision 3).
            functionalAmount = checkNotNull(leg.functionalAmount) { "a settled leg is converted" },
            exchangeRate = checkNotNull(leg.functionalPerUnitRate) { "a settled leg has a rate" },
            // The module that OWNS the position, which is the requesting module except where a leg
            // says otherwise. A reversal is the one that says otherwise: accounting requests it and
            // a product module owns what it moves, so taking the requester's module here would file
            // the two halves of a reversed position under different keys of
            // `idx_journal_line_subledger` (`INV-14`, and the ERD's definition of this column).
            sourceModule = leg.subledgerModule ?: prepared.request.source.sourceModule,
            actorId = prepared.context.actorId,
        )
    }

    /**
     * The caller's context is not a trust boundary. It must agree with the ambient one on tenant
     * and actor, and may not name a branch the request was not made under. A tenant-level claim -
     * no branch - is always acceptable, whatever branch the session selected.
     *
     * A `REVALUATION` journal is the one posting whose branch need not be the session's (ADR 0055
     * decision 5): a run posts a journal per branch scope on the authority of a tenant-wide
     * `fx_revaluation.run`, which its service has checked, so only tenant and actor must agree.
     */
    private fun reconcileContext(request: LedgerPostingRequest): AccountingContext {
        val claimed = request.context
        val ambient = contextLookup.require()
        val branchAgrees =
            claimed.branchId == null ||
                claimed.branchId == ambient.branchId ||
                request.postsWithoutSessionChecks()
        if (claimed.organisationId != ambient.organisationId ||
            claimed.actorId != ambient.actorId ||
            !branchAgrees
        ) {
            throw ForbiddenOperationException(
                code = PostingErrorCodes.CONTEXT_MISMATCH,
                safeDetail = "The posting context does not match the active request context.",
            )
        }
        return claimed
    }

    /**
     * A year-end `CLOSING` journal is accounting's own act (ADR 0059 decision 4): the one caller is
     * the final period's close, so a request of any other source module is refused. `journal_entry`
     * has no source-module column, so no CHECK can say it (`V58`); this is the rule.
     */
    private fun requireAccountingOnlyType(request: LedgerPostingRequest) {
        if (request.entryType.isAccountingOnly() &&
            request.source.sourceModule != AccountingSourceReference.ACCOUNTING_MODULE
        ) {
            throw ForbiddenOperationException(
                code = PostingErrorCodes.CONTEXT_MISMATCH,
                safeDetail = "Only accounting posts a journal of this type.",
            )
        }
    }

    /**
     * Every branch the posting writes, the origin and its counterparts, in ascending id order
     * (ADR 0061 B2, step 3): each is locked `FOR SHARE` by the locking read and must be postable.
     * Only the origin keeps the revaluation and closing waiver; a counterpart has none.
     */
    private fun requireTenantPostable(
        context: AccountingContext,
        entryType: JournalEntryType,
        counterparts: Set<UUID>,
    ) {
        if (!tenants.isOrganisationPostable(context.organisationId)) {
            throw ConflictException(
                code = PostingErrorCodes.ORGANISATION_NOT_POSTABLE,
                safeDetail = "The organisation is not in a state that permits financial activity.",
            )
        }
        val origin = context.branchId
        // The locking read, never `isBranchPostable`: at SERIALIZABLE a plain read cannot see a
        // suspension committed after this posting's snapshot (ADR 0026, the fifth gate, #357).
        // A REVALUATION restates a position the branch already holds, so a suspended or closed
        // branch still takes it (ADR 0055 amendment): the call still takes the branch's shared
        // lock, so a transition cannot interleave, but its answer does not refuse. Ordinary
        // postings stay ACTIVE-only.
        for (branchId in UuidLockOrder.sorted(listOfNotNull(origin) + counterparts)) {
            val postable =
                tenants.isBranchPostableForPosting(context.organisationId, branchId) ||
                    (branchId == origin && entryType.waivesBranchPostability())
            if (!postable) {
                throw ConflictException(
                    code = PostingErrorCodes.BRANCH_NOT_POSTABLE,
                    safeDetail = "The branch is not in a state that permits financial activity.",
                )
            }
        }
    }

    /**
     * Reads the functional currency again under the tenant-currency lock, with a **locking** read
     * of the organisation row, and refuses a posting whose two reads disagree.
     *
     * The locking read is what closes the window; the comparison is what states the invariant.
     * They are not the same mechanism and it is worth being exact about which does what, because
     * the shape that looks right - a plain re-read and a comparison - was measured not to work.
     *
     * The currency is read *before* the claim, because the idempotency fingerprint is computed
     * from it, and that read is necessarily unlocked: the claim is what a replay is answered from,
     * and a replay must take no tenant-wide lock. A `base_currency` change can therefore commit
     * between that read and [postNew]'s shared advisory lock. At `SERIALIZABLE`, which is what this
     * path runs at, a plain re-read cannot see it - both reads come from one snapshot and always
     * agree - so the posting would commit the tenant's very first journal in the superseded
     * currency. Measured, not assumed. The advisory lock does not rescue it either:
     * `pg_advisory_xact_lock_shared` does not participate in MVCC, so there is no `EvalPlanQual`
     * re-read to correct the second value and no `40001` to abort on; and hoisting the lock above
     * the first read leaves the re-read just as stale, because the snapshot was already fixed.
     *
     * [AccountingTenantLookup.functionalCurrencyForPosting] is a locking read of that row, and it
     * is the only shape measured to close this. A change committed after this transaction's
     * snapshot makes it raise a serialization failure, the transaction aborts - taking its claim
     * with it - and the retry fingerprints against the currency that won. That is the whole fix,
     * and it happens before the comparison below is ever reached.
     *
     * The pre-claim read stays non-locking on purpose. Making *it* the locking one would hold the
     * organisation row for the whole transaction including replays, and a replay deliberately
     * takes no locks at all - that is the design of [post].
     *
     * **The advisory lock stays, and is not made redundant by the row lock.** They close different
     * halves of the same race and neither subsumes the other. The row lock closes the *posting's*
     * read: it stops this transaction acting on a currency another transaction has already
     * replaced. The advisory lock closes the *change's* read: a currency change takes it
     * exclusively before it asks "has this tenant posted", which is the adjacency
     * [com.finaxis.platform.accounting.application.FunctionalCurrencyLock] calls the fix. No
     * production path makes such a change today, so the exclusive side is dormant; it stays the fix
     * for any route added later that changes the currency while a tenant can post.
     * Remove it and a change would read an empty `journal_entry`, commit, and leave the tenant
     * declaring a currency its first journal was never written under - a race the row lock never
     * sees, because the two transactions never touch the same row in conflicting modes.
     *
     * The comparison, then, can no longer fire at `SERIALIZABLE`: both values come from one
     * snapshot, and a change committed after that snapshot aborts the locking read before this is
     * reached. It is kept because it states the invariant legibly at the point the invariant is
     * decided, and because it *would* fire below `SERIALIZABLE`, which [SnapshotIsolationGuard]
     * forbids this path from running at. Reachable only for a tenant's first posting in any case -
     * after that the currency is frozen: no route changes it while a tenant can post.
     */
    private fun requireFunctionalCurrencyUnchanged(
        organisationId: UUID,
        readBeforeLock: String,
    ) {
        val underLock =
            tenants.functionalCurrencyForPosting(organisationId)
                ?: throw ConflictException(
                    code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                    safeDetail = "The organisation has no functional currency.",
                )
        if (underLock != readBeforeLock) {
            throw ConflictException(
                code = PostingErrorCodes.FUNCTIONAL_CURRENCY_CHANGED,
                safeDetail =
                    "The organisation's functional currency changed while this posting was " +
                        "being recorded; retry it.",
            )
        }
    }

    private fun requireFunctionalCurrency(organisationId: UUID): String =
        tenants.functionalCurrencyOf(organisationId)
            ?: throw ConflictException(
                code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                safeDetail = "The organisation has no functional currency.",
            )

    /**
     * The SETTLE stage: converts the legs, then restates the settlement lines and derives the
     * realised line (ADR 0058 decisions 4 and 5), over accounts already locked.
     */
    @Suppress("LongParameterList") // The stage's inputs, each already resolved by the chain above.
    private fun settle(
        request: LedgerPostingRequest,
        validated: ValidatedPosting,
        legs: List<PostingLeg>,
        dates: AccountingDates,
        lockedAccounts: Map<UUID, GlAccount>,
        realisedId: UUID?,
    ): SettledLegs {
        val context = validated.context
        val functionalCurrency = validated.functionalCurrency
        val converted =
            settleLegs(
                request,
                legs,
                functionalCurrency,
                lockedAccounts::get,
                // One bounded read of the references and tolerance for the journal's foreign
                // currencies, inside this SERIALIZABLE transaction (ADR 0054 decision 6). The dry
                // run and the previews read the same snapshot through the same function.
                rateChecks.forLegs(
                    context.organisationId,
                    request.entryType,
                    legs,
                    functionalCurrency,
                    dates.postingDate,
                ),
            )
        // After the conversion, the FX-rounding bound and the reference check, which judge the legs
        // at the market rate the caller declared (ADR 0058 decision 5): only then are the flagged
        // ones restated and the realised line derived.
        return SettlementCarrying.restate(
            converted,
            functionalCurrency,
            context.organisationId,
            context.branchId,
            dates.postingDate,
            lockedAccounts::get,
            realisedId?.let { requireRealisedAccount(lockedAccounts.getValue(it)) },
            carrying,
        )
    }

    /**
     * Takes the posting-time lock on every distinct account the legs reference, in ascending id
     * order, and returns each locked snapshot keyed by its id.
     *
     * The order is the whole design. Every transaction that locks more than one `gl_account` row -
     * only this one does - takes them in the same ascending order, so two postings that reference
     * the same accounts can never deadlock each other, and this lock is always the last one a
     * posting takes, after the fiscal-period lock. It closes the account-eligibility race from the
     * posting side: [GlAccountStore.lockForPosting] takes a shared lock that excludes, and is
     * excluded by, [GlAccountStore.lockForStateChange]'s exclusive lock, so an account cannot be
     * deactivated - or have its code, class or usage changed - between this call and the journal
     * line that follows it (`docs/adr/0023-posting-idempotency-and-account-locking.md`).
     *
     * "Ascending" is [UuidLockOrder], PostgreSQL's unsigned bytewise `uuid` order, which every
     * locker of several rows by id uses, so an application-side sort and a SQL `ORDER BY id` agree
     * for any id, UUIDv7 or not (PST-19, #398).
     */
    private fun lockAccounts(
        organisationId: UUID,
        accountIds: List<UUID>,
    ): Map<UUID, GlAccount> =
        UuidLockOrder
            .sorted(accountIds)
            .associateWith { accountId ->
                accounts.lockForPosting(organisationId, accountId)
                    ?: throw InvalidOperationException(
                        code = PostingErrorCodes.ACCOUNT_NOT_POSTABLE,
                        safeDetail = "A referenced general-ledger account does not exist.",
                    )
            }

    /**
     * The tenant's `FX_REALISED` account when a leg of a journal other than a reversal is flagged
     * as a settlement, found by an unlocked read of its designation; null when nothing is flagged
     * or the tenant has none (which [SettlementCarrying.restate] refuses by name).
     */
    private fun realisedAccountId(
        request: LedgerPostingRequest,
        organisationId: UUID,
        legs: List<PostingLeg>,
    ): UUID? =
        if (request.entryType == JournalEntryType.REVERSAL ||
            !SettlementCarrying.anyFlagged(legs)
        ) {
            null
        } else {
            accounts.findDesignated(organisationId, GlAccountDesignation.FX_REALISED)?.id
        }

    /**
     * The locked `FX_REALISED` account, still the one that holds the designation and still able to
     * receive a line: what the unlocked read found may have been deactivated or redesignated
     * before the lock was taken.
     */
    private fun requireRealisedAccount(account: GlAccount): GlAccount {
        GlAccountPostingPolicy.requirePostable(account)
        if (account.designation != GlAccountDesignation.FX_REALISED) {
            throw InvalidOperationException(
                code = PostingErrorCodes.FX_REALISED_ACCOUNT_MISSING,
                safeDetail = "The organisation's FX-realised account changed; retry the posting.",
            )
        }
        return account
    }

    /**
     * Refuses a correction that names a target this tenant does not hold, whose journal has not
     * been reversed, or that another request has already replaced.
     *
     * `uq_posting_request_corrects` already guarantees a request is replaced at most once; this is
     * the sequencing half, that a replacement may only be posted after its target's journal was
     * actually reversed, and the naming half, that a second replacement is refused as
     * [PostingErrorCodes.CORRECTION_ALREADY_REPLACED] rather than as the index's raw unique
     * violation (#357). The replacement that *won* is not refused: a faithful retry of it carries
     * the same source reference, and is answered by the claim as any retry is.
     *
     * Called from [post], **before** the claim - unlike every check [postNew] runs - because every
     * fact it tests is monotonic: a target either exists or it never will, once reversed it stays
     * reversed forever (there is no un-reversal), and once replaced it stays replaced by the same
     * request. Checking them can therefore never turn a faithful replay into a spurious failure,
     * which is exactly the property that makes [postNew]'s other checks unsafe to run before the
     * claim. Placement matters for a second reason too: `claimPostingRequest`'s insert writes
     * `corrects_posting_request_id`, and `fk_posting_request_corrects` would otherwise reject a
     * nonexistent target as a raw constraint violation instead of this named
     * [ResourceNotFoundException]. A replacement committed concurrently, after this read, is
     * caught by the claim instead - see [claim].
     */
    private fun requireValidCorrectionTarget(
        organisationId: UUID,
        request: LedgerPostingRequest,
    ) {
        val targetId = request.correctsPostingRequestId ?: return
        requireCorrectionTargetReversed(organisationId, targetId)
        val replacement = journalReads.findReplacementOf(organisationId, targetId) ?: return
        val sameRequest =
            replacement.sourceModule == request.source.sourceModule &&
                replacement.sourceReference == request.source.idempotencyKey
        if (!sameRequest) {
            throw alreadyReplaced(cause = null)
        }
    }

    /**
     * A named mapping set must exist in the tenant (#518, ADR 0061 R7). Checked before the claim,
     * where a set is never deleted, so the claim's foreign key cannot fail with a raw error.
     * Whether it is still `APPROVED` is decided in resolution, which a replay never reaches.
     */
    private fun requireNamedMappingSetExists(
        organisationId: UUID,
        mappingSetId: UUID?,
    ) {
        if (mappingSetId != null && !journalReads.mappingSetExists(organisationId, mappingSetId)) {
            throw ResourceNotFoundException(
                code = PostingErrorCodes.MAPPING_SET_NOT_FOUND,
                safeDetail = "The account mapping set does not exist.",
            )
        }
    }

    /**
     * The target exists in this tenant and every journal it wrote has been reversed (#519: a
     * posting across branches is one group, and a reversal covers all of it).
     */
    private fun requireCorrectionTargetReversed(
        organisationId: UUID,
        targetId: UUID,
    ) {
        journalReads.findPostingRequest(organisationId, targetId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.CORRECTION_TARGET_NOT_FOUND,
                safeDetail = "The posting request named as corrected does not exist.",
            )
        val targetJournals = journalReads.findJournalEntriesForRequest(organisationId, targetId)
        if (targetJournals.isEmpty() ||
            targetJournals.any { journalReads.findReversalOf(organisationId, it.id) == null }
        ) {
            throw ConflictException(
                code = PostingErrorCodes.CORRECTION_TARGET_NOT_REVERSED,
                safeDetail = "The posting request named as corrected has not been reversed.",
            )
        }
    }

    /**
     * Claims the source reference, naming the one unique violation the claim can still raise.
     *
     * `ON CONFLICT` absorbs `uq_posting_request_source`, the identity the claim is about. The other
     * unique index on the row, `uq_posting_request_corrects`, is not absorbed, and is the backstop
     * for two replacements of one request racing each other: both pass
     * [requireValidCorrectionTarget] before either commits, and the second's insert then waits on
     * the first's uncommitted row and fails when it commits. Measured, it fails as a unique
     * violation rather than as `40001`, so it is mapped here to the same named code the pre-check
     * raises; the transaction is aborted by the violation either way, and the refusal rolls it
     * back.
     * No other unique index exists on `posting_request` that a claim could violate - `guid` is a
     * fresh `uuidv7()` - so a request with no correction lets the exception pass unchanged.
     */
    private fun claim(newRequest: NewPostingRequest): PostingRequestClaim =
        try {
            journals.claimPostingRequest(newRequest)
        } catch (violation: DuplicateKeyException) {
            if (newRequest.correctsPostingRequestId == null) throw violation
            throw alreadyReplaced(violation)
        }

    private fun alreadyReplaced(cause: Throwable?) =
        ConflictException(
            code = PostingErrorCodes.CORRECTION_ALREADY_REPLACED,
            safeDetail = "The posting request named as corrected has already been replaced.",
            cause = cause,
        )

    /**
     * The claim row, including the two lineage columns - which come from different places on
     * purpose.
     *
     * `correlation_id` is read off the caller's [AccountingContext]: it is part of what the caller
     * *asserts* about the posting, and a product module that wants to correlate a posting with work
     * it did elsewhere is entitled to say so. `request_id` is read from the ambient context
     * instead, because it is a fact about the request that happens to be in flight and nothing a
     * savings deposit knows or should be asked to supply. Putting it on `AccountingContext` would
     * oblige every product module to pass a value it does not hold, which in practice means null
     * and a lineage that is still broken.
     *
     * Null here for any posting with no request behind it - a background job, a broker listener -
     * which is why the column is nullable.
     */
    private fun newRequest(
        request: LedgerPostingRequest,
        context: AccountingContext,
        dates: AccountingDates,
        functionalCurrency: String,
        fingerprint: String,
    ) = NewPostingRequest(
        organisationId = context.organisationId,
        branchId = context.branchId,
        sourceModule = request.source.sourceModule,
        sourceEntityType = request.source.sourceType,
        sourceEntityId = request.source.sourceId,
        sourceReference = request.source.idempotencyKey,
        eventCode = request.eventCode,
        fingerprint = fingerprint,
        correctsPostingRequestId = request.correctsPostingRequestId,
        dates = dates,
        // The facts' shared currency, or the functional one when they are mixed or absent (ADR 0050
        // decision 7). Written before any leg is resolved, so it is read from the facts and never
        // from the legs; the fingerprint keeps hashing the functional currency, as it always has.
        currencyCode = PostingLegsPolicy.factsCurrency(request.financialFacts, functionalCurrency),
        narrative = request.narrative,
        actorId = context.actorId,
        correlationId = context.correlationId,
        requestId = metadata.currentRequestId(),
        mappingSetId = request.mappingSetId,
    )

    /**
     * Answers a duplicate source reference from the row that already holds it.
     *
     * The row is locked, so its state cannot change underneath this decision. A posted request
     * with the same fingerprint is a retry and gets its receipt back; a different fingerprint is a
     * conflicting reuse of the identity and is refused (`INV-7`). A committed row that is still
     * `PENDING` cannot exist - the status flips in the same transaction as the journal - so it is
     * reported as a defect rather than guessed at.
     *
     * Never calls [LegProvider.legsFor] and never touches the period, the accounts or the tenant's
     * postability: none of it is re-decided for a replay, because the fingerprint - computed from
     * the caller's own inputs, never from resolved legs - is already the proof that this is the
     * same request (`docs/adr/0023-posting-idempotency-and-account-locking.md`).
     */
    private fun replay(
        context: AccountingContext,
        existing: ExistingPostingRequest,
        fingerprint: String,
    ): PostingReceipt {
        if (existing.fingerprint != fingerprint) {
            throw ConflictException(
                code = PostingErrorCodes.POSTING_REQUEST_CONFLICT,
                safeDetail =
                    "The source reference was already used for a materially different posting.",
            )
        }
        check(existing.status == PostingRequestStatus.POSTED) {
            "posting_request ${existing.id} is committed as ${existing.status}, which the engine " +
                "never produces: the status flips to POSTED in the same transaction as the journal."
        }
        val group =
            journals.findJournalEntriesForRequest(context.organisationId, existing.id)
        check(group.isNotEmpty()) {
            "posting_request ${existing.id} is POSTED but has no journal_entry"
        }
        val primary = group.first()
        return PostingReceipt(
            postingRequestId = existing.id,
            journalEntryId = primary.id,
            journalReference = primary.entryNumber.toString(),
            businessDate = primary.businessDate,
            postedAt = primary.postedAt,
            lineCount = group.sumOf { it.lineCount },
            replayed = true,
            journals = group.map { ReceiptJournal(it.id, it.entryNumber, it.branchId) },
        )
    }

    private fun allocateNumber(organisationId: UUID): Long =
        numbers.nextEntryNumber(organisationId)
            ?: throw ConflictException(
                code = PostingErrorCodes.JOURNAL_SEQUENCE_MISSING,
                safeDetail = "The organisation has no JOURNAL reference sequence.",
            )

    /**
     * The `INV-4` enforcement point. A header `CHECK` sees one row; this re-reads the lines the
     * database actually holds and compares them with the header before the transaction can commit.
     * A mismatch is a defect in this engine or its store, never a caller error, so it is a
     * `check` - the transaction rolls back and the journal never becomes visible.
     *
     * Money is not the only thing a line copies from its header. `journal_line` also denormalises
     * branch, fiscal period, posting date and both currency codes, and the reporting reads filter
     * and group on those columns directly rather than joining the header back in - so a line that
     * balanced but landed in the wrong period or branch would be invisible here and wrong
     * everywhere downstream. Since `V40` the database refuses it first
     * (`fk_journal_line_entry_agreement`), so this comparison is the second line of defence,
     * reached only when that key is bypassed; it stays because a defence nobody exercises is one
     * that quietly stops working, and it costs one extra aggregate column each in a statement this
     * already runs.
     */
    private fun verifyHeaderAgainstLines(
        organisationId: UUID,
        journalEntryId: UUID,
        prepared: Prepared,
        journal: BranchJournal,
    ) {
        val settled = journal.settled
        val lineCount = settled.legs.size
        val stored =
            journals.sumLines(organisationId, journalEntryId, headerDimensions(prepared, journal))
        val totalsAgree =
            stored.debitFunctional.compareTo(settled.totalDebit) == 0 &&
                stored.creditFunctional.compareTo(settled.totalCredit) == 0 &&
                stored.lineCount == lineCount
        // Recorded before the check throws, and without its message: the message embeds amounts.
        if (!totalsAgree) {
            telemetry.integrityViolation(
                IntegrityCheck.JOURNAL_VERIFICATION,
                organisationId,
                journalEntryId,
            )
        }
        check(totalsAgree) {
            "journal_entry $journalEntryId header (${settled.totalDebit}/" +
                "${settled.totalCredit}/$lineCount) does not match its lines " +
                "(${stored.debitFunctional}/${stored.creditFunctional}/" +
                "${stored.lineCount}); the posting is rolled back"
        }
        val mismatched = stored.divergentLines.mismatched
        if (mismatched.isNotEmpty()) {
            telemetry.integrityViolation(
                IntegrityCheck.JOURNAL_VERIFICATION,
                organisationId,
                journalEntryId,
            )
        }
        check(mismatched.isEmpty()) {
            "journal_entry $journalEntryId has lines that disagree with their header on " +
                "${mismatched.joinToString()}; the posting is rolled back"
        }
    }

    /** The dimensions the header was built from, which every line must have copied. */
    private fun headerDimensions(
        prepared: Prepared,
        journal: BranchJournal,
    ) = JournalLineDimensions(
        branchId = journal.branchId,
        fiscalPeriodId = prepared.period.period.key.fiscalPeriodId,
        postingDate = prepared.period.dates.postingDate,
        currencyCode = journal.settled.currencyCode,
        functionalCurrencyCode = prepared.functionalCurrency,
    )

    private fun requireActiveTransaction() {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "Posting writes a journal that must commit with the caller's source mutation, so it " +
                "requires an active transaction."
        }
    }

    /**
     * What the validating stage establishes before the claim, handed on as one value.
     * [counterparts] are the branches other than the origin that the request names, checked before
     * the claim (R3).
     */
    private data class ValidatedPosting(
        val context: AccountingContext,
        val dates: AccountingDates,
        val functionalCurrency: String,
        val fingerprint: String,
        val counterparts: Set<UUID>,
    )

    /** Everything validated after the claim, handed to the write step as one value. */
    private data class Prepared(
        val request: LedgerPostingRequest,
        val context: AccountingContext,
        val period: ResolvedPostingPeriod,
        val branchJournals: List<BranchJournal>,
        val functionalCurrency: String,
        val postingRuleVersionId: UUID?,
    )
}

/**
 * Converts the resolved legs to the journal's currency under the policy of its entry type: a
 * reversal mirrors the original's conversion, a manual journal's declared rates are kept, and
 * a standard one's are allocated from the posting rule's facts.
 */
private fun settleLegs(
    request: LedgerPostingRequest,
    legs: List<PostingLeg>,
    functionalCurrency: String,
    accountOf: (UUID) -> GlAccount?,
    rateCheck: DeclaredRateCheck?,
): SettledLegs {
    val entryType = request.entryType
    val options =
        SettleOptions(LegConversionPolicy.boundsFxRoundingLine(entryType), rateCheck, entryType)
    return when (entryType) {
        JournalEntryType.REVERSAL -> {
            if (request.reversesRevaluation) {
                PostingLegsPolicy.settleRevaluationReversal(legs, functionalCurrency, accountOf)
            } else {
                PostingLegsPolicy.settleReversal(legs, functionalCurrency, accountOf)
            }
        }

        // A closing journal's lines are functional at par, which DECLARED recomputes and checks.
        JournalEntryType.MANUAL,
        JournalEntryType.CLOSING,
        JournalEntryType.OPENING,
        JournalEntryType.APPROPRIATION,
        -> {
            PostingLegsPolicy.settle(
                legs,
                functionalCurrency,
                LegConversion.DECLARED,
                accountOf,
                options,
            )
        }

        JournalEntryType.STANDARD, JournalEntryType.ACCRUAL -> {
            PostingLegsPolicy.settle(
                legs,
                functionalCurrency,
                LegConversion.ALLOCATED,
                accountOf,
                options,
            )
        }

        JournalEntryType.REVALUATION -> {
            PostingLegsPolicy.settle(
                legs,
                functionalCurrency,
                LegConversion.REVALUATION,
                accountOf,
                options,
            )
        }
    }
}

/** The posting-entry kind the telemetry tags a posting with (ADR 0052, decision 1). */
private fun kindOf(type: JournalEntryType): PostingEntryKind =
    when (type) {
        JournalEntryType.STANDARD -> PostingEntryKind.STANDARD
        JournalEntryType.MANUAL -> PostingEntryKind.MANUAL
        JournalEntryType.REVERSAL -> PostingEntryKind.REVERSAL
        JournalEntryType.REVALUATION -> PostingEntryKind.REVALUATION
        JournalEntryType.CLOSING -> PostingEntryKind.CLOSING
        JournalEntryType.OPENING -> PostingEntryKind.OPENING
        JournalEntryType.APPROPRIATION -> PostingEntryKind.APPROPRIATION
        JournalEntryType.ACCRUAL -> PostingEntryKind.ACCRUAL
    }

/**
 * Whether a journal of this type is posted by an internal act that has already been authorised by
 * a permission of its own, so the engine waives the caller-facing gates (the backdate break-glass,
 * the session-branch match and branch postability): a revaluation run (`fx_revaluation.run`, ADR
 * 0055), the final period's close (`fiscal_period.close`, ADR 0059 decision 4) and an approved
 * opening batch (`opening_balance.approve`, ADR 0061 D5). Each posts a journal per branch scope on
 * a tenant-wide authority, except that an opening keeps the branch-postability check. An accrual
 * (ADR 0068 N5) follows from terms a second person approved, for a day that is over.
 */
private fun JournalEntryType.postsOnItsOwnAuthority(): Boolean =
    this == JournalEntryType.REVALUATION ||
        this == JournalEntryType.CLOSING ||
        this == JournalEntryType.OPENING ||
        this == JournalEntryType.ACCRUAL

/**
 * Whether the journal waives the branch's postability for its origin (ADR 0049 and ADR 0055): a
 * revaluation restates a position the branch holds and a close clears one. What a branch's accounts
 * earn does not stop while it is suspended either. An opening is refused at a suspended branch, as
 * an ordinary posting is, so it does not.
 */
private fun JournalEntryType.waivesBranchPostability(): Boolean =
    this == JournalEntryType.REVALUATION ||
        this == JournalEntryType.CLOSING ||
        this == JournalEntryType.ACCRUAL

/** The types only accounting posts: a close (`V58`), an opening and an appropriation (`V74`). */
private fun JournalEntryType.isAccountingOnly(): Boolean =
    this == JournalEntryType.CLOSING ||
        this == JournalEntryType.OPENING ||
        this == JournalEntryType.APPROPRIATION

/**
 * Whether the engine waives the session checks for this request: the backdate break-glass and the
 * session-branch match. An internal act of [postsOnItsOwnAuthority], or the reversal of an opening.
 */
private fun LedgerPostingRequest.postsWithoutSessionChecks(): Boolean =
    entryType.postsOnItsOwnAuthority() || reversesOpening

/**
 * The reader a posting engine built without one gets: a flagged settlement cannot be restated, so
 * it is refused rather than posted at market. The production wiring always supplies the real one.
 */
private val NoSettlementCarrying =
    SettlementCarryingReader { _, _, _, _, _, _ ->
        error("This posting engine has no settlement carrying reader")
    }
