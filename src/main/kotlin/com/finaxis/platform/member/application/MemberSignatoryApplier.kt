package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.domain.FreeText
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** What replacing a member's signatories with [wanted] would do. */
data class SignatoryPlan(
    val wanted: List<MemberSignatoryInput>,
    val ended: List<MemberSignatory>,
    val added: List<MemberSignatoryInput>,
)

/** A written [SignatoryPlan]: the member at its new version and the new rows with their ids. */
data class AppliedSignatories(
    val member: MemberRecord,
    val added: List<Pair<UUID, MemberSignatoryInput>>,
)

/**
 * Replaces a joint, group or company member's signatory rows and mandate rule. It checks no
 * permission and no state: the caller holds the member row lock and records the audit and
 * change-log rows.
 */
@Component
class MemberSignatoryApplier(
    private val members: MemberStore,
    private val signatories: MemberSignatoryStore,
) {
    /**
     * Checks [inputs] and compares them with what [member] holds. The signatories' member rows are
     * locked. It writes no member row. A refused entry is named `[path][i]`, where [path] is
     * the list's place in the caller's request.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun plan(
        member: MemberRecord,
        inputs: List<MemberSignatoryInput>,
        path: String = "signatories",
    ): SignatoryPlan {
        // Trimmed before the rows are compared, so a re-stated role keeps its row.
        val stated = inputs.map { it.copy(role = FreeText.trim(it.role)) }
        requireAcceptable(member, stated) { "$path[$it]" }
        val current = signatories.current(member.organisationId, member.id)
        val kept =
            current.filter { row ->
                MemberSignatoryInput(row.signatoryMemberId, row.role) in stated
            }
        val keptIds = kept.map { it.signatoryMemberId }.toSet()
        return SignatoryPlan(
            wanted = stated,
            ended = current - kept.toSet(),
            added = stated.filterNot { it.signatoryMemberId in keptIds },
        )
    }

    /** Writes [plan] and the mandate [rule], which bumps the member's version. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun apply(
        member: MemberRecord,
        rule: MandateRule,
        plan: SignatoryPlan,
        actorId: UUID,
    ): AppliedSignatories {
        // Ended first: one current row per signatory.
        signatories.end(member.organisationId, plan.ended.map { it.id }, actorId)
        val added =
            plan.added.map {
                signatories.insert(member.organisationId, member.id, it, actorId) to it
            }
        return AppliedSignatories(members.setMandateRule(member, rule, actorId), added)
    }

    private fun requireAcceptable(
        member: MemberRecord,
        stated: List<MemberSignatoryInput>,
        entry: (Int) -> String,
    ) {
        if (member.memberType == MemberType.INDIVIDUAL) {
            refuse(MemberErrors.SIGNATORIES_NOT_ALLOWED, "An individual has no signatories.")
        }
        val ids = stated.map { it.signatoryMemberId }.toSet()
        val blank = stated.indexOfFirst { it.role.isEmpty() }
        if (blank >= 0) {
            refuse(MemberErrors.TEXT_BLANK, "A signatory's role is blank.", entry(blank))
        }
        if (ids.size != stated.size) {
            val seen = mutableSetOf<UUID>()
            val repeated = stated.indexOfFirst { !seen.add(it.signatoryMemberId) }
            refuse(
                MemberErrors.SIGNATORY_REPEATED,
                "A signatory is stated once.",
                entry(repeated),
            )
        }
        // One refusal for an unknown id, another tenant's and a member who is not a person.
        val eligible = signatories.lockEligible(member.organisationId, ids)
        val ineligible = stated.indexOfFirst { it.signatoryMemberId !in eligible }
        if (ineligible >= 0) {
            refuse(
                MemberErrors.SIGNATORY_NOT_ELIGIBLE,
                "Each signatory must be an individual member of the organisation.",
                entry(ineligible),
            )
        }
    }

    private fun refuse(
        code: String,
        detail: String,
        field: String? = null,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail, field = field)
}
