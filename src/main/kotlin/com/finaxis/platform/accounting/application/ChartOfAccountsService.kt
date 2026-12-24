package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.ChartHierarchyPolicy
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.changedFieldsTo
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Chart-of-accounts behaviour over the `gl_account` schema.
 *
 * Owns the rules that are independent of the state machine: hierarchy validity, code and
 * structural immutability, and tenant scope. It owns what an account *is*;
 * [GlAccountLifecycleService] owns how it *moves*.
 *
 * That split is load-bearing rather than tidy. This service **never** changes an account's status:
 * [create] always lands in `DRAFT` and [update] carries the stored status over untouched, so
 * neither is a way around the approval the FSM requires.
 *
 * An earlier revision made one exception: a `deactivate` here that wrote `INACTIVE` straight
 * through the store. It bypassed the transition executor, `gl_account_transition_log`,
 * maker-checker and the audit emission `gl_account.deactivate` is registered `HIGH` for, so a
 * successful privileged deactivation left no lifecycle and no audit evidence. It is
 * [GlAccountLifecycleService]'s `DEACTIVATE` transition instead.
 *
 * Every entry point takes an explicit `organisationId` and `actorId` and checks a permission code.
 * Nothing here reads the ambient request context: an accounting write must be callable from a
 * posting path and from a background job, and a service that reaches for a thread-local is callable
 * from only one of them.
 *
 * **Placement.** A child is created, and a `DRAFT` moved, only beneath an `ACTIVE` header
 * ([ChartHierarchyPolicy.PARENT_NOT_ACTIVE]), and an account's position is fixed when it leaves
 * `DRAFT` ([ChartHierarchyPolicy.POSITION_FROZEN]): a roll-up nests by the live parent chain, so
 * moving an approved account would re-nest the report of periods already closed. See the ERD.
 *
 * **Audit.** [create] and [update] each write one `gl_account.create` / `gl_account.update` row in
 * their own transaction, through [GlAccountAuditWriter], with an account's name and description
 * reduced to a length and a list of changed field names: both are typed text, which `audit_event`
 * keeps for years and shows to every `audit.view` holder (#366).
 *
 * **Currency and designation** (`V48`, ADR 0050 decisions 1, 6 and 10). An account holds one
 * currency: an omitted one is the tenant's functional currency, an explicit one must be a
 * settlement currency, and it changes only while the account is `DRAFT`, as every field but the
 * name and description does. A control account, an income or expense account and the
 * `FX_ROUNDING` account are in the functional currency, which no `CHECK` can read, and at most one
 * live account holds a designation:
 * [GlAccountCurrencyPolicy] states those rules, asked here alongside the control-class ones.
 */
@Service
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class ChartOfAccountsService(
    private val accounts: GlAccountStore,
    private val writes: GlAccountWriteStore,
    private val permissions: AccountingPermissionGuard,
    private val hierarchyLock: ChartHierarchyLock,
    private val pagination: PaginationProperties,
    private val makers: GlAccountMakerResolver,
    private val controls: AccountingControls,
    private val audits: GlAccountAuditWriter,
    private val currencies: GlAccountCurrencyPolicy,
    private val changes: GlAccountChangeRecorder,
) {
    /**
     * Creates an account in `DRAFT`, validating its placement in the chart.
     *
     * `DRAFT` is not negotiable here and is not a parameter: an account reaches `ACTIVE` through
     * #38's approval transition, and a create path that accepted a status would be a way around it.
     */
    @Transactional
    fun create(command: CreateGlAccountCommand): GlAccount {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.GL_ACCOUNT_CREATE,
        )
        return insertDraft(command)
    }

    /**
     * Creates a `DRAFT` account for a chart-template adoption, under the same validation, audit and
     * change rows as [create] and under the maker's id.
     *
     * It reconciles nothing and asks for no permission: the adoption's approval is the authority,
     * and the maker is not the caller of the request that runs it (#523, ADR 0061 B8). Only the
     * adoption service may call it (`ChartTemplateAdoptionRuleTests`).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun createForAdoption(command: CreateGlAccountCommand): GlAccount = insertDraft(command)

    private fun insertDraft(command: CreateGlAccountCommand): GlAccount {
        requireCodeAvailable(command.organisationId, command.code)
        if (command.parentAccountId != null) {
            lockHierarchy(command.organisationId)
        }

        val candidate =
            GlAccount(
                id = PLACEHOLDER_ID,
                organisationId = command.organisationId,
                code = command.code,
                name = command.name,
                accountClass = command.accountClass,
                usage = command.usage,
                status = GlAccountStatus.DRAFT,
                currencyCode = currencies.currencyFor(command.organisationId, command.currencyCode),
                parentAccountId = command.parentAccountId,
                description = command.description,
                isContraAccount = command.isContraAccount,
                manualPostingAllowed = command.manualPostingAllowed,
                isControlAccount = command.isControlAccount,
                controlSubledgerKind = command.controlSubledgerKind,
                designation = command.designation,
                isMonetary =
                    command.isMonetary
                        ?: currencies.monetaryDefault(command.accountClass, command.designation),
                balanceWatch = command.balanceWatch,
            )
        requireManualPostingMatchesUsage(candidate)
        requireControlClassificationConsistent(candidate)
        requireControlClassUnclaimed(candidate, currentAccountId = null)
        currencies.requireAdmissible(candidate, currentAccountId = null)
        validatePlacement(candidate, existing = false)

        val created =
            translatingUniqueViolation {
                writes.create(candidate.toNewAccount(command.actorId))
            }
        audits.created(command.actorId, created)
        changes.created(command.actorId, created)
        return created
    }

    /**
     * Applies a change to an existing account, refusing a structural change once it has children
     * or a posted line, and any change of position once it has left `DRAFT`.
     *
     * The status is carried over from the stored row rather than taken from the caller, for the
     * same reason [create] fixes it: moving between statuses is #38's transition, not an update.
     * One `gl_account.update` audit row is written with the write, at `HIGH` once the account has
     * left `DRAFT`, because an approved account's rename has no checker. An amendment that changes
     * no field (#395) is authorised and validated, then writes nothing and records no row.
     */
    @Transactional
    fun update(command: UpdateGlAccountCommand): GlAccount {
        controls.reconcile(command.actorId, command.organisationId)
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.GL_ACCOUNT_UPDATE,
        )
        // A property of the input, so refused before any lock and whatever the account's state.
        val currencyCode = command.currencyCode?.let(currencies::requireSettlementCurrency)
        // Before the read, not after it. Re-parenting is validated against the chart as read here,
        // so the read and the write have to sit inside the same serialised section - see
        // `lockHierarchy`.
        lockHierarchy(command.organisationId)
        // The account's own exclusive lock, not a plain read. Posting takes this account's shared
        // lock before it inserts a journal_line, and never touches gl_account itself, so the
        // account's row_version cannot move to signal that history appeared. Locking here is what
        // makes hasJournalLines below see a posting that is concurrently in flight: either this
        // transaction waits for the posting to commit and then sees its line, or the posting waits
        // for this one to finish deciding whether the identity freeze applies.
        val current =
            accounts.lockForStateChange(command.organisationId, command.accountId)
                ?: throw ResourceNotFoundException(
                    code = NOT_FOUND,
                    safeDetail = "The general-ledger account does not exist.",
                )
        requireAuthorOfADraft(current, command.actorId)

        val proposed = current.amendedBy(command, currencyCode)

        validateAmendment(command.organisationId, current, proposed)

        // A no-op (#395): no field of GlAccountField changes. It has been authorised and validated
        // like any amendment, but it writes nothing, so no row_version or updated_by moves, and
        // records no gl_account.update row, which would say an account changed when none did.
        if (current.changedFieldsTo(proposed).isEmpty()) {
            return current
        }
        if (!translatingUniqueViolation { writes.update(proposed, command.actorId) }) {
            // The row version moved, so something else changed this account between the read and
            // the write - most likely an approval. Reporting it as a conflict is what stops the
            // stale snapshot being written over the change that won.
            throw ConflictException(
                code = STALE_ACCOUNT,
                safeDetail = "The general-ledger account changed while this edit was in progress.",
            )
        }
        audits.amended(command.actorId, current, proposed)
        changes.amended(command.actorId, current, proposed)
        return proposed.copy(rowVersion = proposed.rowVersion + 1)
    }

    /**
     * Every rule an amendment of [current] into [proposed] must pass, read under the locks
     * [update] already holds.
     */
    private fun validateAmendment(
        organisationId: UUID,
        current: GlAccount,
        proposed: GlAccount,
    ) {
        // A CANCELLED account is closed for good (#390), and refused first, so it is never told
        // to "deactivate" (requireAmendable's position and status messages) or to free a code.
        if (current.status == GlAccountStatus.CANCELLED) {
            throw ConflictException(
                code = PostingErrorCodes.GL_ACCOUNT_NOT_AMENDABLE,
                safeDetail =
                    "A cancelled general-ledger account accepts no change; its code is free, so " +
                        "create a new account instead.",
            )
        }
        // "Has been used" is both halves now: children beneath it, or a journal line posted to it.
        // Either freezes the code, class and usage, because either means history was recorded
        // against them. Posted history is read on its own rather than short-circuited behind
        // hasChildren, because requireAmendable needs the answer too: it is what decides whether a
        // withdrawn control account may still give up its class. Position is frozen separately,
        // by the account's state, in requireAmendable (#368).
        val posted = accounts.hasJournalLines(organisationId, current.id)
        ChartHierarchyPolicy.requireStructurallyMutable(
            current,
            proposed,
            accounts.hasChildren(organisationId, current.id) || posted,
        )
        if (proposed.code != current.code) {
            requireCodeAvailable(organisationId, proposed.code)
        }
        requireAmendable(current, proposed, posted)
        requireManualPostingMatchesUsage(proposed)
        requireControlClassificationConsistent(proposed)
        requireControlClassUnclaimed(proposed, currentAccountId = current.id)
        currencies.requireAdmissible(proposed, currentAccountId = current.id)
        validateMove(current, proposed)
    }

    /**
     * A draft is its author's alone (#364), decided under the account lock [update] has just
     * taken: anyone else's edit would make them a co-author of content the author then submits
     * and they approve. An approved or withdrawn account is past review, so this does not apply.
     */
    private fun requireAuthorOfADraft(
        current: GlAccount,
        actorId: UUID,
    ) {
        if (current.status == GlAccountStatus.DRAFT) {
            requireAuthor(makers, current.organisationId, current.id, actorId)
        }
    }

    /** Reads one account, permission-gated and tenant-scoped. */
    @Transactional(readOnly = true)
    @GatedRead
    fun get(
        organisationId: UUID,
        accountId: UUID,
        actorId: UUID,
    ): GlAccount {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.GL_ACCOUNT_VIEW,
        )
        return requireAccount(organisationId, accountId)
    }

    /** Lists a bounded page of the tenant's chart in code order. */
    @Transactional(readOnly = true)
    @GatedRead
    fun list(command: ListGlAccountsCommand): GlAccountPage {
        permissions.requireTenantPermission(
            command.actorId,
            command.organisationId,
            AccountingPermissions.GL_ACCOUNT_VIEW,
        )
        // Bounded by the platform-wide ceiling every other listing endpoint honours, rather than
        // a constant accounting would drift from, and refused here with a named code rather than
        // by an IllegalArgumentException escaping the adapter.
        val size = command.pageSize ?: pagination.defaultPageSize
        if (size !in 1..pagination.maxPageSize) {
            throw InvalidOperationException(
                code = INVALID_PAGE_SIZE,
                safeDetail = "A page must be between 1 and ${pagination.maxPageSize} rows.",
            )
        }
        return accounts
            .list(
                command.organisationId,
                command.afterCode,
                size,
                command.isControlAccount,
                command.search?.let(::requireSearchText),
            ).copy(pageSize = size)
    }

    /**
     * Returns the account's **ancestors**, root first, as one bounded read.
     *
     * The account itself is not included: `ancestorsOf` drops the anchor row. A caller building a
     * breadcrumb appends the account; a caller building a rollup chain does not want it twice.
     *
     * Ancestors rather than the subtree because the caller that needs this is a report deciding
     * where a figure rolls up to. The subtree read exists on the port for the same purpose in the
     * other direction and is not exposed here until something needs it.
     */
    @Transactional(readOnly = true)
    @GatedRead
    fun ancestry(
        organisationId: UUID,
        accountId: UUID,
        actorId: UUID,
    ): List<GlAccount> {
        permissions.requireTenantPermission(
            actorId,
            organisationId,
            AccountingPermissions.GL_ACCOUNT_VIEW,
        )
        requireAccount(organisationId, accountId)
        return accounts.ancestorsOf(organisationId, accountId).asReversed()
    }

    /**
     * Judges the placement of an amendment against the chart, **only when it moves the account**.
     *
     * Requiring an `ACTIVE` parent of every update would refuse the rename of an account whose
     * parent has since been withdrawn, and the release of a withdrawn control account's class
     * beneath a withdrawn header: neither moves anything, so neither has a placement to judge.
     */
    private fun validateMove(
        current: GlAccount,
        proposed: GlAccount,
    ) {
        if (proposed.parentAccountId != current.parentAccountId) {
            validatePlacement(proposed, existing = true)
        }
    }

    private fun validatePlacement(
        candidate: GlAccount,
        existing: Boolean,
    ) {
        val parentId = candidate.parentAccountId ?: return
        val parent =
            accounts.findById(candidate.organisationId, parentId)
                ?: throw ResourceNotFoundException(
                    code = ChartHierarchyPolicy.INVALID_PARENT,
                    safeDetail = "The parent general-ledger account does not exist.",
                )
        ChartHierarchyPolicy.requireAssignableParent(
            candidate,
            parent,
            accounts.ancestorsOf(candidate.organisationId, parent.id),
            subtreeHeightOfChild = if (existing) heightOf(candidate) else 1,
        )
    }

    /**
     * Serialises chart-structure changes for one tenant, for the whole transaction.
     *
     * Re-parenting is validated by reading the chart and then writing to it, and under the
     * repository's READ COMMITTED isolation those are two separate snapshots. Two concurrent moves
     * can therefore both pass validation and both commit: reparent A under B while reparenting B
     * under A, and each transaction's ancestry read predates the other's write. The schema catches
     * only the one-hop case, `chk_gl_account_not_own_parent`, so the multi-hop cycle
     * [ChartHierarchyPolicy] exists to prevent is exactly what lands.
     *
     * A tenant-scoped advisory lock is the cheap fix, and cheap because of what it is **not**
     * guarding. This is not the posting path: chart edits are rare administrative operations, so
     * serialising them per tenant costs nothing measurable, whereas ordering row locks over an
     * unbounded set of affected accounts would be intricate and easy to get subtly wrong. The lock
     * is transaction-scoped, so it releases at commit or rollback with no unlock path to forget.
     *
     * Taken before the read that validation depends on. Taken after it, the lock would exclude the
     * concurrent writer from a section whose premise had already been read outside it.
     *
     * Since #368 a parent has to be `ACTIVE`, so the same lock also orders a child's creation
     * against the deactivation of its parent, which takes it first
     * ([GlAccountLifecycleService.deactivate]): the child either commits before the deactivation
     * looks for live children, or waits and finds a parent that is no longer `ACTIVE`. And the
     * order is always this lock, then the account's own row lock, never the reverse.
     */
    private fun lockHierarchy(organisationId: UUID) {
        hierarchyLock.lockChartOfAccounts(organisationId)
    }

    /**
     * How many levels the account carries with it, itself included.
     *
     * Read for an update and not for a create, because a new account has nothing beneath it, and
     * without it the depth bound would measure only the parent's side of a move.
     */
    private fun heightOf(account: GlAccount): Int =
        accounts.subtreeHeightOf(account.organisationId, account.id)

    /**
     * Rejects an amendment the account's lifecycle state does not permit.
     *
     * Preserving the stored status is not enough to stop an amendment being a way around approval,
     * and an earlier revision relied on exactly that. Once the FSM exists, an actor holding only
     * `gl_account.update` could rewrite the code, placement, usage or posting flag of an account a
     * checker had already approved — the status stayed `ACTIVE`, so nothing was re-approved, but
     * what the checker approved is not what the ledger now has. A maker could do the same to their
     * own submission while it sat in `PENDING_APPROVAL`, so the checker approved a record that had
     * since changed underneath them.
     *
     * The rule by state:
     *
     * - `DRAFT` — anything, by its author only (#364). Nobody has approved it, so there is nothing
     *   to go around; the author check runs in [update] before this one. This is the only state in
     *   which the currency and the designation change (`V48`): both are approved with the account.
     * - `PENDING_APPROVAL` — nothing. The record is under review and must not move while it is.
     * - `ACTIVE` — the name and description only. Neither changes what posts to the account or
     *   where it rolls up, so neither needs a second pair of eyes; everything else does, and gets
     *   there by `DEACTIVATE` plus a fresh account, which is also what keeps history readable.
     * - `INACTIVE` — nothing, except releasing a control classification nothing was ever posted
     *   against; see [clearsControlClassification].
     *
     * **Position is part of what is approved, so it is frozen with the rest** (#368, COA-08):
     * the parent of an account that has left `DRAFT` never changes, by a name of its own
     * ([ChartHierarchyPolicy.POSITION_FROZEN]) rather than the generic refusal. Earlier comments
     * here and in [ChartHierarchyPolicy] said an approved account could be re-parented, which the
     * code never allowed, and it is as well that it did not: every roll-up, trial balance and
     * statement nests by the *live* parent chain, so moving an approved account re-nests the report
     * of periods already closed and delivered.
     */
    private fun requireAmendable(
        current: GlAccount,
        proposed: GlAccount,
        posted: Boolean,
    ) {
        if (current.status == GlAccountStatus.DRAFT) {
            return
        }
        if (proposed.parentAccountId != current.parentAccountId) {
            throw ConflictException(
                code = ChartHierarchyPolicy.POSITION_FROZEN,
                safeDetail =
                    "An account's place in the chart is fixed once it has been submitted for " +
                        "approval; deactivate it and create its replacement under the new parent.",
            )
        }
        val presentationOnly =
            proposed ==
                current.copy(
                    name = proposed.name,
                    description = proposed.description,
                    isMonetary = proposed.isMonetary,
                    balanceWatch = proposed.balanceWatch,
                )
        if (current.status == GlAccountStatus.ACTIVE && presentationOnly) {
            currencies.requireMonetaryFlagCorrectable(current, proposed)
            return
        }
        if (current.status == GlAccountStatus.INACTIVE &&
            clearsControlClassification(current, proposed)
        ) {
            requireNoPostedHistory(current, posted)
            return
        }
        throw ConflictException(
            code = PostingErrorCodes.GL_ACCOUNT_NOT_AMENDABLE,
            safeDetail =
                if (current.status == GlAccountStatus.ACTIVE) {
                    "An approved account accepts only a name or description change; " +
                        "deactivate it and create its replacement instead."
                } else {
                    "A ${current.status} general-ledger account accepts no change except " +
                        "releasing its control-account classification."
                },
        )
    }

    /**
     * The one amendment a withdrawn account still accepts: giving up its sub-ledger class.
     *
     * `uq_gl_account_control_kind` holds the class for the life of the row, and it has to: a
     * `SubledgerProofQuery` names the class rather than the account, so a second classified account
     * — even a deactivated one — could be proven against an aggregate that is not its own. Without
     * this escape hatch that permanence became a trap, because an approved account otherwise takes
     * only a name or description change and a withdrawn one took none at all: a tenant that
     * classified the wrong account could never configure a replacement for that class.
     *
     * So the class is released rather than reassigned, and only from `INACTIVE`. Withdrawing the
     * account first is the control: deactivation is a maker-checker transition with its own `HIGH`
     * audit event, so a live control account cannot be quietly de-classified out from under the
     * proofs that depend on it. The replacement is then created and approved as any other account.
     *
     * Releasing the class is the **only** thing this permits: the proposal must equal the stored
     * account with the classification removed and nothing else touched, so a withdrawn account
     * cannot use the escape hatch to change its code, class or usage on the way out. And it is
     * permitted only while nothing has posted to the account - [requireNoPostedHistory].
     */
    private fun clearsControlClassification(
        current: GlAccount,
        proposed: GlAccount,
    ): Boolean =
        current.isControlAccount &&
            proposed == current.copy(isControlAccount = false, controlSubledgerKind = null)

    /**
     * The escape hatch is for a mis-classification caught before it carried anything.
     *
     * `INV-14` compares a class's whole sub-ledger aggregate against *the* control account of that
     * class, which `findControlAccountFor` resolves to one row. Releasing the class from an account
     * that has posted lines leaves that balance outside the class while the sub-ledger positions
     * behind it stay inside the aggregate, so every later proof reports a `BREAK` of exactly the
     * released account's balance - permanently, and against a replacement that was never out.
     *
     * So a classification that has carried postings stays on the account that carried them. A
     * tenant in that position needs the positions moved and the balance transferred, which is a
     * migration rather than an amendment, and refusing here is what stops it being attempted as
     * one. Catching the mis-classification while the account is still unposted remains cheap.
     */
    private fun requireNoPostedHistory(
        current: GlAccount,
        posted: Boolean,
    ) {
        if (!posted) {
            return
        }
        throw ConflictException(
            code = PostingErrorCodes.CONTROL_ACCOUNT_HAS_HISTORY,
            safeDetail =
                "Account ${current.code.value} has posted journal lines, so it keeps its " +
                    "control classification: releasing it would leave that balance outside " +
                    "the class and every later reconciliation of the class would break.",
        )
    }

    /**
     * Runs a write, turning a `uq_gl_account_organisation_code`, `uq_gl_account_control_kind` or
     * `uq_gl_account_designation` violation into the published conflict for whichever index the
     * database named.
     *
     * [requireCodeAvailable] and [requireControlClassUnclaimed] are courtesies, not the checks. Two
     * requests creating or renaming to the same code, or classifying two accounts as the control
     * account for one sub-ledger class, can both see their lookup return nothing and both proceed;
     * the loser then fails the unique index. Without this translation it reaches the caller as an
     * infrastructure exception — a 500 — for a case the contract documents by name. The database is
     * the authority on uniqueness; the prechecks only make the common case a friendlier error than
     * a constraint name.
     */
    private fun <T> translatingUniqueViolation(write: () -> T): T =
        try {
            write()
        } catch (ex: DuplicateKeyException) {
            val names = { index: String ->
                generateSequence<Throwable>(ex) { it.cause }
                    .any { it.message?.contains(index) == true }
            }
            if (names(DESIGNATION_INDEX)) {
                throw ConflictException(
                    code = PostingErrorCodes.GL_ACCOUNT_DESIGNATION_TAKEN,
                    safeDetail =
                        "Another account of this organisation already holds that designation.",
                    cause = ex,
                )
            }
            if (names(CONTROL_KIND_INDEX)) {
                throw ConflictException(
                    code = PostingErrorCodes.CONTROL_ACCOUNT_DUPLICATE,
                    safeDetail =
                        "This organisation already has a control account for that sub-ledger " +
                            "class in that currency.",
                    cause = ex,
                )
            }
            throw ConflictException(
                code = DUPLICATE_CODE,
                safeDetail = "An account with that code already exists in this organisation.",
                cause = ex,
            )
        }

    /**
     * Refuses a second control account for a sub-ledger class and currency the tenant has already
     * classified.
     *
     * A [com.finaxis.platform.accounting.SubledgerProofQuery] names the class and the currency of
     * the aggregate, not the account, so two control accounts of one pair would both be proven
     * against the same aggregate and at least one verdict would be silently wrong. A tenant may
     * hold one per currency (ADR 0056). `uq_gl_account_control_kind` enforces it; this states it
     * first, and names the account already holding the pair so the caller can act on the answer.
     */
    private fun requireControlClassUnclaimed(
        candidate: GlAccount,
        currentAccountId: UUID?,
    ) {
        val kind = candidate.controlSubledgerKind ?: return
        val holder =
            accounts.findControlAccountFor(
                candidate.organisationId,
                kind,
                candidate.currencyCode,
            )
        if (holder != null && holder.id != currentAccountId) {
            throw ConflictException(
                code = PostingErrorCodes.CONTROL_ACCOUNT_DUPLICATE,
                safeDetail =
                    "Account ${holder.code.value} is already this organisation's $kind control " +
                        "account in ${candidate.currencyCode}.",
            )
        }
    }

    private fun requireCodeAvailable(
        organisationId: UUID,
        code: AccountCode,
    ) {
        if (accounts.findByCode(organisationId, code) != null) {
            throw ConflictException(
                code = DUPLICATE_CODE,
                safeDetail = "An account with that code already exists in this organisation.",
            )
        }
    }

    private fun requireAccount(
        organisationId: UUID,
        accountId: UUID,
    ): GlAccount =
        accounts.findById(organisationId, accountId)
            ?: throw ResourceNotFoundException(
                code = NOT_FOUND,
                safeDetail = "The general-ledger account does not exist.",
            )

    private companion object {
        const val NOT_FOUND = "accounting.gl_account_not_found"
        const val DUPLICATE_CODE = "accounting.gl_account_duplicate_code"
        const val STALE_ACCOUNT = "accounting.gl_account_stale"
        const val INVALID_PAGE_SIZE = "accounting.gl_account_invalid_page_size"

        /**
         * The index name PostgreSQL puts in the violation message, so the translation can tell a
         * duplicate control class from a duplicate account code.
         */
        const val CONTROL_KIND_INDEX = "uq_gl_account_control_kind"

        /** The index that holds one live account per designation per tenant (`V48`). */
        const val DESIGNATION_INDEX = "uq_gl_account_designation"

        /**
         * Stands in while the candidate is validated, and is never written.
         *
         * `create` builds a [GlAccount] purely so [ChartHierarchyPolicy] can validate it as a
         * value, then hands a [NewGlAccount] to the store — which has no id field at all, so the
         * database default generates the real one. The nil UUID is used rather than a random one
         * so that a leak would be obvious rather than plausible.
         */
        val PLACEHOLDER_ID: UUID = UUID(0L, 0L)
    }
}

