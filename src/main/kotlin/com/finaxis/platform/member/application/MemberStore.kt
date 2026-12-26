package com.finaxis.platform.member.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.domain.AddressType
import com.finaxis.platform.member.domain.Gender
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.MaritalStatus
import com.finaxis.platform.member.domain.MemberStatus
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The personal details of an individual member. Personal data: never log it, put it in an audit
 * row, or return it from a mutation (ADR 0062 P11). The string form is redacted.
 */
data class MemberPerson(
    val firstName: String,
    val middleName: String?,
    val lastName: String,
    val dateOfBirth: LocalDate?,
    val placeOfBirth: String?,
    val occupation: String?,
    val gender: Gender?,
    val maritalStatus: MaritalStatus?,
    val nationality: String?,
) {
    override fun toString(): String = "MemberPerson([redacted])"
}

/** One address of a member. Personal data; the string form is redacted. */
data class MemberAddress(
    val type: AddressType,
    val line1: String,
    val line2: String?,
    val locality: String?,
    val region: String?,
    val postalCode: String?,
    val countryCode: String,
) {
    override fun toString(): String = "MemberAddress(type=$type, [redacted])"
}

/** A current address with the id of its row. */
data class StoredMemberAddress(
    val id: UUID,
    val address: MemberAddress,
)

/** A member with their person and current addresses. */
data class MemberRecord(
    val id: UUID,
    val organisationId: UUID,
    val memberNumber: String?,
    val memberType: MemberType,
    val status: MemberStatus,
    val homeBranchId: UUID,
    val displayName: String,
    val preferredLanguage: String,
    val person: MemberPerson?,
    val addresses: List<StoredMemberAddress>,
    val mandateRule: MandateRule?,
    val createdBy: UUID?,
    val createdAt: Instant,
    val updatedAt: Instant,
    val rowVersion: Long,
    /** When the personal data was pseudonymised. */
    val erasedAt: Instant? = null,
    /** The latest submitter. */
    val submittedBy: UUID? = null,
    val submittedAt: Instant? = null,
    /** Why the latest return, rejection or withdrawal happened. Free text; never logged. */
    val statusReason: String? = null,
    val admittedOn: LocalDate? = null,
    /** When the member left. */
    val exitedOn: LocalDate? = null,
    /** Why a member imported as exited left, if the file said; an exit keeps its own. */
    val importedExitReason: MemberExitKind? = null,
    /** Who took the latest decision since the latest submission; only a read fills it. */
    val decidedBy: UUID? = null,
    /** The change waiting for a second person; only a read fills it. */
    val pendingChangeId: UUID? = null,
    /** The status change waiting for a second person; only a read fills it. */
    val pendingStatusRequestId: UUID? = null,
    /** The exit neither completed nor withdrawn; only a read fills it. */
    val openExitId: UUID? = null,
    /** The legacy import that brought the member in (#549); null for one captured here. */
    val importBatchId: UUID? = null,
    /** The code of the home branch; only a read fills it. */
    val homeBranchCode: String? = null,
    /** The name of the home branch; only a read fills it. */
    val homeBranchName: String? = null,
) {
    override fun toString(): String = "MemberRecord(id=$id, status=$status)"
}

/** A member as a list shows them: no date of birth, person or address. */
data class MemberSummary(
    val id: UUID,
    val memberNumber: String?,
    val memberType: MemberType,
    val status: MemberStatus,
    val homeBranchId: UUID,
    val displayName: String,
    val rowVersion: Long,
    val createdBy: UUID?,
    val createdAt: Instant,
    val mandateRule: MandateRule? = null,
    val submittedAt: Instant? = null,
    /** When the personal data was pseudonymised. */
    val erasedAt: Instant? = null,
    /** The code of the home branch; only a list or search fills it. */
    val homeBranchCode: String? = null,
    /** The name of the home branch; only a list or search fills it. */
    val homeBranchName: String? = null,
)

/** What capture and amend both write. */
data class MemberDetails(
    val homeBranchId: UUID,
    val displayName: String,
    val preferredLanguage: String,
    /** Null for a joint, group or company member. */
    val person: MemberPerson?,
    val addresses: List<MemberAddress>,
)

