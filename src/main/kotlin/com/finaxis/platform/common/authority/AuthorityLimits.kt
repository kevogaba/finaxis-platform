package com.finaxis.platform.common.authority

import com.finaxis.platform.jooq.tables.references.CASH_TRANSFER
import java.math.BigDecimal
import java.util.UUID

/**
 * The acts an authority limit can govern (ADR 0060 W5). E4 and E6 add their own classes.
 *
 * The stored form is `authority_limit.operation_class`. `V63`'s
 * `chk_authority_limit_operation_class` constrains it to the pattern `^[A-Z][A-Z0-9_]{1,63}$`, not
 * to a closed set, so a new operation class is an enum change only, with no migration. The
 * converse is binding: renaming or removing a value would strand the rows already stored under its
 * name, so an existing value is never renamed or removed.
 */
enum class AuthorityOperationClass {
    /** Approving a manual journal whose debit side is the act's amount. */
    JOURNAL_APPROVE,

    /** Reversing a posted journal, judged by its functional debit total. */
    JOURNAL_REVERSE,

    /** Approving a transfer of cash between tills, the vault, banks and floats (#570). */
    CASH_TRANSFER,

    /** Taking cash from a member at a till (#578). */
    TELLER_RECEIPT,

    /** Paying cash to a member out of a till. */
    TELLER_PAYOUT,

    /** Approving a loan at an `APPROVAL` stage (ADR 0069 N3). */
    LOAN_APPROVE,

    /** Waiving a penalty, a charge or interest of a loan (#614). */
    LOAN_WAIVE,
}

/**
 * The three answers of W5. Only [OVER] refuses (ADR 0060 decision C of #508); [NONE_CONFIGURED]
 * means no limit applies to the actor for the act's class, so the act proceeds as it did before
 * limits existed (ADR 0060 D10).
 */
enum class AuthorityLimitOutcome {
    /** The amount is at or below the applicable limit. Equal to the limit is within. */
    WITHIN,

    /** The amount is above the applicable limit. The act must be refused. */
    OVER,

    /** No user limit and no role limit applies to the actor for this class at this scope. */
    NONE_CONFIGURED,
}

/**
 * One act to judge against the actor's authority.
 *
 * @property organisationId the tenant whose limits are read; the act's own tenant.
 * @property actorId the person performing the act, whose user and role limits apply.
 * @property branchId the act's branch, or null for a tenant-level act. A branch-scoped role counts
 *   only for its own branch (ADR 0060 Q11, "at the act's scope").
 * @property operationClass the act's class.
 * @property amount the act's functional amount, never negative, at the ledger's money scale.
 * @property currencyCode the tenant's functional currency: a limit is kept in no other (Q11).
 */
data class AuthorityLimitQuery(
    val organisationId: UUID,
    val actorId: UUID,
    val branchId: UUID?,
    val operationClass: AuthorityOperationClass,
    val amount: BigDecimal,
    val currencyCode: String,
)

/**
 * The amount-authority port (ADR 0060 W5, decision B of #508). Accounting and every later module
 * call it to judge an act beside the permission codes; the `iam` module implements it.
 *
 * Implementations join the caller's transaction and take no blocking lock on limit rows: the
 * adopter's own lock orders the act (see
 * `com.finaxis.platform.iam.application.authority.AuthorityLimitResolver`,
 * the `iam` implementation, and its KDoc). A caller that passes a currency other than the tenant's
 * functional one is a programming error.
 */
interface AuthorityLimits {
    /** Judges [query] against the actor's user limit or, failing that, the highest role limit. */
    fun check(query: AuthorityLimitQuery): AuthorityLimitOutcome
}