/**
 * Request to add an account to the chart. Status is always `DRAFT`; it is not a parameter.
 *
 * There is no `normalBalance`. It is a total function of [accountClass] and [isContraAccount] —
 * a generated column in the schema and a derived property on [GlAccount] — so a caller supplying it
 * could only agree or be wrong. An earlier revision accepted it, defaulted it to the class-implied
 * side whether or not the contra flag was set, and so created every contra account on the wrong
 * side of the ledger.
 *
 * [currencyCode] left out is the tenant's functional currency, the common case (`V48`); an explicit
 * one must be an ISO 4217 settlement currency. [isMonetary] left out is `true` for an `ASSET` or a
 * `LIABILITY` and `false` otherwise (`V54`, ADR 0055 decision 2); `true` on any other class is
 * refused.
 */
data class CreateGlAccountCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val code: AccountCode,
    val name: String,
    val accountClass: AccountClass,
    val usage: AccountUsage,
    val parentAccountId: UUID? = null,
    val description: String? = null,
    val isContraAccount: Boolean = false,
    val manualPostingAllowed: Boolean = false,
    val isControlAccount: Boolean = false,
    val controlSubledgerKind: ControlSubledgerKind? = null,
    val currencyCode: String? = null,
    val designation: GlAccountDesignation? = null,
    val isMonetary: Boolean? = null,
    val balanceWatch: BalanceWatchKind? = null,
)

