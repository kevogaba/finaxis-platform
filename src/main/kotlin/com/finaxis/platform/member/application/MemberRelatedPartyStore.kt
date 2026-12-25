package com.finaxis.platform.member.application

import com.finaxis.platform.member.domain.PartyShare
import com.finaxis.platform.member.domain.RelatedParty
import java.util.UUID

/** A current related party with the id of its row. */
data class StoredRelatedParty(
    val id: UUID,
    val party: RelatedParty,
)

/** A current related party and the member it belongs to. */
data class OwnedRelatedParty(
    val memberId: UUID,
    val party: RelatedParty,
)

/**
 * The persistence port of `member_related_party`. Every statement is restricted to one tenant;
 * "current" means not ended.
 */
interface MemberRelatedPartyStore {
    /** The member's current related parties, opened, in the order they were added. */
    fun current(
        organisationId: UUID,
        memberId: UUID,
    ): List<StoredRelatedParty>

    /** The current related party [id], opened, or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
    ): OwnedRelatedParty?

    /** The kind and share of each current related party; nothing is decrypted. */
    fun currentShares(
        organisationId: UUID,
        memberId: UUID,
    ): List<PartyShare>

    /** Ends the current rows [ids]; they are kept. */
    fun end(
        organisationId: UUID,
        ids: List<UUID>,
        actorId: UUID,
    )

    /** Inserts a current related party and returns its row id. */
    fun insert(
        organisationId: UUID,
        memberId: UUID,
        party: RelatedParty,
        actorId: UUID,
    ): UUID
}
