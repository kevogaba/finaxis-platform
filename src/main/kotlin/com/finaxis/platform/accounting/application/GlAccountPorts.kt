package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.domain.ChartHierarchyPolicy
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.GlAccountTransition
import java.util.UUID

/**
 * A bounded page of chart-of-accounts rows.
 *
 * Keyset rather than offset, because the chart is read by code order and an offset page shifts
 * under a concurrent insert. [nextCursor] is the last row's code; passing it back resumes after it.
 * [pageSize] is the size the service applied (a store leaves it 0; `ChartOfAccountsService.list`
 * stamps it), so a caller that sent none learns the platform default.
 */
data class GlAccountPage(
    val accounts: List<GlAccount>,
    val nextCursor: AccountCode?,
    val pageSize: Int = 0,
)

/**
 * Read port for the chart of accounts.
 *
 * Returns domain types, never generated jOOQ records: nothing outside
 * `accounting.adapter.outbound.persistence` may depend on a generated accounting table, and
 * `AccountingBoundaryRuleTests` enforces it. Every method is organisation-scoped by parameter
 * rather than by ambient context, so a caller cannot forget the tenant.
 */
@Suppress("TooManyFunctions")
interface GlAccountStore {
    /** Finds one account by id within a tenant, or null. */
    fun findById(
        organisationId: UUID,
        accountId: UUID,
    ): GlAccount?

    /**
     * Finds the account a tenant-unique code names, or null. A `CANCELLED` draft has freed its code
     * (#390) and is never the answer.
     */
    fun findByCode(
        organisationId: UUID,
        code: AccountCode,
    ): GlAccount?

    /**
     * Finds the live accounts the codes name, keyed by code, in **one** statement (#520). A code
     * that names no live account is absent; a `CANCELLED` draft is never an answer (#390). Bounded
     * by the caller: an opening batch carries at most 2,000 lines.
     */
    fun findByCodes(
        organisationId: UUID,
        codes: Set<String>,
    ): Map<String, GlAccount>

    /**
     * Finds the live accounts the ids name, keyed by id, in **one** statement (#520). An id that
     * names no account of the tenant, or a `CANCELLED` one, is absent.
     */
    fun findByIds(
        organisationId: UUID,
        ids: Set<UUID>,
    ): Map<UUID, GlAccount>

    /**
     * Finds the tenant's control account for one subsidiary-ledger class **in one currency**, or
     * null.
     *
     * At most one can exist: `uq_gl_account_control_kind` is unique over the class and the
     * currency (`V52`, ADR 0056). A [com.finaxis.platform.accounting.SubledgerProofQuery] names the
     * class and the currency the aggregate is denominated in rather than the account, so a second
     * control account of the same pair would be proven against an aggregate that is not its own
     * (`INV-14`). Served by that index.
     */
    fun findControlAccountFor(
        organisationId: UUID,
        kind: ControlSubledgerKind,
        currencyCode: String,
    ): GlAccount?

    /**
     * Finds the tenant's account holding [designation] that is not `CANCELLED`, or null.
     *
     * At most one can exist: `uq_gl_account_designation` is unique over exactly those rows (`V48`),
     * and serves this read.
     */
    fun findDesignated(
        organisationId: UUID,
        designation: GlAccountDesignation,
    ): GlAccount?

    /**
     * Returns [accountId]'s ancestors, nearest parent first, in **one** statement.
     *
     * A recursive CTE rather than a loop of parent lookups: the loop is the N+1 issue #37 forbids,
     * and at a depth bound of [ChartHierarchyPolicy.MAX_DEPTH] the recursion is a handful of index
     * lookups. The descent is bounded in SQL as well as by the policy, so a corrupted parent chain
     * terminates rather than spinning.
     */
    fun ancestorsOf(
        organisationId: UUID,
        accountId: UUID,
    ): List<GlAccount>