/**
 * Request to change an account.
 *
 * A field left `null` leaves the stored value alone — except for the two where `null` is itself a
 * value a caller may want to assign, which take a [Patch] instead. Collapsing "say nothing" and
 * "set it to null" into one representation made two documented operations unreachable: an account
 * could never be moved back to the root of the chart, because `parentAccountId = null` read as
 * *keep the current parent*, and a description could never be cleared once set. A designation is
 * the third: assigning `null` removes it. The currency and the designation change only while the
 * account is `DRAFT` (`V48`). [isMonetary] changes in `DRAFT`, and on an `ACTIVE` account until its
 * first revaluation line exists (`V54`). [balanceWatch] (`V56`, #449) takes a [Patch], since
 * assigning `null` removes the tag; it changes in `DRAFT` and on an `ACTIVE` account, as a
 * monitoring tag moves no posting.
 */
data class UpdateGlAccountCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val accountId: UUID,
    val code: AccountCode? = null,
    val name: String? = null,
    val description: Patch<String?> = Patch.Unchanged,
    val usage: AccountUsage? = null,
    val parentAccountId: Patch<UUID?> = Patch.Unchanged,
    val manualPostingAllowed: Boolean? = null,
    val isControlAccount: Boolean? = null,
    val controlSubledgerKind: Patch<ControlSubledgerKind?> = Patch.Unchanged,
    val currencyCode: String? = null,
    val designation: Patch<GlAccountDesignation?> = Patch.Unchanged,
    val isMonetary: Boolean? = null,
    val balanceWatch: Patch<BalanceWatchKind?> = Patch.Unchanged,
)

