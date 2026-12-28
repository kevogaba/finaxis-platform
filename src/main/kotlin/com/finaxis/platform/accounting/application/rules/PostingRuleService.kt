package com.finaxis.platform.accounting.application.rules

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.ControlAttempt
import com.finaxis.platform.accounting.application.GlAccountPostingPolicy
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.RequiredSnapshotIsolation
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.ledger.DeclaredRateCheck
import com.finaxis.platform.accounting.application.ledger.DeclaredRateChecks
import com.finaxis.platform.accounting.application.ledger.InterBranchGate
import com.finaxis.platform.accounting.application.ledger.InterBranchSplit
import com.finaxis.platform.accounting.application.ledger.LegConversion
import com.finaxis.platform.accounting.application.ledger.LegConversionPolicy
import com.finaxis.platform.accounting.application.ledger.PostingLegResolver
import com.finaxis.platform.accounting.application.ledger.PostingLegsPolicy
import com.finaxis.platform.accounting.application.ledger.SettleOptions
import com.finaxis.platform.accounting.application.ledger.requireBalanced
import com.finaxis.platform.accounting.application.mapping.AccountMappingCompatibility
import com.finaxis.platform.accounting.application.mapping.AccountMappingResolver
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.FactAmount
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingRule
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRulePolicy
import com.finaxis.platform.accounting.domain.PostingRuleSelector
import com.finaxis.platform.accounting.domain.PostingRuleVersion
import com.finaxis.platform.accounting.domain.PostingRuleVersionAggregate
import com.finaxis.platform.accounting.domain.PostingRuleVersionLifecycle
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.accounting.domain.PostingRuleVersionTransition
import com.finaxis.platform.accounting.domain.fixedLegs
import com.finaxis.platform.accounting.domain.hasDuplicateResidual
import com.finaxis.platform.accounting.domain.hasDuplicateRounding
import com.finaxis.platform.accounting.domain.resolvedAccountId
import com.finaxis.platform.accounting.domain.roles
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.persistence.UuidLockOrder
import com.finaxis.platform.common.transitions.TransitionActor
import com.finaxis.platform.common.transitions.TransitionCommand
import com.finaxis.platform.common.transitions.TransitionException
import com.finaxis.platform.common.transitions.TransitionExecution
import com.finaxis.platform.common.transitions.TransitionExecutor
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Posting rules and their versions: creation, drafting, maker-checker lifecycle, and the two read
 * operations that answer "what would this post".
 *
 * The lifecycle follows the chart-of-accounts service, because it is the same control: approval
 * requires `posting_rule.approve` and an actor who is neither the version's most recent submitter,
 * resolved from `posting_rule_version_transition_log`, nor its author,
 * `posting_rule_version.created_by` - both read under the **rule's** row lock, which every version
 * transition of a rule takes, so the answer cannot change underneath the check. Only the author
 * amends or submits a draft, as only the maker touches a manual journal (issue #127): without that,
 * an author could have another holder of `posting_rule.submit` submit the legs they wrote and then
 * approve them, and a second maker could rewrite a draft the first one is about to submit. Those
 * guards live in [PostingRuleGovernance]. Activation is where a rule's head changes, so it is also
 * where the previous head is superseded: its window is closed the day before the successor's
 * `effective_from`, in the same transaction, and `ex_posting_rule_version_no_overlap` backs the
 * arithmetic up.
 *
 * A version's legs and `effective_from` are editable in `DRAFT` only. Once submitted they are what
 * the checker approves; once approved they are what historical postings cite. The store does not
 * know that rule; this service does, under the lock.
 *
 * Dry run resolves an intent through the same [PostingLegResolver] the engine uses **and then
 * validates the legs through the same [PostingLegsPolicy]**, in a read-only transaction that
 * writes nothing - which is the whole point. See [dryRun] for what it deliberately does not check.
 *
 * [previewVersion] answers the neighbouring question, and is a **separate operation rather than a
 * flag on [dryRun]**, because the two questions have different answers and a caller must never
 * confuse them. [dryRun] asks *what is in force*: it selects the rule from the intent's event and
 * product class and the version from the posting date, so only an approved version can ever answer
 * it. [previewVersion] asks *what would this named version do*, allocating the legs of a version
 * the caller names and reporting the selector it belongs to rather than obeying it - which is the
 * only way a checker can see a `DRAFT` or `PENDING_APPROVAL` version's legs before approving them
 * (issue #95). One operation with a flag would have one return type whose meaning depended on an
 * argument, and a reader of the result could no longer tell which question had been asked.
 */
@Service
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("TooManyFunctions", "LongParameterList", "LargeClass")
class PostingRuleService(
    private val rules: PostingRuleStore,
    private val accounts: GlAccountStore,
    private val governance: PostingRuleGovernance,
    private val permissions: AccountingPermissionGuard,
    private val transitions: TransitionExecutor,
    private val audits: PostingRuleAuditWriter,
    private val resolver: PostingLegResolver,
    private val tenants: AccountingTenantLookup,
    private val snapshots: SnapshotIsolationGuard,
    private val controls: AccountingControls,
    private val rateChecks: DeclaredRateChecks,
    private val changes: PostingRuleChangeRecorder,
    private val compatibility: AccountMappingCompatibility,
    private val mappings: AccountMappingResolver,
    private val interBranch: InterBranchGate,
) {
    /** Creates a rule with no versions yet. */
    @Transactional
    fun createRule(command: CreatePostingRuleCommand): PostingRule {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.POSTING_RULE_CREATE,
        )
        val rule =
            translatingDuplicate {
                rules.createRule(
                    NewPostingRule(
                        organisationId = command.organisationId,
                        code = command.code,
                        name = command.name,
                        description = command.description,
                        selector = command.selector,
                        actorId = command.actorId,
                    ),
                )
            }
        audits.ruleCreated(command.organisationId, command.actorId, rule.id)
        changes.ruleCreated(command.actorId, rule)
        return rule
    }

    /** Creates the next `DRAFT` version of a rule with the supplied legs. */
    @Transactional
    fun createVersion(command: CreatePostingRuleVersionCommand): PostingRuleVersion {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.POSTING_RULE_UPDATE,
        )
        val rule = lockRule(command.organisationId, command.ruleId)
        val existing = rules.findVersions(command.organisationId, rule.id)
        val inProgress =
            setOf(PostingRuleVersionStatus.DRAFT, PostingRuleVersionStatus.PENDING_APPROVAL)
        if (existing.any { it.status in inProgress }) {
            throw ConflictException(
                code = PostingErrorCodes.POSTING_RULE_VERSION_IN_PROGRESS,
                safeDetail = "The rule already has a draft or pending version; finish it first.",
            )
        }
        val version =
            rules.createVersion(
                NewPostingRuleVersion(
                    organisationId = command.organisationId,
                    ruleId = rule.id,
                    versionNumber = (existing.maxOfOrNull { it.versionNumber } ?: 0) + 1,
                    effectiveFrom = command.effectiveFrom,
                    description = command.description,
                    actorId = command.actorId,
                ),
            )
        validateLegs(command.organisationId, command.legs)
        rules.replaceLegs(command.organisationId, version.id, command.legs, command.actorId)
        audits.versionCreated(command.organisationId, command.actorId, version.id)
        changes.versionCreated(
            command.actorId,
            version,
            rules.findLegs(command.organisationId, version.id),
        )
        return version
    }

    /**
     * Replaces a draft version's legs, effective-from date and description. Refused to anyone but
     * the version's author, and refused from a stale view.
     *
     * [AmendPostingRuleVersionCommand.expectedRowVersion] is the row version the maker read, and it
     * is compared against the version under the rule's lock. Until issue #127 nothing was compared:
     * two edits prepared from one earlier view merely serialised on the lock, and the second
     * silently replaced the first's whole leg set and `effective_from` while
     * `POSTING_RULE_VERSION_STALE` advertised a protection that could never fire - the defect the
     * manual-journal path had already fixed. The comparison runs before any leg is touched, so a
     * refused amendment leaves the draft and its `row_version` exactly as they were.
     */
    @Transactional
    fun amendDraft(command: AmendPostingRuleVersionCommand): PostingRuleVersion {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.POSTING_RULE_UPDATE,
        )
        val version = lockedVersion(command.organisationId, command.versionId)
        governance.requireMaker(version, command.actorId)
        if (version.status != PostingRuleVersionStatus.DRAFT) {
            throw ConflictException(
                code = PostingErrorCodes.POSTING_RULE_VERSION_NOT_EDITABLE,
                safeDetail =
                    "Only a DRAFT version can be amended; a ${version.status} version is frozen.",
            )
        }
        governance.requireCurrentVersion(version, command.expectedRowVersion)
        validateLegs(command.organisationId, command.legs)
        val beforeLegs = rules.findLegs(command.organisationId, version.id)
        rules.replaceLegs(command.organisationId, version.id, command.legs, command.actorId)
        if (!rules.updateDraftVersion(
                command.organisationId,
                version.id,
                command.effectiveFrom,
                command.description,
                command.expectedRowVersion,
                command.actorId,
            )
        ) {
            // Defence in depth rather than a reachable branch: the version was compared under the
            // rule's lock above. Kept so the port's compare-and-set stays honest for any future
            // caller that does not hold the lock, and raised through the same helper so the two
            // refusals cannot answer a retrying caller differently.
            throw PostingRuleGovernance.staleEdit()
        }
        val after = requireNotNull(rules.findVersion(command.organisationId, version.id))
        changes.draftAmended(
            command.actorId,
            version,
            beforeLegs,
            after,
            rules.findLegs(command.organisationId, version.id),
        )
        return after
    }

    /**
     * Submits a draft for approval, previewing its legs first. The maker's act, and only the
     * version's author may do it.
     *
     * **The preview is part of submission** (#365, RUL-13). [SubmitPostingRuleVersionCommand]
     * carries the sample facts a maker would post, and the service runs the legs through the
     * allocation and the validator a posting runs, in this transaction, throwing what the posting
     * would throw. Until then the optional [previewVersion] was the only place a version that could
     * not post - an account deactivated since the draft, an amount too small to split, a control
     * account with no position to name - was found, and a maker could skip it. Running it here
     * means it cannot be skipped or asserted, and nothing about it needs storing: a rejection
     * returns the version to `DRAFT`, and resubmitting it is a new preview.
     */
    @Transactional
    fun submit(command: SubmitPostingRuleVersionCommand): PostingRuleVersion {
        controls.reconcile(command.actorId, command.organisationId)
        val transition =
            PostingRuleVersionTransitionCommand(
                command.organisationId,
                command.actorId,
                command.versionId,
                expectedRowVersion = command.expectedRowVersion,
            )
        return move(
            transition,
            PostingRuleVersionTransition.SUBMIT,
            AccountingPermissions.POSTING_RULE_SUBMIT,
        ) { version ->
            requireFactBranchesInOrganisation(command.organisationId, command.previewFacts)
            governance.requireMaker(version, command.actorId)
            val legs = rules.findLegs(command.organisationId, version.id)
            PostingRulePolicy.requireWellFormed(legs)
            compatibility.requireShape(command.organisationId, legs.fixedLegs())
            requirePreviewPasses(command, legs)
        }
    }

    /**
     * Allocates [legs] over the command's sample facts and runs them through the posting
     * validator in its strict mode, so any defect is thrown as the posting would throw it.
     */
    private fun requirePreviewPasses(
        command: SubmitPostingRuleVersionCommand,
        legs: List<PostingRuleLeg>,
    ) {
        if (command.previewFacts.isEmpty()) {
            throw InvalidOperationException(
                code = PostingErrorCodes.POSTING_RULE_PREVIEW_REQUIRED,
                safeDetail =
                    "Submitting a version needs the sample facts its legs are previewed against.",
            )
        }
        val currency = functionalCurrency(command.organisationId)
        if (command.mappingSetId == null && legs.roles().isNotEmpty()) {
            requireArithmeticBalances(command.organisationId, legs, command.previewFacts, currency)
            return
        }
        val allocated =
            PostingRulePolicy.allocate(
                mappings.resolve(command.organisationId, command.mappingSetId, legs),
                factsByCode(command.previewFacts),
                currency,
            )
        // Dated by the current business date, as a version preview is: no posting date exists yet.
        settlementProblem(
            command.organisationId,
            currency,
            allocated,
            PostingRuleDryRunMode.STRICT,
            null,
        )
    }

    /**
     * Approves and activates a submitted version, making room for it among the approved windows.
     *
     * Refuses the actor who submitted it and the actor who authored it. Supersession happens here
     * and nowhere else: an open-ended `ACTIVE` version's window is closed the day before the new
     * one's `effective_from`, so the two never govern the same date. A successor that would start
     * before that head began is refused, because closing the head's window would leave dates it
     * already governed with no version - and so is one that would reach back into a window already
     * closed by an earlier supersession or by retirement, which no amount of closing can make room
     * for. **A successor that would not start strictly after the tenant's business date is refused
     * too** (#365): it would hand dates already posted under the head to the successor, and
     * retirement has never been allowed to do that - the head keeps the business date, as a
     * retirement on it would. A version that closes no head (a first version, or one after a
     * retired head) is refused only when it would take over dates before the business date that
     * another rule of the event has already governed; with nothing else governing, a first version
     * may still start in the past.
     */
    @Transactional
    fun approve(command: PostingRuleVersionTransitionCommand): PostingRuleVersion {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.POSTING_RULE_APPROVE,
        )
        controls.boundReason(
            ControlAttempt(
                actorId = command.actorId,
                organisationId = command.organisationId,
                action = AccountingAuditActions.POSTING_RULE_APPROVE,
                resourceType = PostingRuleAuditWriter.RESOURCE_TYPE,
                resourceId = command.versionId,
            ),
            command.reason,
        )
        val rulesOfTheEvent =
            governance.lockRulesOfTheEventOf(command.organisationId, command.versionId)
        return move(
            command,
            PostingRuleVersionTransition.APPROVE,
            permissionCode = null,
        ) { version ->
            governance.requireDifferentActorFromTheMaker(command, version)
            val legs = rules.findLegs(command.organisationId, version.id)
            PostingRulePolicy.requireWellFormed(legs)
            requirePostableAccounts(command.organisationId, legs.fixedLegs(), lockAccounts = true)
            compatibility.requireShape(command.organisationId, legs.fixedLegs())
            compatibility.requireRuleFitsSets(command.organisationId, legs)
            governance.requireNoSelectorOverlap(command.organisationId, version, rulesOfTheEvent)
            makeRoomFor(command, version, rulesOfTheEvent)
        }
    }

    /** Rejects a submitted version back to `DRAFT`, with a mandatory reason. */
    @Transactional
    fun reject(command: PostingRuleVersionTransitionCommand): PostingRuleVersion {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.POSTING_RULE_APPROVE,
        )
        requireReason(command, AccountingAuditActions.POSTING_RULE_REJECT)
        return move(command, PostingRuleVersionTransition.REJECT, permissionCode = null)
    }

    /**
     * Withdraws a `DRAFT` version, with a mandatory reason, so it stops blocking the rule's next
     * version. Its author may do it under `posting_rule.update`; anyone else needs
     * `posting_rule.approve` - the recovery path for a draft whose author can no longer act on it.
     */
    @Transactional
    fun cancel(command: PostingRuleVersionTransitionCommand): PostingRuleVersion {
        controls.reconcile(command.actorId, command.organisationId)
        // Permission before the reason, the lookup and the lock (SEC-08): which of the two codes
        // this version needs is decided under the lock, but holding neither is refused here.
        governance.requireMayCancelSomeVersion(command)
        requireReason(command, AccountingAuditActions.POSTING_RULE_CANCEL_VERSION)
        return move(
            command,
            PostingRuleVersionTransition.CANCEL,
            permissionCode = null,
        ) { version ->
            governance.requireMayCancel(command, version)
        }
    }

    /**
     * Retires the rule's active head on [PostingRuleVersionTransitionCommand.effectiveTo].
     *
     * The cutoff may not precede the tenant's current business date (issue #127). A backdated
     * `effective_to` would leave every posting date between it and today with no approved version,
     * so a prior-period correction that must re-post under the rule in force on its posting date
     * could no longer be made - the same settled-history principle [makeRoomFor] states for
     * supersession. Retiring on the business date itself is admitted: that day stays governed.
     */
    @Transactional
    fun retire(command: PostingRuleVersionTransitionCommand): PostingRuleVersion {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.POSTING_RULE_APPROVE,
        )
        requireReason(command, AccountingAuditActions.POSTING_RULE_RETIRE)
        val closeOn =
            command.effectiveTo
                ?: throw InvalidOperationException(
                    code = PostingErrorCodes.POSTING_RULE_EFFECTIVE_TO_REQUIRED,
                    safeDetail = "Retiring a version needs the last date it governs.",
                )
        return move(
            command,
            PostingRuleVersionTransition.RETIRE,
            permissionCode = null,
            closeOn = closeOn,
        ) { version ->
            governance.requireDifferentActorFromTheApprover(command, version)
            if (closeOn.isBefore(version.effectiveFrom)) {
                throw InvalidOperationException(
                    code = PostingErrorCodes.POSTING_RULE_WINDOW_INVALID,
                    safeDetail = "A version cannot be retired before the date it took effect.",
                )
            }
            governance.requireNotBeforeTheBusinessDate(command.organisationId, closeOn)
        }
    }

    /**
     * Resolves an intent exactly as a posting would, and validates the legs the way a posting
     * would, without posting.
     *
     * Read-only by declaration and by construction: the resolver reads rules, [PostingLegsPolicy]
     * is a pure object, and the account lookup here takes no lock, so an administrator can test a
     * configuration against real facts and see the legs, the amounts and the version that would
     * answer, with no journal anywhere.
     *
     * **It validates the legs as well as resolving them** (issue #95). Until then it stopped at
     * resolution, so an intent whose facts arrived in a currency the tenant does not post in, or
     * whose rule named an account deactivated since the version was approved, dry-ran clean and
     * posted red - which is exactly what the method's name promises it will not do. It now runs
     * the engine's own eligibility pass over the resolved legs: currency, account postability and
     * the balance, in the engine's order, raising the engine's codes.
     *
     * **It deliberately does not check where and when the posting would happen.** Tenant and
     * branch postability, fiscal-period status and posting-date admissibility stay with
     * [com.finaxis.platform.accounting.application.ledger.PostingEngine], because each of them
     * would break the dry run's principal uses: a tenant is not yet `ACTIVE` while its accounting
     * is being configured, a period's status is deliberately decided only under the posting lock,
     * and a rule that takes effect tomorrow or a preview taken at close of business would be
     * refused for a future or closed posting date. Those are properties of a posting, not of the
     * configuration under test.
     *
     * [PostingRuleDryRunCommand.mode] chooses how a defect is reported.
     * [PostingRuleDryRunMode.STRICT], the default, throws exactly what a posting would throw.
     * [PostingRuleDryRunMode.REPORT_PROBLEM] returns it on
     * [PostingRuleDryRunResult.problem] instead - **the first problem, not all of them**. There is
     * one validator and it stops at the first defect; that is the price of the dry run and the
     * posting sharing a single validation path, and it is the right price, because two paths that
     * could diverge is the defect being fixed here. A caller that wants every problem fixes the
     * first, runs again, and repeats.
     *
     * [PostingRuleDryRunMode.REPORT_PROBLEM] covers the **eligibility pass only**, not resolution:
     * a rule that does not exist, two that match at the same specificity, or facts the rule cannot
     * consume still throw in either mode, because there is no version and no legs to report a
     * problem *about* - [PostingRuleDryRunResult] would have nothing to carry.
     */
    @Transactional(readOnly = true)
    fun dryRun(command: PostingRuleDryRunCommand): PostingRuleDryRunResult {
        permissions.requireTenantPermission(
            command.context.actorId,
            command.context.organisationId,
            AccountingPermissions.POSTING_RULE_VIEW,
        )
        val organisationId = command.context.organisationId
        requireFactBranchesInOrganisation(organisationId, command.intent.facts)
        mappings.requireExists(organisationId, command.intent.mappingSetId)
        val origin = command.context.branchId
        val resolved =
            try {
                resolver.resolve(command.context, command.intent, command.postingDate)
            } catch (ex: ApplicationException) {
                if (command.mode != PostingRuleDryRunMode.REPORT_PROBLEM ||
                    ex.code != PostingErrorCodes.MAPPING_SET_REQUIRED
                ) {
                    throw ex
                }
                // R4: the roles cannot be mapped, so there are no legs to report, only the problem
                // and the version it is about.
                return PostingRuleDryRunResult(
                    postingRuleVersionId =
                        resolver.governingVersionId(
                            command.context,
                            command.intent,
                            command.postingDate,
                        ),
                    legs = emptyList(),
                    problem = PostingRuleDryRunProblem(ex.code, ex.safeDetail),
                )
            }
        // An explicit origin is the origin (R1), so a leg naming it reports null, as a posting's
        // journal of that branch does (ADR 0061 D3).
        val legs = InterBranchSplit.normaliseLegs(resolved.legs, origin)
        return PostingRuleDryRunResult(
            postingRuleVersionId = requireNotNull(resolved.postingRuleVersionId),
            // The legs the resolver produced, NOT the settled copies. Settlement rescales to
            // MoneyPolicy.STORAGE_SCALE, so returning them would turn "1000.00" into
            // "1000.000000" for every caller, for no gain: the settled legs differ from these
            // only in scale, and the scale a journal stores is the store's business.
            legs = legs,
            problem =
                branchShapeProblem(organisationId, origin, originKnown = true, legs, command.mode)
                    ?: settlementProblem(
                        organisationId,
                        functionalCurrency(organisationId),
                        legs,
                        command.mode,
                        command.postingDate,
                    ),
        )
    }

    /**
     * The arithmetic of a version with role legs and no mapping set (R4): each role takes a
     * stand-in account, so the legs allocate, convert and balance as they would, while the account
     * checks wait for the set, the rule's approval and the posting.
     */
    private fun requireArithmeticBalances(
        organisationId: UUID,
        legs: List<PostingRuleLeg>,
        previewFacts: List<FinancialFact>,
        currency: String,
    ) {
        val standIns =
            legs.map { leg ->
                leg.role?.let { leg.copy(account = LegAccount.Fixed(standInAccountOf(it))) } ?: leg
            }
        val converted =
            PostingRulePolicy.allocate(standIns, factsByCode(previewFacts), currency).map {
                LegConversionPolicy.convert(it, currency, recompute = false)
            }
        requireBalanced(converted, currency)
        // A rounding leg takes the whole gap, so balance alone proves nothing: bound it as a
        // posting would. A stand-in id finds no account, so only the rounding leg is matched.
        LegConversionPolicy.requireFxRoundingLine(
            converted,
            currency,
            memoisedAccountLookup(organisationId),
        )
    }

    /** A distinct, stable id per role, never a real account: a stand-in for arithmetic only. */
    private fun standInAccountOf(role: AccountRole): UUID = UUID(0L, role.ordinal + 1L)

    /**
     * The refusals a posting across branches gets from its shape, before any money is judged, in
     * the posting path's order (ADR 0061 B2, R2): a head-office origin, no leg of its own in the
     * origin, and no active `INTER_BRANCH` account to balance the journals with. [originKnown] is
     * false for a version preview, which names no origin, so only the account check runs there:
     * facts naming every branch may name the origin among them. Strict mode throws what a posting
     * would throw; the lenient mode returns the first.
     */
    private fun branchShapeProblem(
        organisationId: UUID,
        origin: UUID?,
        originKnown: Boolean,
        legs: List<PostingLeg>,
        mode: PostingRuleDryRunMode,
    ): PostingRuleDryRunProblem? {
        if (legs.none { it.branchId != null }) {
            return null
        }
        return try {
            if (originKnown) {
                if (origin == null) {
                    interBranch.refuseHeadOfficeOrigin()
                }
                interBranch.requireOriginLeg(JournalEntryType.STANDARD, legs)
            }
            interBranch.accountId(
                organisationId,
                JournalEntryType.STANDARD,
                legs.mapTo(linkedSetOf()) { it.branchId },
            )
            null
        } catch (ex: ApplicationException) {
            if (mode == PostingRuleDryRunMode.STRICT) {
                throw ex
            }
            PostingRuleDryRunProblem(ex.code, ex.safeDetail)
        }
    }

    /**
     * Runs the engine's eligibility pass over [legs], returning the first defect when the caller
     * asked for it as data and letting it fly when the caller asked for strictness.
     *
     * The account lookup is memoised per distinct id, so a rule with several legs on one account
     * reads it once - the dry run has no lock to amortise the reads against, unlike the engine,
     * whose `lockAccounts` already distinct-ed the ids before it locked them.
     *
     * The declared rate of each foreign leg is checked against the approved reference as a posting
     * would (ADR 0054 decision 6): [postingDate] dates the check, or the tenant's current business
     * date when it is null (a version preview has no posting date).
     *
     * [currency] arrives from the caller rather than being read here, because
     * [previewVersion] needs the tenant's functional currency for its own answer as well and one
     * read serving both keeps its `REPEATABLE READ` statement count down.
     */
    private fun settlementProblem(
        organisationId: UUID,
        currency: String,
        legs: List<PostingLeg>,
        mode: PostingRuleDryRunMode,
        postingDate: LocalDate?,
    ): PostingRuleDryRunProblem? {
        val accountOf = memoisedAccountLookup(organisationId)
        val rateCheck =
            rateChecks.forLegs(
                organisationId,
                JournalEntryType.STANDARD,
                legs,
                currency,
                postingDate,
            )
        if (mode == PostingRuleDryRunMode.STRICT) {
            settle(legs, currency, accountOf, rateCheck)
            return null
        }
        return try {
            settle(legs, currency, accountOf, rateCheck)
            null
        } catch (ex: ApplicationException) {
            PostingRuleDryRunProblem(ex.code, ex.safeDetail)
        }
    }

    private fun settle(
        legs: List<PostingLeg>,
        currency: String,
        accountOf: (UUID) -> GlAccount?,
        rateCheck: DeclaredRateCheck?,
    ) = PostingLegsPolicy.settle(
        legs,
        currency,
        LegConversion.ALLOCATED,
        accountOf,
        SettleOptions(rateCheck = rateCheck),
    )

    /** Reads each distinct account at most once, so N legs on one account cost one statement. */
    private fun memoisedAccountLookup(organisationId: UUID): (UUID) -> GlAccount? {
        val cache = mutableMapOf<UUID, GlAccount>()
        return { accountId ->
            cache[accountId] ?: accounts.findById(organisationId, accountId)?.also {
                cache[accountId] = it
            }
        }
    }

    private fun functionalCurrency(organisationId: UUID): String =
        tenants.functionalCurrencyOf(organisationId)
            ?: throw ConflictException(
                code = PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE,
                safeDetail = "The organisation has no functional currency.",
            )

    /**
     * Allocates the legs of the version the caller **names**, bypassing rule selection entirely.
     *
     * The operation issue #95 asks for. [dryRun] can only ever answer for an approved version,
     * because it reaches its version through [PostingRuleVersion.governs], which requires
     * [PostingRuleVersionStatus.isApproved] - correctly, since a dry run asks what is in force.
     * That left the configuration a checker most wants to test, the one awaiting their approval,
     * unreachable: a checker approved on the legs and percentages alone. This answers the other
     * question instead of blurring the first one.
     *
     * **It takes facts, not a [PostingIntent.Facts].** `eventCode` and `productClass` are consumed
     * only by [PostingRulePolicy.select], and the posting date only by [PostingRuleVersion.governs]
     * - both of which this bypasses - while [PostingRulePolicy.allocate] takes legs and facts and
     * nothing else. Accepting them would be worse than redundant: a caller could supply an event
     * code contradicting the rule the version belongs to, and the preview would answer for a
     * fiction. They are read from the version's own rule and **reported** on
     * [PostingRuleVersionPreview.selector] instead.
     *
     * **Every status is previewable**, `DRAFT` and `PENDING_APPROVAL` for the checker, `ACTIVE` to
     * see what is in force without asserting a posting date, and `SUPERSEDED` or `RETIRED`
     * forensically - "what would the version that governed last March have posted for these
     * amounts" is a question an auditor asks and no other operation answers. Confusing a closed
     * version's answer with today's is the real risk, and it is closed by returning the whole
     * [PostingRuleVersion]: its status and its window arrive beside the legs, so a caller that
     * displays the legs without the status has ignored something it was handed, rather than never
     * having been told.
     *
     * The legs are judged by the pass [dryRun] runs - [PostingRulePolicy.requireWellFormed] first,
     * the same check [approve] runs, so a half-finished draft gives the checker the answer
     * submission would rather than partial legs, and then [PostingLegsPolicy] through
     * [settlementProblem], honouring [PostingRuleDryRunMode]. A currency mismatch or a deactivated
     * account is exactly what an approval should surface, and this is the moment before it.
     * Well-formedness and allocation throw in **both** modes, as they do for [dryRun]: a version
     * whose legs cannot be allocated has no legs for a [PostingRuleVersionPreview] to carry.
     *
     * `REPEATABLE READ`, for the reason
     * [com.finaxis.platform.accounting.application.manual.ManualJournalService.get] holds it: this
     * issues several statements - the version, its rule, its legs, the accounts - and under the
     * repository's default `READ COMMITTED` an amendment committing between them would pair one
     * version's metadata with another version's legs. [SnapshotIsolationGuard] asks the database
     * what isolation is actually in force, because `@Transactional(isolation = ...)` is a request
     * and not a guarantee.
     *
     * **No lock is taken**, deliberately: a preview must not serialise against the accounts it
     * reads. An account this reports as postable can therefore be deactivated a moment later, and
     * [approve] revalidates every account under [GlAccountStore.lockForPosting] precisely because
     * of that. A preview is evidence for an approver, never a guarantee to build an approval gate
     * on.
     *
     * A version id belonging to another tenant is refused exactly as one that does not exist,
     * because the read is tenant-scoped and the miss raises the one not-found this service has.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun previewVersion(command: PreviewPostingRuleVersionCommand): PostingRuleVersionPreview {
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.POSTING_RULE_VIEW,
        )
        requireFactBranchesInOrganisation(command.organisationId, command.facts)
        snapshots.requireStableSnapshot(
            RequiredSnapshotIsolation.REPEATABLE_READ,
            "Previewing a posting-rule version",
        )
        val version =
            rules.findVersion(command.organisationId, command.versionId) ?: throw notFound()
        // `fk_posting_rule_version_rule` keeps the rule inside the same tenant as its versions, so
        // a version whose rule this tenant does not hold is a broken database, not a bad request.
        val rule =
            checkNotNull(rules.findRule(command.organisationId, version.ruleId)) {
                "version ${version.id} names rule ${version.ruleId}, absent from the tenant"
            }
        val ruleLegs = rules.findLegs(command.organisationId, version.id)
        PostingRulePolicy.requireWellFormed(ruleLegs)
        val currency = functionalCurrency(command.organisationId)
        val selectorMatches =
            rule.selector.governsCurrency(PostingLegsPolicy.factsCurrency(command.facts, currency))
        if (command.mappingSetId == null && ruleLegs.roles().isNotEmpty()) {
            // R4: a version with role legs and no set has no accounts to preview against.
            val required =
                InvalidOperationException(
                    code = PostingErrorCodes.MAPPING_SET_REQUIRED,
                    safeDetail = "A version with role legs is previewed through a mapping set.",
                )
            if (command.mode == PostingRuleDryRunMode.STRICT) {
                throw required
            }
            return PostingRuleVersionPreview(
                version = version,
                rule = rule,
                functionalCurrency = currency,
                selectorMatchesFactsCurrency = selectorMatches,
                legs = emptyList(),
                problem = PostingRuleDryRunProblem(required.code, required.safeDetail),
            )
        }
        val legs =
            PostingRulePolicy.allocate(
                mappings.resolve(command.organisationId, command.mappingSetId, ruleLegs),
                factsByCode(command.facts),
                currency,
            )
        return PostingRuleVersionPreview(
            version = version,
            rule = rule,
            functionalCurrency = currency,
            selectorMatchesFactsCurrency = selectorMatches,
            legs = legs,
            // No posting date to name: the tenant's current business date dates the rate check.
            problem = previewProblem(command, currency, legs),
        )
    }

    /**
     * The first refusal of a version preview's legs. A preview names no origin, so the
     * head-office refusal is the dry run's alone; the shape checks that need none run here.
     */
    private fun previewProblem(
        command: PreviewPostingRuleVersionCommand,
        currency: String,
        legs: List<PostingLeg>,
    ): PostingRuleDryRunProblem? =
        branchShapeProblem(
            command.organisationId,
            origin = null,
            originKnown = false,
            legs,
            command.mode,
        ) ?: settlementProblem(command.organisationId, currency, legs, command.mode, null)

    /** Reads one version, permission-gated and tenant-scoped. */
    @Transactional(readOnly = true)
    @GatedRead
    fun getVersion(
        organisationId: UUID,
        versionId: UUID,
        actorId: UUID,
    ): PostingRuleVersion {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.POSTING_RULE_VIEW,
        )
        return rules.findVersion(organisationId, versionId) ?: throw notFound()
    }

    /** Reads the legs of one version, permission-gated and tenant-scoped. */
    @Transactional(readOnly = true)
    @GatedRead
    fun getLegs(
        organisationId: UUID,
        versionId: UUID,
        actorId: UUID,
    ): List<PostingRuleLeg> {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.POSTING_RULE_VIEW,
        )
        rules.findVersion(organisationId, versionId) ?: throw notFound()
        return rules.findLegs(organisationId, versionId)
    }

    // ---- lifecycle mechanics ----------------------------------------------------------------

    /**
     * Locks the rule, re-reads the version under it, validates against that snapshot, moves the
     * status and runs the transition. Same shape, same reasons, as the GL-account lifecycle.
     */
    @Suppress("LongParameterList")
    private fun move(
        command: PostingRuleVersionTransitionCommand,
        transition: PostingRuleVersionTransition,
        permissionCode: String?,
        closeOn: LocalDate? = null,
        underLock: (PostingRuleVersion) -> Unit = {},
    ): PostingRuleVersion {
        if (permissionCode != null) {
            permissions.requireTenantPermission(
                command.actorId,
                command.organisationId,
                permissionCode,
            )
        }
        val current = lockedVersion(command.organisationId, command.versionId)
        val definition = requireLegal(current, transition)
        command.expectedRowVersion?.let { governance.requireCurrentVersion(current, it) }
        underLock(current)

        if (!rules.updateStatus(
                command.organisationId,
                current.id,
                current.status,
                definition.to,
                closeOn,
                command.reason,
                command.actorId,
            )
        ) {
            throw ConflictException(
                code = PostingErrorCodes.POSTING_RULE_VERSION_STALE,
                safeDetail = "The version's status changed while it was being moved.",
            )
        }
        transitions.execute(
            TransitionExecution(
                aggregate = PostingRuleVersionAggregate(current.id, current.status),
                graph = PostingRuleVersionLifecycle.GRAPH,
                transition = transition,
                actor = TransitionActor(type = ACTOR_TYPE_USER, id = command.actorId.toString()),
                command =
                    TransitionCommand(
                        reason = command.reason,
                        metadata = mapOf(ORGANISATION_ID to command.organisationId.toString()),
                    ),
                persist = { it },
            ),
        )
        audits.transitioned(
            command.organisationId,
            command.actorId,
            transition,
            current,
            command.reason,
        )
        return recordedAfter(command, transition, current)
    }

    /**
     * Re-reads the version a move just changed, records its change in the configuration log and
     * returns it. The approver is the actor of an approval and of the supersession it causes.
     */
    private fun recordedAfter(
        command: PostingRuleVersionTransitionCommand,
        transition: PostingRuleVersionTransition,
        before: PostingRuleVersion,
    ): PostingRuleVersion {
        val after = requireNotNull(rules.findVersion(command.organisationId, before.id))
        val approvesOrSupersedes =
            transition == PostingRuleVersionTransition.APPROVE ||
                transition == PostingRuleVersionTransition.SUPERSEDE
        changes.transitioned(
            command.actorId,
            before,
            after,
            approvedBy = command.actorId.takeIf { approvesOrSupersedes },
        )
        return after
    }

    /**
     * Refuses a fact that names a branch the tenant does not have (#519): another tenant's branch
     * and an id that exists nowhere are the same refusal, so a caller learns nothing from it. Every
     * route that reads facts calls this first (dry run, version preview and submission). The
     * posting path refuses the same branches too, but after its lock, so with `409`
     * `branch_not_postable` rather than `422` `branch_not_in_organisation`; the two codes differ by
     * path and neither reveals another tenant's branch. This helper is the one check the reading
     * routes share.
     */
    private fun requireFactBranchesInOrganisation(
        organisationId: UUID,
        facts: List<FinancialFact>,
    ) {
        facts.mapNotNull { it.branchId }.distinct().forEach { branchId ->
            if (!tenants.branchBelongsTo(organisationId, branchId)) {
                throw InvalidOperationException(
                    code = PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION,
                    safeDetail = "The branch does not belong to this organisation.",
                )
            }
        }
    }

    /** Locks the owning rule, then re-reads the version so the decision uses the locked state. */
    private fun lockedVersion(
        organisationId: UUID,
        versionId: UUID,
    ): PostingRuleVersion {
        val version = rules.findVersion(organisationId, versionId) ?: throw notFound()
        lockRule(organisationId, version.ruleId)
        return rules.findVersion(organisationId, versionId) ?: throw notFound()
    }

    private fun lockRule(
        organisationId: UUID,
        ruleId: UUID,
    ): PostingRule =
        rules.lockRule(organisationId, ruleId)
            ?: throw ResourceNotFoundException(
                code = PostingErrorCodes.POSTING_RULE_NOT_FOUND,
                safeDetail = "The posting rule does not exist.",
            )

    private fun requireLegal(
        current: PostingRuleVersion,
        transition: PostingRuleVersionTransition,
    ) = try {
        PostingRuleVersionLifecycle.GRAPH.requireDefinition(current.status, transition)
    } catch (ex: TransitionException) {
        throw ConflictException(
            code = PostingErrorCodes.POSTING_RULE_TRANSITION_NOT_ALLOWED,
            safeDetail =
                "A ${current.status} posting-rule version cannot undergo ${transition.name}.",
            cause = ex,
        )
    }

    /**
     * Makes room for [successor] by closing the approved window it would overlap, or refuses it.
     *
     * `ex_posting_rule_version_no_overlap` covers `ACTIVE`, `SUPERSEDED` and `RETIRED` alike, so
     * all three are windows a successor has to be compared against - not the `ACTIVE` head alone.
     * Looking only for an `ACTIVE` head meant that a rule whose head had been retired skipped the
     * comparison entirely: the overlap reached the database, where the exclusion constraint refused
     * it as a `DataIntegrityViolationException` and a 500 rather than the published
     * `POSTING_RULE_WINDOW_INVALID` this service promises (issue #96).
     *
     * A successor activates open-ended, so it overlaps every approved window that had not already
     * stopped governing before its first day. Exactly one of those can be made room for: an
     * open-ended head, closed the day before the successor starts. A window that is already closed
     * - superseded by an earlier successor, or retired deliberately - is settled history, and
     * re-closing it would rewrite which version governed dates that have already been posted
     * against.
     *
     * The successor is excluded from its own overlap set explicitly. Today it is still
     * `PENDING_APPROVAL` when this runs - [move] calls its `underLock` block before it writes the
     * new status - so `isApproved` would exclude it anyway; stating it means a future reordering of
     * [move] makes every approval refuse itself loudly here rather than silently.
     */
    private fun makeRoomFor(
        command: PostingRuleVersionTransitionCommand,
        successor: PostingRuleVersion,
        rulesOfTheEvent: List<PostingRule>,
    ) {
        check(successor.effectiveTo == null) {
            "A successor activates open-ended, which is what makes reaching its first day the " +
                "whole overlap test; version ${successor.id} would activate bounded at " +
                "${successor.effectiveTo}, so the comparison below would miss a later window"
        }
        val overlapped =
            rules
                .findVersions(command.organisationId, successor.ruleId)
                .filter { it.id != successor.id && it.governsAnyDateFrom(successor.effectiveFrom) }
        val head = governance.headToClose(overlapped, successor)
        if (head == null) {
            governance.requireNoGovernedDateReassigned(
                command.organisationId,
                successor,
                rulesOfTheEvent,
            )
            return
        }
        governance.requireSuccessionNotRetroactive(command.organisationId, head, successor)
        move(
            PostingRuleVersionTransitionCommand(
                organisationId = command.organisationId,
                actorId = command.actorId,
                versionId = head.id,
                reason = "Superseded by version ${successor.versionNumber}",
            ),
            PostingRuleVersionTransition.SUPERSEDE,
            permissionCode = null,
            closeOn = successor.effectiveFrom.minusDays(1),
        )
    }

    private fun validateLegs(
        organisationId: UUID,
        legs: List<PostingRuleLeg>,
    ) {
        val misnumbered = legs.map { it.legNumber }.toSet() != (1..legs.size).toSet()
        val duplicated = legs.hasDuplicateResidual() || legs.hasDuplicateRounding()
        if (legs.isEmpty() || misnumbered || duplicated) {
            throw InvalidOperationException(
                code = PostingErrorCodes.POSTING_RULE_LEGS_INVALID,
                safeDetail =
                    "Legs must be numbered 1..n with no gaps, with at most one residual leg " +
                        "per fact and side and at most one rounding leg.",
            )
        }
        legs.forEach(::requireLegFieldsStorable)
        requirePostableAccounts(organisationId, legs.fixedLegs())
    }

    /**
     * The field-level rules `V8` also enforces, checked here so they are named application
     * failures rather than a constraint violation arriving as a data-access exception and a 500.
     * The database stays the authority; this is the friendlier path to the same answer.
     */
    private fun requireLegFieldsStorable(leg: PostingRuleLeg) {
        val invalid =
            leg.amountSource?.let { !FACT_CODE.matches(it) } == true ||
                leg.amountPercentage <= BigDecimal.ZERO ||
                leg.amountPercentage > ONE_HUNDRED ||
                (leg.narrative?.length ?: 0) > MAX_LEG_NARRATIVE
        if (invalid) {
            throw InvalidOperationException(
                code = PostingErrorCodes.POSTING_RULE_LEGS_INVALID,
                safeDetail =
                    "A leg needs an upper-case fact code, a share in (0, 100], and a narrative " +
                        "of at most $MAX_LEG_NARRATIVE characters.",
            )
        }
    }

    /**
     * Validates that every account a version's legs reference is eligible to receive a posting.
     *
     * [lockAccounts] is true only when [approve] calls this: activation is what makes the resolver
     * able to select the version, so it is the moment that must be serialised against a concurrent
     * deactivation. [GlAccountStore.lockForPosting] takes the same shared, ascending-id-order lock
     * the posting engine takes before it validates a posting's accounts, so it excludes, and is
     * excluded by, [GlAccountStore.lockForStateChange]'s exclusive lock - the one deactivation
     * takes. Without it, approval could read an account as postable, activate a version that
     * references it, and commit a moment before a concurrent deactivation whose own guard had not
     * yet seen the version become `ACTIVE`. Draft and amendment validation ([validateLegs]) do not
     * activate anything, so they read without locking.
     */
    private fun requirePostableAccounts(
        organisationId: UUID,
        legs: List<PostingRuleLeg>,
        lockAccounts: Boolean = false,
    ) {
        UuidLockOrder.sorted(legs.map { it.resolvedAccountId() }).forEach { accountId ->
            val account =
                if (lockAccounts) {
                    accounts.lockForPosting(organisationId, accountId)
                } else {
                    accounts.findById(organisationId, accountId)
                } ?: throw InvalidOperationException(
                    code = PostingErrorCodes.ACCOUNT_NOT_POSTABLE,
                    safeDetail = "A leg names a general-ledger account that does not exist.",
                )
            GlAccountPostingPolicy.requirePostable(account)
            // No approved rule may book into the FX-revaluation or FX-realised account: only a
            // revaluation and the engine's derived settlement line do (ADR 0055 decision 4, ADR
            // 0058 decision 7), and manual_posting_allowed = false does not stop a rule.
            GlAccountPostingPolicy.requireAdmitsEntryType(account, JournalEntryType.STANDARD)
        }
    }

    /**
     * Refuses a blank or missing reason for [action] on the version, recording the refusal as a
     * `DENIED` row with its code and no text (#389).
     */
    private fun requireReason(
        command: PostingRuleVersionTransitionCommand,
        action: String,
    ) {
        controls.requireReason(
            ControlAttempt(
                actorId = command.actorId,
                organisationId = command.organisationId,
                action = action,
                resourceType = PostingRuleAuditWriter.RESOURCE_TYPE,
                resourceId = command.versionId,
            ),
            command.reason,
            failure = {
                InvalidOperationException(
                    code = PostingErrorCodes.POSTING_RULE_REASON_REQUIRED,
                    safeDetail = "This posting-rule operation requires a reason.",
                )
            },
        )
    }

    private fun <T> translatingDuplicate(block: () -> T): T =
        try {
            block()
        } catch (ex: DuplicateKeyException) {
            throw ConflictException(
                code = PostingErrorCodes.POSTING_RULE_DUPLICATE,
                safeDetail = "A posting rule with this code or selector already exists.",
                cause = ex,
            )
        }

    private fun notFound() =
        ResourceNotFoundException(
            code = PostingErrorCodes.POSTING_RULE_VERSION_NOT_FOUND,
            safeDetail = "The posting-rule version does not exist.",
        )

    private companion object {
        /** `chk_posting_rule_leg_amount_source`, `_percentage` and `_narrative`, all from `V8`. */
        val FACT_CODE = Regex("^[A-Z][A-Z0-9_]{0,63}$")
        val ONE_HUNDRED: BigDecimal = BigDecimal(100)
        const val MAX_LEG_NARRATIVE = 200

        const val ACTOR_TYPE_USER = "USER"
        const val ORGANISATION_ID = "organisationId"
    }
}

