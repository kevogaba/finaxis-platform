package com.finaxis.platform.member

import java.util.UUID

/** Why a member cannot guarantee when their standing says nothing: only individuals do. */
const val GUARANTOR_NOT_INDIVIDUAL = "NOT_INDIVIDUAL"

/**
 * Whether a member may guarantee. [reasons] is empty exactly when [eligible]: each is a
 * [StandingReason] name, [GUARANTOR_NOT_INDIVIDUAL] or a code a product's [GuarantorCheck] gave.
 */
data class GuarantorEligibilityResult(
    val memberId: UUID,
    val reasons: Set<String>,
) {
    val eligible: Boolean
        get() = reasons.isEmpty()
}

/**
 * Who may guarantee (ADR 0062 D12, W6): an individual member with no restriction on their standing
 * and nothing held against them by a product. It asks no permission and decides nothing about an
 * amount, which E2 never holds. Null for an unknown member, including another tenant's.
 */
interface GuarantorEligibility {
    /** For showing or pre-checking; it holds nothing. */
    fun check(
        organisationId: UUID,
        memberId: UUID,
    ): GuarantorEligibilityResult?

    /**
     * As [check], holding the member as [MemberStandings.lockForAct] does until the caller's
     * transaction ends. It requires a transaction.
     */
    fun lockForAct(
        organisationId: UUID,
        memberId: UUID,
    ): GuarantorEligibilityResult?
}

/**
 * A product's own reasons against a guarantor, such as a loan in arrears. Each is a stable code,
 * never text or an amount. It may be called inside a transaction that holds the member row.
 */
fun interface GuarantorCheck {
    /** The reason codes against [memberId]; empty when there is none. */
    fun reasons(
        organisationId: UUID,
        memberId: UUID,
    ): Set<String>
}