/**
 * A patch field: *say nothing* and *assign this value, which may be null*, told apart.
 *
 * Needed only where `null` is a meaningful assignment. For a field whose stored value can never be
 * null — a code, a name, a usage — a nullable parameter already says "unchanged" unambiguously, and
 * wrapping it would be ceremony.
 */
sealed interface Patch<out T> {
    /** The caller said nothing about this field. */
    data object Unchanged : Patch<Nothing>

    /** The caller assigned [value], which may be null. */
    data class Set<out T>(
        val value: T,
    ) : Patch<T>
}

/** Resolves a [Patch] against the stored value: [current] unless the caller assigned something. */
fun <T> Patch<T>.orKeep(current: T): T =
    when (this) {
        is Patch.Set -> value
        Patch.Unchanged -> current
    }

/**
 * Request for one bounded page of the chart. A null [pageSize] takes the platform default
 * (`finaxis.pagination.default-page-size`), and a size above `max-page-size` is refused. A
 * non-null [isControlAccount] keeps only accounts whose control flag equals it, so `true` lists
 * the control accounts a reconciliation can run against (ADR 0051, Q6). A non-null [search] is
 * trimmed, is then 1 to 100 characters, and keeps only the accounts whose code starts with it or
 * whose name contains it, ignoring case.
 */
