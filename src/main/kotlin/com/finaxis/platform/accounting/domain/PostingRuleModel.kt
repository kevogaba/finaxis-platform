package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.transitions.TransitionDefinition
import com.finaxis.platform.common.transitions.TransitionGraph
import com.finaxis.platform.common.transitions.Transitionable
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The posting-rule-version lifecycle, matching `chk_posting_rule_version_status` exactly.
 *
 * Rejection returns a version to [DRAFT] with a reason; there is no terminal rejected state, for
 * the same reason the chart of accounts has none. Three statuses are *approved* - [ACTIVE],
 * [SUPERSEDED] and [RETIRED] - and all three resolve a posting whose date falls inside the
 * version's effective range; the status records how the window came to be closed, not whether the
 * version may govern the dates it covers.
 */
enum class PostingRuleVersionStatus {
    /** Being prepared. The only state in which legs and the effective-from date may change. */
    DRAFT,

    /** Submitted and awaiting a checker who is not the maker. */
    PENDING_APPROVAL,

    /** Approved and the rule's current head. */
    ACTIVE,

    /** Closed by a successor version's activation. */
    SUPERSEDED,

    /** Closed deliberately with no successor. */
    RETIRED,

    /**
     * Withdrawn while still a draft, so it never governed anything and never will. Terminal, and
     * the only way a draft whose author can no longer act on it stops blocking its rule's next
     * version (issue #127).
     */
    CANCELLED,

    ;

    /** Whether the version has been approved and may resolve postings inside its window. */
    val isApproved: Boolean
        get() = this == ACTIVE || this == SUPERSEDED || this == RETIRED
}

/** The named state changes a posting-rule version can undergo. */
enum class PostingRuleVersionTransition {
    /** Draft to awaiting a checker. The maker's act. */
    SUBMIT,

    /** Awaiting a checker to in force. The checker's act, and never the maker's. */
    APPROVE,

    /** Awaiting a checker back to draft, with a reason. */
    REJECT,

    /** In force to closed by a successor. Performed by the successor's activation, not by hand. */
    SUPERSEDE,

    /** In force to closed with no successor. */
    RETIRE,

    /** Draft to withdrawn, with a reason: by its author, or by a checker recovering an orphan. */
    CANCEL,
}

/** A posting-rule version as the transition executor sees it. */
class PostingRuleVersionAggregate(
    val versionId: UUID,
    initialStatus: PostingRuleVersionStatus,
) : Transitionable<PostingRuleVersionStatus> {
    override val aggregateId: String = versionId.toString()

    override val aggregateType: String = AGGREGATE_TYPE

    override var state: PostingRuleVersionStatus = initialStatus
        private set

    override fun transitionTo(state: PostingRuleVersionStatus) {
        this.state = state
    }

    /** Identifies posting-rule-version rows in the dispatching transition-log repository. */
    companion object {
        const val AGGREGATE_TYPE = "POSTING_RULE_VERSION"
    }
}

/**
 * The posting-rule-version state machine.
 *
 * `SUPERSEDE` and `RETIRE` both leave `ACTIVE`, and both are one-way: a closed version's window is
 * history, and re-opening it would let a rule govern dates it did not govern when postings were
 * made on them. A correction to a closed version is a new version. No `eventFactories`, for the
 * reason the other accounting graphs give: nothing outside accounting consumes a rule change.
 */
object PostingRuleVersionLifecycle {
    /** The declared transitions, as the executor consumes them. */
    val GRAPH: TransitionGraph<
        PostingRuleVersionStatus,
        PostingRuleVersionTransition,
        PostingRuleVersionAggregate,
    > =
        TransitionGraph(
            listOf(
                definition(
                    PostingRuleVersionTransition.SUBMIT,
                    PostingRuleVersionStatus.DRAFT,
                    PostingRuleVersionStatus.PENDING_APPROVAL,
                ),
                definition(
                    PostingRuleVersionTransition.APPROVE,
                    PostingRuleVersionStatus.PENDING_APPROVAL,
                    PostingRuleVersionStatus.ACTIVE,
                ),
                definition(
                    PostingRuleVersionTransition.REJECT,
                    PostingRuleVersionStatus.PENDING_APPROVAL,
                    PostingRuleVersionStatus.DRAFT,
                ),
                definition(
                    PostingRuleVersionTransition.SUPERSEDE,
                    PostingRuleVersionStatus.ACTIVE,
                    PostingRuleVersionStatus.SUPERSEDED,
                ),
                definition(
                    PostingRuleVersionTransition.RETIRE,
                    PostingRuleVersionStatus.ACTIVE,
                    PostingRuleVersionStatus.RETIRED,
                ),
                definition(
                    PostingRuleVersionTransition.CANCEL,
                    PostingRuleVersionStatus.DRAFT,
                    PostingRuleVersionStatus.CANCELLED,
                ),
            ),
        )