    /**
     * Returns how many levels [accountId] carries with it, itself counted as one, not counting a
     * `CANCELLED` descendant (#405), which is not live and accepts no change.
     *
     * A leaf is 1, a parent of leaves is 2. Bounded by [ChartHierarchyPolicy.MAX_DEPTH], so a
     * corrupted parent chain terminates rather than spinning.
     *
     * A **height**, not the subtree. An earlier revision returned every descendant as
     * `subtreeOf(...): List<GlAccount>` and the one caller reduced it to this single number in
     * Kotlin. That made an unbounded read out of a bounded question - a header account near the
     * root of a large chart returns thousands of rows, which `INV-15` forbids for exactly this
     * reason - and it hydrated a full [GlAccount] per row to look at nothing but its parent id.
     * PostgreSQL computes the depth in the same recursive statement either way.
     */
    fun subtreeHeightOf(
        organisationId: UUID,
        accountId: UUID,
    ): Int

    /**
     * Takes an exclusive row lock on the account and returns it as read **under** that lock.
     *
     * Returns null when no such row exists for that tenant. The freshly read snapshot is returned
     * rather than a boolean on purpose, as `FiscalPeriodStateStore.lockForStateChange` also does:
     * a caller handed only "the lock was taken" would carry on validating against the snapshot it
     * read before the lock, which is the race the lock exists to close.
     *
     * A lifecycle transition needs this, and not only for the account's own status. The
     * maker-checker control reads `gl_account_transition_log`, so it looks independent of the
     * account row — but every transition writes that log while holding this lock, so holding it is
     * what makes "the most recent submitter" a stable answer for the rest of the transaction.
     * Without it, an approval whose lookup runs while the submission is still uncommitted resolves
     * no submitter at all, and then approves the very submission that commits underneath it.
     */
    fun lockForStateChange(
        organisationId: UUID,
        accountId: UUID,
    ): GlAccount?

    /**
     * Takes a shared row lock on the account and returns it as read **under** that lock, or null
     * when no such row exists for that tenant.
     *
     * The posting-time counterpart to [lockForStateChange]: many postings hold this lock on the
     * same account concurrently without excluding each other, the way [PostingPeriodResolver]
     * holds a shared lock on an open fiscal period. Any one of them still excludes a lifecycle
     * transition taking [lockForStateChange]'s exclusive lock on the same row, and is excluded by
     * one already in progress. That closes the account-eligibility race from both sides: the
     * account cannot be deactivated, or have its code, class or usage changed, between this read
     * and the journal line
     * that follows it.
     */
    fun lockForPosting(
        organisationId: UUID,
        accountId: UUID,
    ): GlAccount?

    /**
     * True when the account is named by a leg of an *approved* posting-rule version - `ACTIVE`,
     * `SUPERSEDED` or `RETIRED`.
     *
     * Answers *"would deactivating this account break a rule a posting could resolve through"*,
     * which `idx_posting_rule_leg_account` exists to serve. `SUPERSEDED` and `RETIRED` versions
     * still govern a backdated posting whose date falls inside their effective window (see
     * `PostingRuleVersion.governs`), so they count too; only an account referenced solely by a
     * `DRAFT` or `PENDING_APPROVAL` version is truly unreachable by the resolver.
     */
    fun hasActivePostingRuleLegs(
        organisationId: UUID,
        accountId: UUID,
    ): Boolean

    /**
     * True when an `APPROVED` account mapping set maps a role to the account (#518, ADR 0061 A6).
     *
     * Only `APPROVED` counts: a retired set resolves no new posting, and a draft or a pending set
     * is not yet a mapping any posting could resolve. Deactivation asks this beside
     * [hasActivePostingRuleLegs], so an account a live role depends on is kept until the set that
     * maps it is retired.
     */
    fun isMappedByApprovedSet(
        organisationId: UUID,
        accountId: UUID,
    ): Boolean

