package com.finaxis.platform.lending

import java.math.BigDecimal
import java.util.UUID

/** How what a guarantor stands for falls while the loan is repaid (ADR 0070 N3). */
enum class GuaranteeReleaseRule {
    /** With the principal, in proportion. */
    PRO_RATA,

    /** Not before the loan is cleared. */
    ON_PAYOFF,
}

/** How far a credit is, for whoever secures it. */
enum class SecuredLoanPhase {
    /** Asked for and not yet accepted. */
    OPEN,

    /** The offer is accepted and nothing was paid out. */
    ACCEPTED,

    /** The loan runs. */
    RUNNING,

    /** It was refused, given up, cleared or cancelled. */
    ENDED,
}

/** A loan, or the application for one, as whoever secures it needs to know it. */
data class SecuredLoan(
    val credit: SecuredCredit,
    val memberId: UUID,
    val branchId: UUID,
    val currencyCode: String,
    val phase: SecuredLoanPhase,
    /** Whether it only gives a running loan another schedule, which needs no security again. */
    val reschedules: Boolean,
    val releaseRule: GuaranteeReleaseRule,
    /** The principal that is owed once it runs; the amount asked for or approved before. */
    val principal: BigDecimal,
    val annualRate: BigDecimal,
    val instalments: Int,
    /** The number of the loan, or of the application while there is no loan. */
    val number: String,
) {
    override fun toString(): String = "SecuredLoan(credit=$credit, phase=$phase)"
}

/**
 * The loans and applications that others secure (#625), for the module that keeps their security.
 * It checks no permission.
 */
interface SecuredLoans {
    /** What [credit] is today, or null when the tenant has none such. */
    fun find(credit: SecuredCredit): SecuredLoan?

    /**
     * Locks the application and then the loan of [credit], in the transaction of the caller, and
     * reads them. A caller that holds members holds them before.
     */
    fun lock(credit: SecuredCredit): SecuredLoan?

    /**
     * Whether [actorId] has an interest in [credit]: as its borrower, as somebody who signs for
     * them or stands behind it, or as somebody related to one of these.
     */
    fun hasInterest(
        actorId: UUID,
        credit: SecuredCredit,
    ): Boolean
}