    private fun definition(
        transition: PostingRuleVersionTransition,
        from: PostingRuleVersionStatus,
        to: PostingRuleVersionStatus,
    ) = TransitionDefinition<
        PostingRuleVersionStatus,
        PostingRuleVersionTransition,
        PostingRuleVersionAggregate,
    >(transition = transition, from = from, to = to)
}

/**
 * A posting rule: the tenant's answer to one financial event, selected by the event and two
 * optional dimensions. Carries no status; its versions do.
 */
data class PostingRule(
    val id: UUID,
    val organisationId: UUID,
    val code: String,
    val name: String,
    val description: String?,
    val selector: PostingRuleSelector,
    val rowVersion: Long = 0,
)

/**
 * What a rule answers. [productClass] and [currencyCode] are optional dimensions; null means
 * *any*. [specificity] orders candidate rules when more than one matches an intent.
 */
data class PostingRuleSelector(
    val eventCode: String,
    val productClass: String? = null,
    val currencyCode: String? = null,
) {
    /** How many optional dimensions the selector pins: 0, 1 or 2. */
    val specificity: Int
        get() = listOfNotNull(productClass, currencyCode).size

    /** Whether this selector applies to an intent with the given dimensions. */
    fun matches(
        eventCode: String,
        productClass: String?,
        currencyCode: String,
    ): Boolean =
        this.eventCode == eventCode &&
            (this.productClass == null || this.productClass == productClass) &&
            governsCurrency(currencyCode)

    /**
     * Whether some intent is matched by both this selector and [other]: the same event, and for
     * each optional dimension either side leaving it open or both pinning the same value.
     *
     * Structural, not about any one tenant: it does not ask whether a pinned currency is the one
     * the tenant posts in. Used with [specificity] to find the rules approval must not let tie.
     */
    fun canMatchSameIntentAs(other: PostingRuleSelector): Boolean =
        eventCode == other.eventCode &&
            compatible(productClass, other.productClass) &&
            compatible(currencyCode, other.currencyCode)

    /**
     * Whether the currency dimension admits [currencyCode]: null means *any*, otherwise its own.
     *
     * One dimension of [matches], named separately because a caller chooses it only through its
     * facts. `PostingLegResolver` passes the currency the facts share, or the tenant's functional
     * currency when they are mixed or absent (ADR 0050 decision 7), so a rule pinned to `USD` is
     * selected only by facts all in `USD`. Selection reports a mismatch only by finding no rule at
     * all, which is why an operation that bypasses selection has to ask the question for itself.
     */
    fun governsCurrency(currencyCode: String): Boolean =
        this.currencyCode == null || this.currencyCode == currencyCode
}

/** Two optional pins can both hold for one intent unless each names a different value. */
private fun compatible(
    mine: String?,
    theirs: String?,
): Boolean = mine == null || theirs == null || mine == theirs

/** One approved-or-proposed set of legs for a rule, effective from a date. */
data class PostingRuleVersion(
    val id: UUID,
    val organisationId: UUID,
    val ruleId: UUID,
    val versionNumber: Int,
    val status: PostingRuleVersionStatus,
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate?,
    val description: String?,
    val statusReason: String? = null,
    val rowVersion: Long = 0,
    val createdBy: UUID? = null,
) {
    /** Whether the version governs [postingDate]: approved, and the date inside its window. */
    fun governs(postingDate: LocalDate): Boolean =
        status.isApproved &&
            !postingDate.isBefore(effectiveFrom) &&
            (effectiveTo == null || !postingDate.isAfter(effectiveTo))

    /**
     * Whether any date this version governs falls on [date] or after it.
     *
     * The overlap test an open-ended successor needs: a version approving from [date] onwards
     * collides with this one unless this one had already stopped governing before [date]. Says
     * nothing about where this version's window *starts*, because a window opening later than
     * [date] overlaps an open-ended successor just as surely as one already open.
     */
    fun governsAnyDateFrom(date: LocalDate): Boolean =
        status.isApproved && (effectiveTo == null || !effectiveTo.isBefore(date))
}

/**
 * How a leg finds its account (`V8`, widened by `V69`, ADR 0061 D2). `FIXED_ACCOUNT` names the
 * account directly; `ROLE` names an [AccountRole] that an approved mapping set resolves to an
 * account when the posting is made.
 */
enum class AccountResolution {
    /** The leg names its account directly. */
    FIXED_ACCOUNT,

    /** The leg names an account role, resolved through the mapping set a posting names. */
    ROLE,
}

/**
 * The account a leg lands in: either a [Fixed] GL account, or an account [Role] resolved through a
 * mapping set. Exactly one of the two, so a leg can never carry both or neither; the database
 * holds the same rule in `chk_posting_rule_leg_resolution` (`V69`).
 */
sealed class LegAccount {
    /** The role the leg names, or null when it names a fixed account. */
    val roleOrNull: AccountRole?
        get() = (this as? Role)?.role

