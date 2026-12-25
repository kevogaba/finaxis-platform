package com.finaxis.platform.member.application

import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.VerificationStatus
import java.time.LocalDate
import java.util.UUID

/** An identifier as a caller states it. Personal data; the string form is redacted. */
data class MemberIdentifierInput(
    val type: IdentifierType,
    val value: String,
    val expiresOn: LocalDate?,
) {
    override fun toString(): String = "MemberIdentifierInput(type=$type, [redacted])"
}

/** A current identifier, opened. Personal data; the string form is redacted. */
data class MemberIdentifier(
    val id: UUID,
    val type: IdentifierType,
    val value: String,
    val verificationStatus: VerificationStatus,
    val expiresOn: LocalDate?,
) {
    override fun toString(): String = "MemberIdentifier(id=$id, type=$type, [redacted])"
}

/** A normalised identifier and its blind index, to be written. */
class NewMemberIdentifier(
    val type: IdentifierType,
    val value: String,
    val blindIndex: ByteArray,
    val expiresOn: LocalDate?,
) {
    /** The value and the index are never printed. */
    override fun toString(): String = "NewMemberIdentifier(type=$type, [redacted])"
}

/** A current identifier as it is compared, without opening its value. */
class StoredIdentifierIndex(
    val id: UUID,
    val type: IdentifierType,
    val blindIndex: ByteArray,
    val expiresOn: LocalDate?,
    val verificationStatus: VerificationStatus,
) {
    /** Whether [other] states the same value with the same expiry. */
    fun states(other: NewMemberIdentifier): Boolean =
        type == other.type &&
            expiresOn == other.expiresOn &&
            blindIndex.contentEquals(other.blindIndex)

    /** The index is never printed. */
    override fun toString(): String = "StoredIdentifierIndex(id=$id, type=$type)"
}

/**
 * The persistence port of `member_identifier`. Every statement is restricted to one tenant;
 * "current" means not superseded.
 */
interface MemberIdentifierStore {
    /** The member's current identifiers with their values, by type. */
    fun current(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberIdentifier>

    /** The member's current identifiers as indexes; nothing is decrypted. */
    fun currentIndexes(
        organisationId: UUID,
        memberId: UUID,
    ): List<StoredIdentifierIndex>

    /**
     * The member's identifier row [identifierId], current or superseded, with its value, or null.
     */
    fun find(
        organisationId: UUID,
        memberId: UUID,
        identifierId: UUID,
    ): MemberIdentifier?

    /** Ends the current rows [ids]; they are kept and are no longer live. */
    fun supersede(
        organisationId: UUID,
        ids: List<UUID>,
        actorId: UUID,
    )

    /** Inserts a current, unverified, not yet live identifier and returns its row id. */
    fun insert(
        organisationId: UUID,
        memberId: UUID,
        identifier: NewMemberIdentifier,
        actorId: UUID,
    ): UUID

    /** Sets what is known of one current identifier's truth. */
    fun setVerificationStatus(
        organisationId: UUID,
        identifierId: UUID,
        status: VerificationStatus,
        actorId: UUID,
    )

    /**
     * Sets whether the member's current identifiers are live, one row at a time in identifier type
     * order, so two transactions claiming the same values cannot deadlock.
     */
    fun setLive(
        organisationId: UUID,
        memberId: UUID,
        live: Boolean,
        actorId: UUID,
    )
}
