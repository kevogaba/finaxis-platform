package com.finaxis.platform.lending.domain

import com.finaxis.platform.jooq.tables.references.BRANCH
import java.math.BigDecimal

/** What a stage of an approval policy asks for (ADR 0069 N2). Its permission follows from it. */
enum class LoanStageType(
    /** The permission a person needs to act at the stage. */
    val permission: String,
) {
    /** Somebody recommends the application; it decides nothing. */
    RECOMMENDATION(LendingPermissions.LOAN_RECOMMEND),

    /** Officers decide, each up to their own authority limit. */
    APPROVAL(LendingPermissions.LOAN_APPROVE),

    /** The credit committee decides. */
    COMMITTEE(LendingPermissions.LOAN_COMMITTEE_APPROVE),

    /** The board decides. */
    BOARD(LendingPermissions.LOAN_BOARD_APPROVE),
    ;

    /** Whether the stage decides on the loan. */
    val decides: Boolean get() = this != RECOMMENDATION

    /** Whether it is a body of the society that decides together. */
    val collective: Boolean get() = this == COMMITTEE || this == BOARD

    /** Whether the authority limit of the person counts: exactly for an `APPROVAL`. */
    val usesAuthorityLimit: Boolean get() = this == APPROVAL
}

/** What about an application may ask for a further stage. */
enum class LoanFlag {
    /** The applicant is an insider, or says so. */
    INSIDER,

    /** The loan pays off an earlier one and adds to it. */
    TOP_UP,

    /** The loan replaces the terms of an earlier one. */
    RESTRUCTURE,

    /** The member's loans are above the multiple of their deposits. */
    OVER_MULTIPLE,

    /** The applicant joined a short while ago. */
    NEW_MEMBER,
}

/** Where a person must hold a stage's permission. */
enum class StageScope {
    /** At the application's branch. */
    BRANCH,

    /** For the whole society. */
    TENANT,
}

/** When a stage of several people refuses. */
enum class StageRejectionRule {
    /** As soon as one of them rejects. */
    ANY_REJECTS,

    /** Once more than half of the quorum reject. */
    MAJORITY,
}

/** The amounts above [above] and up to [upTo]; a null end is open. */
data class AmountBand(
    val above: BigDecimal,
    val upTo: BigDecimal?,
) {
    /** Whether [amount] is in the band. */
    fun holds(amount: BigDecimal): Boolean = amount > above && (upTo == null || amount <= upTo)
}

/** One stage of an approval policy: for which applications it applies, and what it asks for. */
data class PolicyStage(
    val sequence: Int,
    val type: LoanStageType,
    val band: AmountBand,
    /** The stage applies when the application has at least one of these; always when empty. */
    val flags: Set<LoanFlag>,
    val scope: StageScope,
    val quorum: Int,
    val rejectionRule: StageRejectionRule,
    /** Whether the stage may approve against a failed appraisal rule of the society's own. */
    val mayOverrideAppraisal: Boolean,
) {
    /** Whether the stage applies to an application of [amount] with [raised]. */
    fun appliesTo(
        amount: BigDecimal,
        raised: Set<LoanFlag>,
    ): Boolean = band.holds(amount) && (flags.isEmpty() || flags.any { it in raised })
}

/**
 * The stages of [stages] that a loan of [amount] with [flags] goes through, in order. The amount
 * is the loan's principal with the charges added to it, so a reduction may leave a stage out.
 */
fun routeOf(
    stages: List<PolicyStage>,
    amount: BigDecimal,
    flags: Set<LoanFlag>,
): List<PolicyStage> =
    stages.filter { it.appliesTo(amount, flags) }.sortedWith(
        compareBy({ it.sequence }, { it.band.above }, { it.type }),
    )
