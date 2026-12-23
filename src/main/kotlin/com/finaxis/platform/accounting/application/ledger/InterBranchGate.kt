package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import java.util.UUID

/**
 * The decisions a posting across branches needs and the posting path cannot make from its legs
 * alone (#519, ADR 0061 B2, A1, R2): which entry types may span branches, who may post for another
 * branch, and which account carries each branch's difference.
 *
 * Two halves, on purpose. [admit] is structural and runs **before the claim**, so a request that
 * can never post is refused the same way on every attempt. [requirePermission] is the authority
 * check and runs only for a **new** claim (R-REVIEW): a faithful retry of a committed posting is
 * answered by its replay, so revoking the permission cannot refuse it.
 */
class InterBranchGate(
    private val permissions: AccountingPermissionGuard,
    private val accounts: GlAccountStore,
) {
    /**
     * The refusal of a standard posting whose origin is the head office (ADR 0061 B2). Shared by
     * [admit] and the dry run, so both say the same thing about the same request.
     */
    fun refuseHeadOfficeOrigin(): Nothing =
        throw InvalidOperationException(
            code = PostingErrorCodes.INTER_BRANCH_ORIGIN_REQUIRED,
            safeDetail = ORIGIN_IS_HEAD_OFFICE_DETAIL,
        )

    /**
     * Refuses a standard posting across branches that has no leg of its own in the origin (ADR
     * 0061 R2). A rounding leg sits in the origin but carries no fact of it (M9), so it never
     * counts: a request whose every fact is in another branch is refused, as an origin with no
     * leg is. [legs] are normalised, so a null branch is the origin.
     */
    fun requireOriginLeg(
        entryType: JournalEntryType,
        legs: List<PostingLeg>,
    ) {
        if (entryType != JournalEntryType.STANDARD || legs.none { it.branchId != null }) {
            return
        }
        if (legs.none { it.branchId == null && !it.isRounding }) {
            throw InvalidOperationException(
                code = PostingErrorCodes.INTER_BRANCH_ORIGIN_REQUIRED,
                safeDetail = ORIGIN_LEG_DETAIL,
            )
        }
    }

    /**
     * Refuses a request that spans branches in a shape it can never post: a type other than a
     * standard posting, a reversal or an opening (#520), or a standard posting whose origin is the
     * head office. A request with no counterpart passes untouched, so a single-branch posting is
     * never affected.
     */
    fun admit(
        request: LedgerPostingRequest,
        context: AccountingContext,
        counterparts: Set<UUID>,
    ) {
        if (counterparts.isEmpty()) {
            return
        }
        when (request.entryType) {
            JournalEntryType.STANDARD -> {
                if (context.branchId == null) {
                    refuseHeadOfficeOrigin()
                }
            }

            // An opening is approved from head office under opening_balance.approve, which names
            // the branches it opens (ADR 0061 B4); it needs no origin branch and no inter-branch
            // permission of its own.
            JournalEntryType.REVERSAL, JournalEntryType.OPENING -> {}

            else -> {
                throw InvalidOperationException(
                    code = PostingErrorCodes.INTER_BRANCH_ENTRY_TYPE_NOT_SUPPORTED,
                    safeDetail =
                        "Only a standard posting, a reversal or an opening may span branches.",
                )
            }
        }
    }

    /**
     * Requires `journal.post_inter_branch` in the request's own branch for a standard posting that
     * spans branches. Called at the start of a new posting, before any lock or write, and never for
     * a replay. A reversal is checked by its own service, which knows the group it reverses.
     */
    fun requirePermission(
        context: AccountingContext,
        entryType: JournalEntryType,
        counterparts: Set<UUID>,
    ) {
        if (counterparts.isEmpty() || entryType != JournalEntryType.STANDARD) {
            return
        }
        permissions.requireBranchPermission(
            actorId = context.actorId,
            organisationId = context.organisationId,
            branchId = checkNotNull(context.branchId) { "admit refuses a head-office origin" },
            permissionCode = AccountingPermissions.JOURNAL_POST_INTER_BRANCH,
        )
    }

    /**
     * The tenant's `INTER_BRANCH` account when the resolved legs of a standard posting span more
     * than one branch, or null when they do not (one branch needs no balancing line, so no
     * account).
     * [legBranches] are the legs' branches after normalisation, null being the origin.
     *
     * A reversal is always null (verdict (c) of the #519 review): it mirrors each branch's journal,
     * which already nets to zero, so it adds no balancing line and needs no account. The mirrored
     * lines name the account themselves when they must, and #357 lets a reversal tolerate one that
     * has since been withdrawn.
     */
    fun accountId(
        organisationId: UUID,
        entryType: JournalEntryType,
        legBranches: Set<UUID?>,
    ): UUID? {
        if (entryType == JournalEntryType.REVERSAL || legBranches.size <= 1) {
            return null
        }
        return accounts
            .findDesignated(organisationId, GlAccountDesignation.INTER_BRANCH)
            ?.takeIf { it.status == GlAccountStatus.ACTIVE }
            ?.id
            ?: throw ConflictException(
                code = PostingErrorCodes.INTER_BRANCH_ACCOUNT_MISSING,
                safeDetail = "The organisation has no active inter-branch account.",
            )
    }
}

/** The safe details of the origin refusals, shared by the posting path and the dry run. */
private const val ORIGIN_IS_HEAD_OFFICE_DETAIL =
    "A posting across branches is made from a branch, not the head office."
private const val ORIGIN_LEG_DETAIL =
    "A posting across branches needs a leg in the request's own branch."
