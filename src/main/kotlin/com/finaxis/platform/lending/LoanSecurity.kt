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
 * What a security stands for: an application, the running loan it became or is about, or both. A
 * loan of the old books has no application.
 */
data class SecuredCredit(
    val organisationId: UUID,
    val applicationId: UUID?,
    val loanId: UUID?,
) {
    init {
        require(applicationId != null || loanId != null) { "A credit is an application or a loan." }
    }
}

/**
 * Says whether one kind of security is there (#613, ADR 0069 D13, N11). There is one bean for each
 * kind at most, and an application that needs a kind without one waits: `lending` answers for
 * deposits, and the guarantors and the collateral of E6B join by providing theirs. It is asked when
 * the security is confirmed and again when the offer is accepted, inside the transaction of that
 * act; it checks no permission, and [missing] writes nothing.
 *
 * The other methods follow the application and its loan (ADR 0070 N2). Each is called for every
 * provider, whether or not the product asks for its kind, inside the transaction of the act that
 * causes it, with the application locked. A provider that keeps nothing leaves them as they are.
 */
interface LoanSecurity {
    /** The kind this one answers for. */
    val kind: SecurityKind

    /** Why [ask] is not met, as codes of upper-case words; empty when it is. */
    fun missing(ask: SecurityAsk): Set<String>

    /** The members who stand behind [credit]: they have an interest in it, as its borrower has. */
    fun membersBehind(credit: SecuredCredit): Set<UUID> = emptySet()

    /** The credits that one of [memberIds] stands behind, as [membersBehind] has it. */
    fun creditsOf(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Set<SecuredCredit> = emptySet()

    /**
     * The offer of the application [applicationId], for a loan of [principal], is accepted. The
     * members behind it are held, and what they pledged is held from now on.
     */
    fun accepted(
        organisationId: UUID,
        applicationId: UUID,
        principal: BigDecimal,
        actorId: UUID,
    ) = Unit

    /** The application became the loan [loanId]. */
    fun opened(
        organisationId: UUID,
        applicationId: UUID,
        loanId: UUID,
        actorId: UUID,
    ) = Unit

    /** The application ended without a loan: nothing secures it any longer. */
    fun ended(
        organisationId: UUID,
        applicationId: UUID,
        actorId: UUID,
    ) = Unit
}
