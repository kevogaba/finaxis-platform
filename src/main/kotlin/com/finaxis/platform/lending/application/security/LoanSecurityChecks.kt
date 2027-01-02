package com.finaxis.platform.lending.application.security

import com.finaxis.platform.lending.LoanSecurity
import com.finaxis.platform.lending.SecuredCredit
import com.finaxis.platform.lending.SecurityAsk
import com.finaxis.platform.lending.SecurityKind
import com.finaxis.platform.lending.application.applications.LoanApplication
import com.finaxis.platform.lending.application.applications.LoanApplicationErrors
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.domain.SecurityRequirement
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** Where one kind of security of an application stands. */
data class SecurityFinding(
    val requirement: SecurityRequirement,
    /** Whether anything can answer for this kind yet. */
    val answered: Boolean,
    /** Why it is not met, in codes; empty when it is, or when nothing answers for it. */
    val missing: Set<String>,
) {
    /** Whether the security is there. */
    val met: Boolean get() = answered && missing.isEmpty()
}

/** Asks for each kind of security that a loan needs whether it is there (ADR 0069 N11). */
@Component
class LoanSecurityChecks(
    private val providers: List<LoanSecurity>,
) {
    private val byKind: Map<SecurityKind, LoanSecurity> = providers.associateBy { it.kind }

    init {
        check(byKind.size == providers.size) { "Two beans answer for one kind of security." }
    }

    /**
     * What there is of [asked] for a loan of [principal] to the applicant. A running loan that
     * gets another schedule keeps the security it has, and no more is asked for.
     */
    fun findings(
        application: LoanApplication,
        asked: List<SecurityRequirement>,
        principal: BigDecimal,
    ): List<SecurityFinding> =
        asked.takeUnless { application.kind.reschedules }.orEmpty().map { requirement ->
            val provider = byKind[requirement.kind]
            SecurityFinding(
                requirement = requirement,
                answered = provider != null,
                missing =
                    provider
                        ?.missing(
                            SecurityAsk(
                                organisationId = application.organisationId,
                                applicationId = application.id,
                                memberId = application.memberId,
                                currencyCode = application.currencyCode,
                                amount =
                                    LoanPledges.coverOf(
                                        principal,
                                        requirement.coverPercent,
                                        application.currencyCode,
                                    ),
                                replacedLoanId = application.replacedLoanId,
                            ),
                        ).orEmpty(),
            )
        }

    /** The members who stand behind [credit]. */
    fun membersBehind(credit: SecuredCredit): Set<UUID> =
        providers.flatMapTo(mutableSetOf()) { it.membersBehind(credit) }

    /** The credits that one of [memberIds] stands behind. */
    fun creditsOf(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Set<SecuredCredit> =
        if (memberIds.isEmpty()) {
            emptySet()
        } else {
            providers.flatMapTo(mutableSetOf()) { it.creditsOf(organisationId, memberIds) }
        }

    /** Holds what others pledged for [application], whose loan is of [principal]. */
    fun accepted(
        application: LoanApplication,
        principal: BigDecimal,
        actorId: UUID,
    ) = providers.forEach {
        it.accepted(application.organisationId, application.id, principal, actorId)
    }

    /** Tells every provider that [application] became the loan [loanId]. */
    fun opened(
        application: LoanApplication,
        loanId: UUID,
        actorId: UUID,
    ) = providers.forEach {
        it.opened(application.organisationId, application.id, loanId, actorId)
    }

    /** Frees what secured [application], which ended without a loan. */
    fun ended(
        application: LoanApplication,
        actorId: UUID,
    ) = providers.forEach { it.ended(application.organisationId, application.id, actorId) }

    /** Requires all of [asked] for a loan of [principal] to the applicant. */
    fun requireMet(
        application: LoanApplication,
        asked: List<SecurityRequirement>,
        principal: BigDecimal,
    ) {
        val open = findings(application, asked, principal).filterNot { it.met }
        val unanswered = open.filterNot { it.answered }.map { it.requirement.kind }
        if (unanswered.isNotEmpty()) {
            conflict(
                LoanApplicationErrors.SECURITY_PROVIDER_MISSING,
                "The loan needs security that cannot be confirmed yet: " +
                    "${unanswered.joinToString()}.",
            )
        }
        if (open.isNotEmpty()) {
            conflict(
                LoanApplicationErrors.SECURITY_NOT_MET,
                "The security of the loan is not there: " +
                    "${open.flatMap { it.missing }.joinToString()}.",
            )
        }
    }
}