    /**
     * True when the account has at least one child that is not `CANCELLED`.
     *
     * An `INACTIVE` child counts: it was approved and used, so the parent's identity is frozen by
     * it. A cancelled draft (#390) does not (#405): it was never approved, never holds a line, and
     * frees its code, so it records no history against its parent.
     */
    fun hasChildren(
        organisationId: UUID,
        accountId: UUID,
    ): Boolean

    /**
     * True when the account has at least one child that is neither `INACTIVE` nor `CANCELLED`: a
     * `DRAFT`, `PENDING_APPROVAL` or `ACTIVE` child, which still has a place in the chart to lose
     * (#368). A cancelled draft (#390) is as terminal as a withdrawn account.
     *
     * The question deactivation asks, where [hasChildren] is the one the identity freeze asks: an
     * `INACTIVE` child is terminal and out of use, so a header whose children have all been
     * withdrawn may itself be withdrawn, but one with a child still being drafted, reviewed or
     * posted to may not. Served by `idx_gl_account_parent`, an existence probe and never a count.
     */
    fun hasLiveChildren(
        organisationId: UUID,
        accountId: UUID,
    ): Boolean

    /**
     * True when the tenant has any account that is not `CANCELLED` (#523): a chart-template
     * adoption is refused once the chart has started. An existence probe, never a count.
     */
    fun hasLiveAccounts(organisationId: UUID): Boolean

    /**
     * True when a manual-journal draft in `DRAFT` or `PENDING_APPROVAL` has a line on the account.
     *
     * Such a draft is work in flight that deactivation would strand: its approval posts through
     * the engine, which refuses a new posting to an inactive account. A `POSTED` journal is in the
     * ledger and a `CANCELLED` one is over, so neither counts. Served by
     * `idx_manual_journal_line_account`, whose justification in the ERD is exactly this question:
     * an existence probe and never a count.
     */
    fun hasOpenManualJournalLines(
        organisationId: UUID,
        accountId: UUID,
    ): Boolean

    /**
     * True when at least one journal line has ever posted to the account.
     *
     * The other half of *"has been used"*, answerable now that `journal_line` exists: an account
     * with a line has financial history recorded against its code, class and usage, and
     * `ChartHierarchyPolicy` freezes all three. One bounded existence probe over the read-path
     * index, never a count.
     */
    fun hasJournalLines(
        organisationId: UUID,
        accountId: UUID,
    ): Boolean

    /**
     * True when at least one revaluation run has ever considered the account (`V54`, ADR 0055
     * decision 2), a zero adjustment included. From then on its `is_monetary` flag is fixed,
     * because changing it would rewrite what a closed period was revalued on. One bounded
     * existence probe over `idx_fx_revaluation_line_account`.
     */
    fun hasRevaluationLines(
        organisationId: UUID,
        accountId: UUID,
    ): Boolean

    /**
     * Lists a tenant's chart in code order, from [afterCode] exclusive, at most [pageSize] rows.
     * A `CANCELLED` draft is not part of the chart and is not listed (#390); it stays readable by
     * id. [filter] narrows the page, keeping the keyset by code.
     *
     * There is no unpaginated variant on purpose: `INV-15` requires every accounting query to be
     * bounded, and an "all accounts" method is how that gets quietly broken.
     */
    fun list(
        organisationId: UUID,
        afterCode: AccountCode?,
        pageSize: Int,
        filter: GlAccountFilter = GlAccountFilter(),
    ): GlAccountPage
}

/**
 * Which accounts of the chart a page keeps; a null filter keeps every account, and the ones given
 * combine. [isControlAccount] `true` keeps the control accounts a reconciliation can run against
 * (ADR 0051, Q6). [search] keeps the accounts whose code starts with it or whose name contains it,
 * ignoring case; `%` and `_` in it are ordinary characters.
 */
