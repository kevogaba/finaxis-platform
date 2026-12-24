package com.finaxis.platform.member.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.member.MemberPermissionGuard
import com.finaxis.platform.member.application.MemberRelatedPartyStore
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.StoredRelatedParty
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.member.domain.MemberStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * A member's current related parties and the version a replacement of them must name. When
 * [masked], contacts and identification numbers show only their last characters.
 */
data class MemberRelatedPartySet(
    val memberId: UUID,
    val rowVersion: Long,
    val masked: Boolean,
    val parties: List<StoredRelatedParty>,
)

/** The gated read of a member's related parties, authorised as [MemberQueryService] is. */
@Service
class MemberRelatedPartyQueryService(
    private val guard: MemberPermissionGuard,
    private val members: MemberStore,
    private val relatedPartyStore: MemberRelatedPartyStore,
) {
    /**
     * One member's current related parties, read from one snapshot. Contacts and identification
     * numbers are whole only for the author of a `DRAFT`.
     */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun relatedParties(
        actor: MemberActor,
        memberId: UUID,
    ): MemberRelatedPartySet {
        val visibility =
            guard.branchVisibility(actor.actorId, actor.organisationId, MemberPermissions.VIEW)
        if (visibility.isNone) throw MissingPermissionException(MemberPermissions.VIEW)
        val member =
            members.findSummary(actor.organisationId, memberId, visibility.restriction)
                ?: throw unseenMember(visibility)
        val whole = member.status == MemberStatus.DRAFT && member.createdBy == actor.actorId
        val parties = relatedPartyStore.current(actor.organisationId, member.id)
        return MemberRelatedPartySet(
            memberId = member.id,
            rowVersion = member.rowVersion,
            masked = !whole,
            parties =
                if (whole) {
                    parties
                } else {
                    parties.map { it.copy(party = it.party.masked()) }
                },
        )
    }
}
