package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.application.policy.SocietyPolicySnapshot
import com.finaxis.platform.member.domain.ApplicationProblem
import com.finaxis.platform.member.domain.ApplicationRequirement
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.countsTowardsMandate
import com.finaxis.platform.regulatory.application.policy.EntityIdentifier
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/**
 * Whether a member's type, signatories and entity identifiers allow it to be submitted, and later
 * admitted (ADR 0062 W2). Submission and the readiness read take the problem lists, so they
 * cannot disagree; admission (#543) calls [requireForAdmission]. All run under the member row's
 * lock when they decide. The signed mandate and the other documents are checked with the
 * documents, which this does not see.
 */
@Component
class MemberSignatoryCompleteness(
    private val types: MemberTypeRules,
    private val signatories: MemberSignatoryStore,
    private val identifiers: MemberIdentifierStore,
    private val policy: RegulatoryPolicy,
) {
    /**
     * As [signatoryProblems] and [entityIdentifierProblems], but a signatory who has left since
     * is a warning, not a refusal: only those who still sign are counted, and admission is refused
     * when too few remain.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun requireForAdmission(
        member: MemberRecord,
        businessDate: LocalDate,
    ) {
        types.requireAllowed(member.organisationId, member.memberType, businessDate)
        if (member.memberType == MemberType.INDIVIDUAL) return
        val rule = member.mandateRule ?: refuse(ApplicationRequirement.MANDATE_RULE)
        val current = signatories.lockCurrent(member.organisationId, member.id)
        if (current.count { it.status.countsTowardsMandate } <
            rule.requiredSignatories(member.memberType)
        ) {
            refuse(ApplicationRequirement.SIGNATORIES_SUFFICIENT)
        }
        entityIdentifierProblems(member) {
            policy
                .forTenant(member.organisationId, businessDate)
                .identity
                .entityRequiredIdentifiers()
        }.firstOrNull()?.let { refuse(it.requirement) }
    }

    /**
     * What a changed mandate or signatory list must meet, read after it is written: a signatory
     * the change [added] is `ACTIVE`, and enough still sign. One who was already there and has
     * since left is only not counted (decision 10).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun requireForChange(
        member: MemberRecord,
        added: Set<UUID>,
    ) {
        val rule = member.mandateRule ?: refuse(ApplicationRequirement.MANDATE_RULE)
        val current = signatories.lockCurrent(member.organisationId, member.id)
        if (current.any { it.signatoryMemberId in added && it.status != MemberStatus.ACTIVE }) {
            refuse(ApplicationRequirement.SIGNATORIES_ACTIVE)
        }
        if (current.count { it.status.countsTowardsMandate } <
            rule.requiredSignatories(member.memberType)
        ) {
            refuse(ApplicationRequirement.SIGNATORIES_SUFFICIENT)
        }
    }

    /** The by-law type rule, for the readiness read and submission: the one problem, or none. */
    fun typeProblems(
        member: MemberRecord,
        bylaws: SocietyPolicySnapshot,
    ): List<ApplicationProblem> =
        if (member.memberType in bylaws.allowedMemberTypes) {
            emptyList()
        } else {
            listOf(ApplicationProblem(ApplicationRequirement.MEMBER_TYPE_ALLOWED))
        }

    /**
     * What the mandate rule and signatories of a joint, group or company member lack for
     * submission. [lock] holds the signatories until the caller's transaction ends.
     */
    fun signatoryProblems(
        member: MemberRecord,
        lock: Boolean,
    ): List<ApplicationProblem> {
        if (member.memberType == MemberType.INDIVIDUAL) return emptyList()
        val rule =
            member.mandateRule
                ?: return listOf(ApplicationProblem(ApplicationRequirement.MANDATE_RULE))
        val current =
            if (lock) {
                signatories.lockCurrent(member.organisationId, member.id)
            } else {
                signatories.current(member.organisationId, member.id)
            }
        return listOfNotNull(
            ApplicationRequirement.SIGNATORIES_ACTIVE.takeIf {
                current.any { signatory -> signatory.status != MemberStatus.ACTIVE }
            },
            ApplicationRequirement.SIGNATORIES_SUFFICIENT.takeIf {
                current.size < rule.requiredSignatories(member.memberType)
            },
        ).map(::ApplicationProblem)
    }

    /**
     * The registration and tax numbers a group or company lacks, as [required] by its pack; asked
     * only for a group or company.
     */
    fun entityIdentifierProblems(
        member: MemberRecord,
        required: () -> Set<EntityIdentifier>,
    ): List<ApplicationProblem> {
        val held = {
            identifiers.currentIndexes(member.organisationId, member.id).map { it.type }.toSet()
        }
        return missingEntityIdentifiers(member.memberType, held, required)
    }

    private fun refuse(requirement: ApplicationRequirement): Nothing =
        throw InvalidOperationException(code = requirement.code, safeDetail = requirement.detail)
}

/** The numbers [required] of a group or company that [held] lacks; none of any other type. */
internal fun missingEntityIdentifiers(
    memberType: MemberType,
    held: () -> Set<IdentifierType>,
    required: () -> Set<EntityIdentifier>,
): List<ApplicationProblem> {
    if (memberType != MemberType.GROUP && memberType != MemberType.CORPORATE) return emptyList()
    val needed = required().map { IdentifierType.valueOf(it.name) }
    return (needed - held()).map {
        ApplicationProblem(ApplicationRequirement.ENTITY_IDENTIFIERS, it.name)
    }
}