/** Creates a rule. */
data class CreatePostingRuleCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val code: String,
    val name: String,
    val selector: PostingRuleSelector,
    val description: String? = null,
)

/** Creates the next draft version of a rule, with its legs. */
data class CreatePostingRuleVersionCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val ruleId: UUID,
    val effectiveFrom: LocalDate,
    val legs: List<PostingRuleLeg>,
    val description: String? = null,
)

/**
 * Replaces a draft version's content.
 *
 * [expectedRowVersion] is the version's `row_version` as the maker read it, and it precedes [legs]
 * so a positional call site written before it existed fails to compile rather than passing its
 * effective-from date where the row version belongs.
 */
data class AmendPostingRuleVersionCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val versionId: UUID,
    val effectiveFrom: LocalDate,
    val expectedRowVersion: Long,
    val legs: List<PostingRuleLeg>,
    val description: String? = null,
)

/** Moves one version through the lifecycle. */
data class PostingRuleVersionTransitionCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val versionId: UUID,
    val reason: String? = null,
    val effectiveTo: LocalDate? = null,
    /** The row version the actor read; null when the caller did not say. */
    val expectedRowVersion: Long? = null,
)

/**
 * Submits a draft for approval, previewing its legs against [previewFacts] first (#365, RUL-13).
 *
 * [previewFacts] are the sample facts a maker would post: the service allocates the version's legs
 * over them and runs the result through the pass a posting runs, so a version that cannot post is
 * refused at submission and not discovered by the first product transaction that needs it. They
 * must cover every fact code the legs consume and nothing else, as a posting's must. Nothing about
 * the preview is stored.
 */
data class SubmitPostingRuleVersionCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val versionId: UUID,
    val previewFacts: List<FinancialFact>,
    /** The mapping set the version is previewed through (R4); null previews arithmetic only. */
    val mappingSetId: UUID? = null,
    /** The row version the actor read; null when the caller did not say. */
    val expectedRowVersion: Long? = null,
)

/**
 * How a dry run answers a configuration defect.
 *
 * A named choice rather than a boolean, because the two answers are genuinely different contracts
 * and a call site reading `mode = REPORT_PROBLEM` says which one it wants.
 */
enum class PostingRuleDryRunMode {
    /**
     * Throw exactly what [com.finaxis.platform.accounting.application.ledger.PostingEngine] would
     * throw for the same legs. The default: a dry run that answers as the posting would.
     */
    STRICT,

    /** Return the **first** defect on [PostingRuleDryRunResult.problem] instead of throwing. */
    REPORT_PROBLEM,
}

/** Asks what a posting would do, without doing it. */
data class PostingRuleDryRunCommand(
    val context: AccountingContext,
    val intent: PostingIntent.Facts,
    val postingDate: LocalDate,
    val mode: PostingRuleDryRunMode = PostingRuleDryRunMode.STRICT,
)

/**
 * The first defect a lenient dry run found, in the terms a posting would have refused it.
 *
 * [code] is the same [PostingErrorCodes] constant
 * [com.finaxis.platform.accounting.application.ledger.PostingEngine] raises, and [detail] the same
 * safe message, so a caller can report one thing whichever mode it asked for.
 */