data class ListGlAccountsCommand(
    val organisationId: UUID,
    val actorId: UUID,
    val afterCode: AccountCode? = null,
    val pageSize: Int? = null,
    val isControlAccount: Boolean? = null,
    val search: String? = null,
)

private const val HEADER_NOT_POSTABLE = "accounting.gl_account_header_not_postable"

private const val MAX_SEARCH_LENGTH = 100

/** The trimmed search text, refused unless it is 1 to [MAX_SEARCH_LENGTH] characters. */
private fun requireSearchText(raw: String): String {
    val text = raw.trim()
    if (text.codePointCount(0, text.length) !in 1..MAX_SEARCH_LENGTH) {
        throw InvalidRequestException(
            code = "invalid_parameter",
            safeDetail = "The search text must be 1 to $MAX_SEARCH_LENGTH characters.",
        )
    }
    return text
}

/**
 * Rejects a header account that also claims to accept manual entries.
 *
 * `V6` enforces the same pairing in `chk_gl_account_manual_posting`. Without this check the
 * combination reaches the database and surfaces as an untranslated
 * `DataIntegrityViolationException` — a 500 with no stable code, while every other chart rule
 * is refused with a named one.
 *
 * There is no companion normal-balance check any more, and its absence is the fix rather than
 * an omission. `normal_balance` is a generated column and [GlAccount.normalBalance] derives the
 * same value, so the pairing cannot be stated wrongly. The check that used to live here read
 * `!isContraAccount && normalBalance != implied`, which mirrored a schema constraint that was
 * itself a disjunction: both let a contra asset carry a debit balance.
 */