    /** The account the leg names directly. */
    data class Fixed(
        val glAccountId: UUID,
    ) : LegAccount()

    /** The role the leg names; its account is whatever the posting's mapping set maps it to. */
    data class Role(
        val role: AccountRole,
    ) : LegAccount()
}

/**
 * One ordered debit or credit of a version: the account it lands in and the financial fact - by
 * [amountSource] - it takes its amount from, as [amountPercentage] of that fact.
 *
 * A **rounding leg** ([isRounding], `V55`, ADR 0057) is the one exception: it carries no fact and
 * no side, names the tenant's `FX_ROUNDING` account, and its amount and side are what
 * [PostingRulePolicy.allocate] derives from the difference between the other legs' two sides.
 * [side] and [amountSource] are therefore null exactly when [isRounding] is true, as
 * `chk_posting_rule_leg_rounding_shape` holds in the database; every reader of a leg treats a
 * null fact and a null side as a rounding leg.
 *
 * A **role leg** ([LegAccount.Role], `V69`, ADR 0061 D2) names an account role instead of an
 * account. It has no account until a posting resolves it through its mapping set
 * ([AccountMappingPolicy.resolve]); the allocation and conversion code below runs on resolved or
 * fixed legs only, and [resolvedAccountId] refuses a role leg that reaches it unresolved.
 *
 * [settlesAtCarrying] (`V57`, ADR 0058 decision 6) marks a leg that settles a foreign monetary
 * balance: the engine restates it at the position's carrying value at posting. It is rule
 * configuration, so it is not part of the request fingerprint.
 */
data class PostingRuleLeg(
    val legNumber: Int,
    val side: PostingSide?,
    val account: LegAccount,
    val amountSource: String?,
    val amountPercentage: BigDecimal,
    val isResidual: Boolean,
    val narrative: String?,
    val isRounding: Boolean = false,
    val settlesAtCarrying: Boolean = false,
) {
    /** How this leg finds its account, derived from [account] (`V69`). */
    val accountResolution: AccountResolution
        get() =
            when (account) {
                is LegAccount.Fixed -> AccountResolution.FIXED_ACCOUNT
                is LegAccount.Role -> AccountResolution.ROLE
            }

    /** The GL account a fixed leg names, or null for a role leg. */
    val fixedAccountId: UUID?
        get() = (account as? LegAccount.Fixed)?.glAccountId

    /** The account role a role leg names, or null for a fixed leg. */
    val role: AccountRole?
        get() = (account as? LegAccount.Role)?.role

    init {
        val hasNeither = side == null && amountSource == null
        val hasBoth = side != null && amountSource != null
        require(if (isRounding) hasNeither else hasBoth) {
            "A leg has both a fact and a side unless it is the rounding leg, which has neither"
        }
        require(!isRounding || (!isResidual && amountPercentage.compareTo(WHOLE) == 0)) {
            "A rounding leg is not a residual and takes the whole of what it derives"
        }
        require(!(isRounding && settlesAtCarrying)) { "A rounding leg is never a settlement" }
        require(!isRounding || account is LegAccount.Fixed) {
            "A rounding leg names a fixed account"
        }
    }
}

private val WHOLE = BigDecimal.TEN.pow(2)

/** The distinct account roles the legs name. Empty when every leg is fixed. */
fun List<PostingRuleLeg>.roles(): Set<AccountRole> = mapNotNullTo(mutableSetOf()) { it.role }

/** The legs that name a fixed account: the only legs the allocation and conversion read. */
fun List<PostingRuleLeg>.fixedLegs(): List<PostingRuleLeg> =
    filter { it.account is LegAccount.Fixed }

/**
 * The GL account of a leg the allocation or conversion reads. A role leg has none until a posting
 * resolves it, so reaching this with one is a caller's defect, not a user's: it fails loudly
 * instead of posting to a guessed account.
 */
fun PostingRuleLeg.resolvedAccountId(): UUID =
    checkNotNull(fixedAccountId) { "a role leg is resolved before it is allocated" }

/** The legs that draw on a fact, which is every leg but the rounding leg. */
fun List<PostingRuleLeg>.factLegs(): List<PostingRuleLeg> = filter { !it.isRounding }

/**
 * Whether these legs mark more than one residual leg for the same fact on the same side, which
 * `uq_posting_rule_leg_residual` (`V8`) refuses: the leg set's own check, so a draft is refused
 * with a named failure before it is stored.
 */
fun List<PostingRuleLeg>.hasDuplicateResidual(): Boolean =
    filter { it.isResidual }
        .groupingBy { it.amountSource to it.side }
        .eachCount()
        .any { it.value > 1 }

/**
 * Whether these legs hold more than one rounding leg, which `uq_posting_rule_leg_rounding` (`V55`)
 * refuses, named here so a draft is refused before it is stored.
 */
fun List<PostingRuleLeg>.hasDuplicateRounding(): Boolean = count { it.isRounding } > 1
