package com.finaxis.platform.member.application

import com.finaxis.platform.member.domain.MemberDocumentStatus
import com.finaxis.platform.member.domain.MemberDocumentType
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** One document of a member. The string form holds no reference and no date. */
data class MemberDocument(
    val id: UUID,
    val type: MemberDocumentType,
    val storedObjectId: UUID,
    val paymentReference: String?,
    val expiresOn: LocalDate?,
    val createdAt: Instant,
    /** Who added it. */
    val createdBy: UUID? = null,
) {
    override fun toString(): String = "MemberDocument(id=$id, type=$type)"
}

/** A document to insert as `CURRENT`. */
data class NewMemberDocument(
    val type: MemberDocumentType,
    val storedObjectId: UUID,
    val expiresOn: LocalDate?,
)

/** The persistence port of `member_document`. Every statement is restricted to one tenant. */
@Suppress("TooManyFunctions") // One method per query of the port.
interface MemberDocumentStore {
    /** The member's `CURRENT` documents, by type then age. */
    fun current(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberDocument>

    /**
     * How many members of the tenant other than [memberId] hold [reference], trimmed and whatever
     * its case, on a current proof of payment.
     */
    fun otherMembersWithPaymentReference(
        organisationId: UUID,
        memberId: UUID,
        reference: String,
    ): Int

    /** Inserts [document] as `CURRENT` and returns it. */
    fun insert(
        organisationId: UUID,
        memberId: UUID,
        document: NewMemberDocument,
        actorId: UUID,
    ): MemberDocument

    /** Moves the `CURRENT` rows [ids] to [status]. */
    fun end(
        organisationId: UUID,
        ids: List<UUID>,
        status: MemberDocumentStatus,
        actorId: UUID,
    )

    /** The files proposed with the change [changeId], by type then age. */
    fun proposed(
        organisationId: UUID,
        changeId: UUID,
    ): List<MemberDocument>

    /** Inserts [document] as `PROPOSED` with the change [changeId] and returns it. */
    fun insertProposed(
        organisationId: UUID,
        memberId: UUID,
        changeId: UUID,
        document: NewMemberDocument,
        actorId: UUID,
    ): MemberDocument

    /** Moves the `PROPOSED` rows [ids] to [status]. */
    fun endProposed(
        organisationId: UUID,
        ids: List<UUID>,
        status: MemberDocumentStatus,
        actorId: UUID,
    )

    /** Writes the two editable columns of [document]. */
    fun update(
        organisationId: UUID,
        document: MemberDocument,
        actorId: UUID,
    )

    /** The stored object of every row of the member, whatever its status. */
    fun storedObjectIds(
        organisationId: UUID,
        memberId: UUID,
    ): List<UUID>

    /** Marks every row of the member `REMOVED` and nulls its reference and expiry date. */
    fun erase(
        organisationId: UUID,
        memberId: UUID,
        actorId: UUID,
    )
}