/** A draft to insert. */
data class NewMember(
    val organisationId: UUID,
    val memberType: MemberType,
    val details: MemberDetails,
    val createdBy: UUID,
    /** The legacy import that brings the member in; null for one who applies. */
    val importBatchId: UUID? = null,
)

/** What a register search matches on. The string forms hold no criterion (ADR 0062 P11). */
sealed interface MemberMatch {
    /** The member holding exactly this number. */
    class Number(
        val memberNumber: String,
    ) : MemberMatch

    /** Members whose display name holds [fragment], whatever its case. */
    class Name(
        val fragment: String,
    ) : MemberMatch

    /** Members with a current identifier of [type] under this blind index. */
    class Identifier(
        val type: IdentifierType,
        val blindIndex: ByteArray,
    ) : MemberMatch
}

/** The bounded search of one tenant's register. [visibleBranchIds] null means every branch. */
data class MemberSearch(
    val organisationId: UUID,
    val visibleBranchIds: Set<UUID>?,
    val branchId: UUID?,
    val status: MemberStatus?,
    val page: Int,
    val size: Int,
    val match: MemberMatch? = null,
    val memberType: MemberType? = null,
    val createdBy: UUID? = null,
    /** False leaves out the members whose personal data was erased. */
    val includeErased: Boolean = true,
)

/** One page of members and the total of all matches. */
data class MemberPage(
    val items: List<MemberSummary>,
    val totalItems: Long,
)

/** The write of a member's state, which only the state machine does. */
interface MemberStatusStore {
    /**
     * Writes the status columns of the locked [before] from [after] (status, submitter, reason,
     * member number, admission and exit dates) and bumps the `row_version`.
     */
    fun changeStatus(
        before: MemberRecord,
        after: MemberRecord,
        actorId: UUID,
    ): MemberRecord
}

/**
 * Records that something kept beside a locked member changed, without spending a `row_version`:
 * a `SERIALIZABLE` act waiting for the row's lock then fails and reads afresh (#544).
 */
fun interface MemberChangeMarker {
    /** Stamps the locked [member] as changed by [actorId]. */
    fun markChanged(
        member: MemberRecord,
        actorId: UUID,
    )
}

/** The persistence port of the member register. Every read is restricted to one tenant. */
interface MemberStore {
    /** Inserts a `DRAFT` member with their person and addresses. */
    fun insert(member: NewMember): MemberRecord

    /** The member, when visible: [visibleBranchIds] null means every home branch. */
    fun find(
        organisationId: UUID,
        memberId: UUID,
        visibleBranchIds: Set<UUID>?,
    ): MemberRecord?

    /** As [find], locking the member row `FOR UPDATE` until the transaction ends. */
    fun lock(
        organisationId: UUID,
        memberId: UUID,
        visibleBranchIds: Set<UUID>?,
    ): MemberRecord?

    /**
     * Replaces the details of the locked draft [before] and bumps its `row_version`. An address
     * that did not change keeps its row; a replaced one is ended and a new row inserted.
     */
    fun replace(
        before: MemberRecord,
        details: MemberDetails,
        actorId: UUID,
    ): MemberRecord

    /** Bumps the `row_version` of the locked [before], whose own details do not change. */
    fun touch(
        before: MemberRecord,
        actorId: UUID,
    ): MemberRecord

    /** As [touch], also setting the mandate rule of the locked [before]. */
    fun setMandateRule(
        before: MemberRecord,
        rule: MandateRule,
        actorId: UUID,
    ): MemberRecord

    /**
     * As [find] without the person and addresses, so nothing is decrypted. With [forShare] the
     * member row is locked `FOR SHARE` until the transaction ends.
     */
    fun findSummary(
        organisationId: UUID,
        memberId: UUID,
        visibleBranchIds: Set<UUID>?,
        forShare: Boolean = false,
    ): MemberSummary?

    /**
     * A page of the members matching [search], by name then id; a queue of submitted, reviewed or
     * approved applications is oldest submission first.
     */
    fun search(search: MemberSearch): MemberPage
}

/** Refuses a change to, or an export of, a member whose personal data has been erased. */
fun MemberRecord.requireNotErased() {
    if (erasedAt != null) {
        throw ConflictException(
            code = MemberErrors.ERASED,
            safeDetail = "The member's personal data has been erased.",
        )
    }
}
