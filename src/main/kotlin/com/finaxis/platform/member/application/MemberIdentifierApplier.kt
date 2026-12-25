package com.finaxis.platform.member.application

import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** What replacing a member's identifiers with [wanted] would do. */
data class IdentifierPlan(
    val wanted: List<NewMemberIdentifier>,
    val ended: List<StoredIdentifierIndex>,
    val added: List<NewMemberIdentifier>,
)

/**
 * Replaces a member's identifier rows. It checks no permission and no state: the caller holds the
 * member row lock and records the audit and change-log rows. A new row is not live.
 */
@Component
class MemberIdentifierApplier(
    private val identifiers: MemberIdentifierStore,
    private val rules: MemberIdentifierRules,
) {
    /**
     * Checks [inputs] and compares them with what [member] holds. It writes no member row, but
     * creates the tenant's blind index key on first use.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun plan(
        member: MemberRecord,
        inputs: List<MemberIdentifierInput>,
    ): IdentifierPlan {
        val wanted = rules.prepare(member, inputs)
        val current = identifiers.currentIndexes(member.organisationId, member.id)
        return IdentifierPlan(
            wanted = wanted,
            ended = current.filter { row -> wanted.none(row::states) },
            added = wanted.filter { identifier -> current.none { it.states(identifier) } },
        )
    }

    /** Writes [plan] and returns the new rows with their ids. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun apply(
        member: MemberRecord,
        plan: IdentifierPlan,
        actorId: UUID,
    ): List<Pair<UUID, NewMemberIdentifier>> {
        // Ended first: one current identifier per type.
        identifiers.supersede(member.organisationId, plan.ended.map { it.id }, actorId)
        return plan.added.map {
            identifiers.insert(member.organisationId, member.id, it, actorId) to it
        }
    }
}
