package com.finaxis.platform.member.application

import com.finaxis.platform.member.domain.RelatedParty
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** What replacing a member's related parties with [wanted] would do. */
data class RelatedPartyPlan(
    val wanted: List<RelatedParty>,
    val ended: List<StoredRelatedParty>,
    val added: List<RelatedParty>,
)

/**
 * Replaces a member's related-party rows. It checks no permission and no state: the caller holds
 * the member row lock and records the audit and change-log rows.
 */
@Component
class MemberRelatedPartyApplier(
    private val parties: MemberRelatedPartyStore,
    private val rules: MemberRelatedPartyRules,
) {
    /** Checks [stated] and compares it with what [member] holds. It writes no member row. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun plan(
        member: MemberRecord,
        stated: List<RelatedParty>,
    ): RelatedPartyPlan {
        val ended = parties.current(member.organisationId, member.id).toMutableList()
        val held = ended.map { it.party }.toSet()
        val wanted = rules.prepare(member.organisationId, stated, held)
        // Matched one for one, so two identical entries are two rows.
        val added = wanted.filterNot { party -> ended.removeOneStating(party) }
        return RelatedPartyPlan(wanted, ended, added)
    }

    /** Writes [plan] and returns the new rows. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun apply(
        member: MemberRecord,
        plan: RelatedPartyPlan,
        actorId: UUID,
    ): List<StoredRelatedParty> {
        parties.end(member.organisationId, plan.ended.map { it.id }, actorId)
        return plan.added.map {
            StoredRelatedParty(
                parties.insert(member.organisationId, member.id, it, actorId),
                it,
            )
        }
    }

    private fun MutableList<StoredRelatedParty>.removeOneStating(party: RelatedParty): Boolean {
        val index = indexOfFirst { it.party == party }
        if (index >= 0) removeAt(index)
        return index >= 0
    }
}