data class GlAccountFilter(
    val isControlAccount: Boolean? = null,
    val search: String? = null,
    val status: GlAccountStatus? = null,
    val accountClass: AccountClass? = null,
    val usage: AccountUsage? = null,
    val currencyCode: String? = null,
    val balanceWatch: BalanceWatchKind? = null,
)

/**
 * Write port for the chart of accounts.
 *
 * Separate from [GlAccountStore] because the two are held to different rules: a read is bounded and
 * tenant-filtered, a write is optimistic and cannot touch a status except through [updateStatus].
 */
interface GlAccountWriteStore {
    /** Inserts a new account and returns it with its generated id. */
    fun create(account: NewGlAccount): GlAccount

    /**
     * Replaces the **editable** fields of an existing account; false when the row version moved.
     *
     * Deliberately cannot write `status`: moving between statuses is a transition, and an edit path
     * that also wrote the status would be a way around the approval that transition requires. Use
     * [updateStatus] for that.
     */
    fun update(
        account: GlAccount,
        actorId: UUID,
    ): Boolean

    // Port signature shared with the persistence adapter; a parameter object is a separate change.

    /**
     * Moves an account's status, and only its status, as a compare-and-set on [from]. The one
     * exception: a move to `CANCELLED` also releases a control classification (#390), so a
     * cancelled draft never holds a sub-ledger class.
     *
     * Conditioning the write on the status the caller observed makes a concurrent double transition
     * fail instead of both succeeding — two approvals of the same account, or an approval racing a
     * deactivation. It needs no row lock precisely because the condition *is* the check, and it
     * returns false rather than throwing so the caller can name the conflict in its own vocabulary.
     */
    @Suppress("LongParameterList")
    fun updateStatus(
        organisationId: UUID,
        accountId: UUID,
        from: GlAccountStatus,
        to: GlAccountStatus,
        reason: String?,
        actorId: UUID,
    ): Boolean
}

/**
 * A chart-of-accounts row before the database has given it an identity.
 *
 * Deliberately not a [GlAccount] with a null id: the identifier convention is that the database
 * default generates it and the application reads it back, so a type that cannot carry an id is
 * what keeps a caller from supplying one. [currencyCode] has no default, as the column has none
 * (`V48`): the caller has already resolved an omitted currency to the functional one.
 */
data class NewGlAccount(
    val organisationId: UUID,
    val code: AccountCode,
    val name: String,
    val accountClass: AccountClass,
    val usage: AccountUsage,
    val status: GlAccountStatus,
    val actorId: UUID,
    val currencyCode: String,
    val parentAccountId: UUID? = null,
    val description: String? = null,
    val isContraAccount: Boolean = false,
    val manualPostingAllowed: Boolean = false,
    val isControlAccount: Boolean = false,
    val controlSubledgerKind: ControlSubledgerKind? = null,
    val designation: GlAccountDesignation? = null,
    val isMonetary: Boolean = false,
    val balanceWatch: BalanceWatchKind? = null,
)

/**
 * Who performed a given transition on a GL account last.
 *
 * Exists so approval can require a different actor from the one who submitted, which is what
 * *"the maker cannot approve the same critical change they submitted"* means in practice. The
 * answer lives in `gl_account_transition_log`, so the accounting transition-log writer implements
 * this — the account row's `updated_by` only says who moved it last, which is a different question
 * once an account has been submitted, rejected and resubmitted.
 */
interface GlAccountMakerResolver {
    /** The actor of the most recent [transition] on the account, or null when it never happened. */
    fun lastActorFor(
        organisationId: UUID,
        accountId: UUID,
        transition: GlAccountTransition,
    ): UUID?

    /**
     * The account's author, `gl_account.created_by`, or null when the account does not exist in
     * the tenant (#364). Only the author amends or submits a `DRAFT`, and the author never
     * approves.
     */
    fun authorOf(
        organisationId: UUID,
        accountId: UUID,
    ): UUID?
}
