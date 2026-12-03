package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.application.InvalidOperationException
import java.util.UUID

/**
 * The chart-of-accounts structural rules, as pure functions.
 *
 * No Spring, no clock, no persistence: every rule below is a statement about values the caller
 * already holds, so each one is unit-testable without a database and reusable by issue #38's FSM
 * guards without dragging an adapter behind it.
 *
 * **What the database already enforces, and this does not repeat as a guess:** a parent in another
 * tenant, a parent that is not a `HEADER` account, demoting a parent that still has children, and
 * an account that is its own parent are all rejected by `V6` — the first three by
 * `fk_gl_account_parent_same_organisation`, the last by `chk_gl_account_not_own_parent`. This class
 * rejects them *earlier*, with a stable error code instead of a constraint-violation stack trace,
 * and adds the rules a row-local constraint cannot express: a cycle longer than one hop, a depth
 * bound, and that a parent is `ACTIVE` (#368).
 *
 * **Where an account may sit is decided here; whether it may move is not.** An account's position
 * is frozen when it leaves `DRAFT` - `ChartOfAccountsService.requireAmendable` refuses the move
 * with [POSITION_FROZEN] - so these rules judge a *new* account or a *draft*, and never an approved
 * account that is being reorganised. See [requireStructurallyMutable] for why.
 */
object ChartHierarchyPolicy {
    /**
     * The deepest chart this design supports: class, group, sub-group, control, account,
     * sub-account.
     *
     * A bound is needed at all because the hierarchy read is a recursive descent, and an unbounded
     * one over a corrupted parent chain does not terminate. Six is drawn from the target volume in
     * `docs/architecture/accounting-foundation.md`: 500 to 2,000 accounts per tenant is a wide
     * chart, not a deep one.
     */
    const val MAX_DEPTH = 6

    /** No parent may be assigned that would make an account its own ancestor. */
    const val CYCLE = "accounting.gl_account_hierarchy_cycle"

    /** The proposed parent is not a header account, or belongs to another tenant. */
    const val INVALID_PARENT = "accounting.gl_account_invalid_parent"

    /** The proposed placement would exceed [MAX_DEPTH]. */
    const val TOO_DEEP = "accounting.gl_account_hierarchy_too_deep"

    /** A child's class must match its parent's, so a subtree totals a single class. */
    const val CLASS_MISMATCH = "accounting.gl_account_class_mismatch"

    /** An account's code, class or usage changed after it acquired child accounts. */
    const val IMMUTABLE = "accounting.gl_account_structurally_immutable"

    /**
     * A child was placed under a parent that is not `ACTIVE`: a draft or pending header has not
     * been approved, and a deactivated one is out of service, so neither may shape the chart.
     */
    const val PARENT_NOT_ACTIVE = "accounting.gl_account_parent_not_active"

    /** An account that has left `DRAFT` was asked to change its place in the chart. */
    const val POSITION_FROZEN = "accounting.gl_account_position_frozen"

    /**
     * Validates a proposed parent for [child], for a creation or for the move of a `DRAFT`.
     *
     * [ancestorsOfParent] must be the parent's own ancestor chain, nearest first, as
     * `GlAccountStore.ancestorsOf` returns it. Passing an incomplete chain weakens the cycle check
     * to the one-hop case the database already covers, so the caller reads it in the same
     * transaction as the write.
     *
     * [subtreeHeightOfChild] is how many levels the child carries with it - 1 for a leaf, more
     * when a whole subtree is being moved. It defaults to 1 so a create reads naturally, and an
     * update must supply the real height or the bound only measures half the move.
     */
    fun requireAssignableParent(
        child: GlAccount,
        parent: GlAccount,
        ancestorsOfParent: List<GlAccount>,
        subtreeHeightOfChild: Int = 1,
    ) {
        // Evaluated in order and thrown once, so the caller always sees the *first* rule the
        // placement breaks rather than whichever branch happened to be written first.
        val failure =
            when {
                parent.id == child.id -> {
                    CYCLE to "An account cannot be its own parent."
                }

                parent.organisationId != child.organisationId -> {
                    INVALID_PARENT to "A parent account must belong to the same organisation."
                }

                parent.usage != AccountUsage.HEADER -> {
                    INVALID_PARENT to "Only a header account can be a parent."
                }

                // After "is it a header" because that is the more basic question, and before the
                // chart-shape rules because a parent that is not in service has no shape to judge.
                // An account that is not INACTIVE therefore always has an ACTIVE parent, which is
                // what lets the child's own approval skip the check (see the ERD).
                parent.status != GlAccountStatus.ACTIVE -> {
                    PARENT_NOT_ACTIVE to
                        "A parent account must be ACTIVE; ${parent.code} is ${parent.status}."
                }

                parent.accountClass != child.accountClass -> {
                    CLASS_MISMATCH to
                        "A child account must have the same account class as its parent."
                }

                ancestorsOfParent.any { it.id == child.id } -> {
                    CYCLE to "The proposed parent is already a descendant of this account."
                }

                // Both sides of the move: the parent's own chain, plus the parent, plus the
                // height of the subtree being moved. Measuring only the parent's side is what an
                // earlier revision did, and it let a re-parenting push descendants past the bound
                // - which is not an error but a *silently truncated ancestry*, because the
                // recursive descent that reads a chain is itself capped at MAX_DEPTH. A rollup
                // over the moved subtree would then never reach the root and quietly report the
                // wrong total.
                ancestorsOfParent.size + 1 + subtreeHeightOfChild > MAX_DEPTH -> {
                    TOO_DEEP to "A chart of accounts is limited to $MAX_DEPTH levels."
                }

                else -> {
                    return
                }
            }
        throw invalid(failure.first, failure.second)
    }

    /**
     * Rejects a change to an account's **identity** once it has structure beneath it.
     *
     * Identity here is the `code`, `accountClass` and `usage` triple: every posted line was
     * recorded against that code, under that class, on an account that was postable, so changing
     * any of the three reinterprets history.
     *
     * The parent is deliberately not part of it, and the reason has changed since an earlier
     * revision. That revision argued that a move reinterprets no history, because a posted line
     * references its account and not its place in the chart, and that blocking a move of an account
     * with children would make [requireAssignableParent]'s cycle branch unreachable. The first half
     * is true of a *line* and false of every *report*: a roll-up nests by the live parent chain, so
     * moving an approved account re-nests the report of periods already closed. Position is
     * therefore frozen by the account's **state**, once it leaves `DRAFT` ([POSITION_FROZEN], in
     * `ChartOfAccountsService.requireAmendable`), and not by whether it has children. The second
     * half is accepted: a `DRAFT` has no children, because a child needs an `ACTIVE` parent, so no
     * service path reaches the cycle branch and it stands as defence in depth for a chart written
     * outside the service (an import, an operator fix), where the schema catches only one hop.
     *
     * [hasChildren] is *"has been used"*: a child beneath the account or, as
     * `ChartOfAccountsService` passes it, a journal line posted to it too.
     */
    fun requireStructurallyMutable(
        current: GlAccount,
        proposed: GlAccount,
        hasChildren: Boolean,
    ) {
        val identityChange =
            current.code != proposed.code ||
                current.accountClass != proposed.accountClass ||
                current.usage != proposed.usage

        if (identityChange && hasChildren) {
            throw invalid(
                IMMUTABLE,
                "An account that has child accounts cannot change its code, class or usage.",
            )
        }
    }

    private fun invalid(
        code: String,
        detail: String,
    ) = InvalidOperationException(code = code, safeDetail = detail)
}
