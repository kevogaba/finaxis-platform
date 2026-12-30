package com.finaxis.platform.lending

import java.math.BigDecimal
import java.util.UUID

/** What secures a loan. Shares never do (ADR 0069 N11). */
enum class SecurityKind {
    /** The member's own deposits, pledged. */
    DEPOSITS,

    /** Members who guarantee it. */
    GUARANTORS,

    /** Property. */
    COLLATERAL,
}

/** What one kind of security has to cover of the loan an application asks for. */
data class SecurityAsk(
    val organisationId: UUID,
    val applicationId: UUID,
    val memberId: UUID,
    val currencyCode: String,
    /** The part of the principal to cover, above zero and at the currency's minor unit. */
    val amount: BigDecimal,
    /**
     * The running loan that the new one pays off, or null. What secures it is free for the new
     * one from that moment on.
     */
    val replacedLoanId: UUID? = null,
) {
    override fun toString(): String = "SecurityAsk(applicationId=$applicationId)"
}

/**
 * Says whether one kind of security is there (#613, ADR 0069 D13, N11). There is one bean for each
 * kind at most, and an application that needs a kind without one waits: `lending` answers for
 * deposits, and the guarantors and the collateral of E6B join by providing theirs. It is asked when
 * the security is confirmed and again when the offer is accepted, inside the transaction of that
 * act; it checks no permission and writes nothing.
 */
interface LoanSecurity {
    /** The kind this one answers for. */
    val kind: SecurityKind

    /** Why [ask] is not met, as codes of upper-case words; empty when it is. */
    fun missing(ask: SecurityAsk): Set<String>
}
