package com.finaxis.platform.lending.application.applications

import com.finaxis.platform.lending.SecuredCredit
import com.finaxis.platform.lending.application.insider.InsiderLookup
import com.finaxis.platform.lending.application.security.LoanSecurityChecks
import com.finaxis.platform.member.MemberMandates
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Who has an interest in a loan of their own (ADR 0069 N3), by the insider register. */
@Component
class LoanInterests(
    private val insiders: InsiderLookup,
    private val mandates: MemberMandates,
    private val security: LoanSecurityChecks,
) {
    /** The members whose loans [actorId] has an interest in; empty for a login of no member. */
    fun membersOf(
        actorId: UUID,
        organisationId: UUID,
        today: LocalDate,
    ): Set<UUID> {
        val own = insiders.interestsOf(organisationId, actorId, today)
        return own + mandates.signedForBy(organisationId, own)
    }

    /** The credits of others that one of [members] stands behind. */
    fun creditsOf(
        organisationId: UUID,
        members: Set<UUID>,
    ): Set<SecuredCredit> = security.creditsOf(organisationId, members)

    /** Whether [actorId] has an interest in [application], as [has] of its credit says. */
    fun has(
        actorId: UUID,
        application: LoanApplication,
        today: LocalDate,
    ): Boolean = has(actorId, application.credit, application.memberId, today)

    /**
     * Whether [actorId] is the member [borrowerId], signs for them or stands behind [credit], or
     * is related to one of these.
     */
    fun has(
        actorId: UUID,
        credit: SecuredCredit,
        borrowerId: UUID,
        today: LocalDate,
    ): Boolean {
        val signatories =
            mandates
                .of(credit.organisationId, borrowerId)
                ?.signatoryMemberIds
                .orEmpty()
        return insiders.isLoginOfOrRelatedTo(
            credit.organisationId,
            actorId,
            signatories + borrowerId + security.membersBehind(credit),
            today,
        )
    }
}
