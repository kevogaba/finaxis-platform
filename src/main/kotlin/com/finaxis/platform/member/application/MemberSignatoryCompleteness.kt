package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.countsTowardsMandate
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate

/**
 * Whether a member's type, signatories and entity identifiers allow it to be submitted, and later
 * admitted (ADR 0062 W2). Submission and admission (#543) call their own entry point under the
 * member row lock, in their own transaction. The signed mandate and the other documents are
 * checked with the documents, which this does not see.
 */
@Component
class MemberSignatoryCompleteness(
    private val types: MemberTypeRules,
    private val signatories: MemberSignatoryStore,
    private val identifiers: MemberIdentifierStore,
    private val policy: RegulatoryPolicy,
) {
    /**
     * Refuses unless the by-laws in force on [businessDate] allow [member]'s type and, for a
     * joint, group or company member, a mandate rule is set, every signatory is `ACTIVE`, there
     * are enough of them for the rule and a group or company holds the identifiers its pack asks.
     * A joint member needs no registration or tax number.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun requireForSubmission(
        member: MemberRecord,
        businessDate: LocalDate,
    ) = require(member, businessDate) { current ->
        if (current.any { it.status != MemberStatus.ACTIVE }) {
            refuse(MemberErrors.SIGNATORY_NOT_ACTIVE, "Each signatory must be an active member.")
        }
        current.size
    }

    /**
     * As [requireForSubmission], but a signatory who has left since is a warning, not a refusal:
     * only those who still sign are counted, and admission is refused when too few remain.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun requireForAdmission(
        member: MemberRecord,
        businessDate: LocalDate,
    ) = require(member, businessDate) { current ->
        current.count { it.status.countsTowardsMandate }
    }

    /** [counted] is how many of the current signatories count at this step. */
    private fun require(
        member: MemberRecord,
        businessDate: LocalDate,
        counted: (List<MemberSignatory>) -> Int,
    ) {
        types.requireAllowed(member.organisationId, member.memberType, businessDate)
        if (member.memberType == MemberType.INDIVIDUAL) return
        val rule =
            member.mandateRule
                ?: refuse(MemberErrors.MANDATE_RULE_MISSING, "No mandate rule is set.")
        val current = signatories.lockCurrent(member.organisationId, member.id)
        if (counted(current) < rule.requiredSignatories(member.memberType)) {
            refuse(
                MemberErrors.SIGNATORIES_INSUFFICIENT,
                "There are too few signatories for the mandate rule.",
            )
        }
        if (member.memberType != MemberType.JOINT) requireEntityIdentifiers(member, businessDate)
    }

    private fun requireEntityIdentifiers(
        member: MemberRecord,
        businessDate: LocalDate,
    ) {
        val required =
            policy
                .forTenant(member.organisationId, businessDate)
                .identity
                .entityRequiredIdentifiers()
                .map { IdentifierType.valueOf(it.name) }
        val held =
            identifiers.currentIndexes(member.organisationId, member.id).map { it.type }.toSet()
        if (!held.containsAll(required)) {
            refuse(
                MemberErrors.ENTITY_IDENTIFIERS_MISSING,
                "A group or company needs its registration and tax numbers.",
            )
        }
    }

    private fun refuse(
        code: String,
        detail: String,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail)
}