data class PostingRuleDryRunProblem(
    val code: String,
    val detail: String,
)

/**
 * The version and legs a posting of the intent would produce.
 *
 * [legs] are the resolver's legs, at the minor-unit scale it produced them - not the storage-scale
 * copies the eligibility pass validated. [problem] is null unless the command asked for
 * [PostingRuleDryRunMode.REPORT_PROBLEM] and a defect was found, in which case the legs are still
 * returned so the caller can see what was being judged.
 */
data class PostingRuleDryRunResult(
    val postingRuleVersionId: UUID,
    val legs: List<PostingLeg>,
    val problem: PostingRuleDryRunProblem? = null,
)

/**
 * Asks what one named posting-rule version would post, without selecting or posting.
 *
 * [versionId] names the version outright, which is what lets a `DRAFT` or `PENDING_APPROVAL`
 * version be tested at all. It is read tenant-scoped against [organisationId], so an id from
 * another tenant is refused exactly as one that does not exist.
 *
 * [facts] and not a [PostingIntent.Facts]: the event code and product class of an intent drive
 * rule *selection*, which this operation bypasses, so accepting them would let a caller describe
 * an event the named version's rule does not answer and receive a confident reply about nothing.
 * They are reported back on [PostingRuleVersionPreview.rule], read from the rule itself.
 *
 * [mode] behaves as it does for [PostingRuleDryRunCommand] - the eligibility pass throws or reports
 * - but **it defaults the other way, to [PostingRuleDryRunMode.REPORT_PROBLEM]**, because the two
 * operations answer to different people. [dryRun] mimics a posting, so throwing what the posting
 * would throw is the honest default. A named `DRAFT` version cannot post at all, so there is no
 * posting here to mimic; the caller is a checker deciding whether to approve, and throwing would
 * hand them an exception and no legs - hiding the very thing they opened the preview to look at.
 * A caller that wants the posting's own refusal asks for [PostingRuleDryRunMode.STRICT].
 */
data class PreviewPostingRuleVersionCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val versionId: UUID,
    val facts: List<FinancialFact>,
    val mode: PostingRuleDryRunMode = PostingRuleDryRunMode.REPORT_PROBLEM,
    /** The mapping set the version's roles resolve through (R4). */
    val mappingSetId: UUID? = null,
)

/**
 * What one named posting-rule version would post for the facts it was asked about.
 *
 * [version] arrives **whole**, not as an id, and that is deliberate. A preview is meaningful for
 * every status, so a caller can hold the legs of a `SUPERSEDED` or `RETIRED` version, and the only
 * defence against reading them as what is in force is that the status and the effective window
 * come back beside them.
 *
 * [selectorMatchesFactsCurrency] is what bypassing selection costs and this type repays.
 * Selection judges the rule's selector against the currency the facts share, or [functionalCurrency]
 * when they are mixed (ADR 0050 decision 7), so a rule pinned to `USD` previewed against `KES`
 * facts is well formed, allocates perfectly and would not fire for them; [dryRun] catches that only
 * by accident, as `POSTING_RULE_NOT_FOUND` from finding no rule at all. Read it precisely: **it
 * judges the selector's currency dimension against the previewed facts' currency and nothing
 * else.** It is not a reachability verdict. It stays true for a rule [PostingRulePolicy.select]
 * would refuse as `accounting.posting_rule_ambiguous`, for a rule whose event code no product
 * module emits, and for a version whose window covers no date a posting could carry. False means
 * the version can never be selected for facts in that currency; true means only that this one way
 * of never being selected does not apply.
 *
 * [rule] comes back whole rather than as its selector alone, for the same reason [version] does:
 * the row is read anyway, and a caller naming the version it previewed - "rule `SAVINGS-DEPOSIT`,
 * version 3" - would otherwise need an operation that does not exist, since nothing else reads a
 * rule by one of its versions.
 *
 * [legs] are the allocated legs at the minor-unit scale [PostingRulePolicy.allocate] produced, not
 * the storage-scale copies the eligibility pass validated - the same choice
 * [PostingRuleDryRunResult] makes, so the two operations' legs compare directly. [problem] is null
 * unless the command asked for [PostingRuleDryRunMode.REPORT_PROBLEM] and a defect was found.
 */
data class PostingRuleVersionPreview(
    val version: PostingRuleVersion,
    val rule: PostingRule,
    val functionalCurrency: String,
    val selectorMatchesFactsCurrency: Boolean,
    val legs: List<PostingLeg>,
    val problem: PostingRuleDryRunProblem? = null,
)