private fun requireManualPostingMatchesUsage(candidate: GlAccount) {
    if (candidate.usage == AccountUsage.HEADER && candidate.manualPostingAllowed) {
        throw InvalidOperationException(
            code = HEADER_NOT_POSTABLE,
            safeDetail = "A header account cannot accept manual journal entries.",
        )
    }
}

/**
 * Rejects a control-account classification the schema would refuse, with a named code.
 *
 * A control account is postable, carries exactly one sub-ledger kind, and never takes a manual
 * entry - a hand-written line into a control account breaks its reconciliation by definition
 * (`INV-14`). `V9` enforces the same three pairings; this states them first.
 */
private fun requireControlClassificationConsistent(candidate: GlAccount) {
    val kindPresent = candidate.controlSubledgerKind != null
    val consistent =
        candidate.isControlAccount == kindPresent &&
            (!candidate.isControlAccount || candidate.usage == AccountUsage.POSTABLE) &&
            (!candidate.isControlAccount || !candidate.manualPostingAllowed)
    if (!consistent) {
        throw InvalidOperationException(
            code = PostingErrorCodes.CONTROL_ACCOUNT_INVALID,
            safeDetail =
                "A control account is a postable account with exactly one sub-ledger kind " +
                    "and no manual posting.",
        )
    }
}

/** The row [GlAccount] becomes when it is created: its identity fields and who made it. */
private fun GlAccount.toNewAccount(actorId: UUID) =
    NewGlAccount(
        organisationId = organisationId,
        code = code,
        name = name,
        accountClass = accountClass,
        usage = usage,
        status = status,
        actorId = actorId,
        currencyCode = currencyCode,
        parentAccountId = parentAccountId,
        description = description,
        isContraAccount = isContraAccount,
        manualPostingAllowed = manualPostingAllowed,
        isControlAccount = isControlAccount,
        controlSubledgerKind = controlSubledgerKind,
        designation = designation,
        isMonetary = isMonetary,
        balanceWatch = balanceWatch,
    )

/**
 * The account [command] proposes, each field the caller named laid over this one. The status is
 * carried over, never taken from the caller. [currencyCode] is the command's, already validated.
 */
private fun GlAccount.amendedBy(
    command: UpdateGlAccountCommand,
    currencyCode: String?,
) = copy(
    code = command.code ?: code,
    name = command.name ?: name,
    description = command.description.orKeep(description),
    usage = command.usage ?: usage,
    parentAccountId = command.parentAccountId.orKeep(parentAccountId),
    manualPostingAllowed = command.manualPostingAllowed ?: manualPostingAllowed,
    isControlAccount = command.isControlAccount ?: isControlAccount,
    controlSubledgerKind = command.controlSubledgerKind.orKeep(controlSubledgerKind),
    currencyCode = currencyCode ?: this.currencyCode,
    designation = command.designation.orKeep(designation),
    isMonetary = command.isMonetary ?: isMonetary,
    balanceWatch = command.balanceWatch.orKeep(balanceWatch),
)
