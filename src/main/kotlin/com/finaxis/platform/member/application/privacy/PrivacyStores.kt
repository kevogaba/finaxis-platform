package com.finaxis.platform.member.application.privacy

import com.finaxis.platform.member.ConsentChannel
import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.domain.ConsentMethod
import com.finaxis.platform.member.domain.DataSubjectOutcome
import com.finaxis.platform.member.domain.DataSubjectRequestKind
import com.finaxis.platform.member.domain.DataSubjectRequestStatus
import com.finaxis.platform.member.domain.ErasureSubject
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** One entry of the consent history. It holds no personal data. */
data class MemberConsent(
    val id: UUID,
    val purpose: ConsentPurpose,
    val channel: ConsentChannel?,
    val granted: Boolean,
    val method: ConsentMethod,
    val wordingVersion: String,
    val recordedAt: Instant,
    val recordedBy: UUID,
    /** When the member gave it, where a legacy import states that; else null. */
    val givenOn: LocalDate? = null,
)

/** An entry to append. */
data class NewMemberConsent(
    val organisationId: UUID,
    val memberId: UUID,
    val purpose: ConsentPurpose,
    val channel: ConsentChannel?,
    val granted: Boolean,
    val method: ConsentMethod,
    val wordingVersion: String,
    val recordedBy: UUID,
    val givenOn: LocalDate? = null,
)

/** One page of the consent history, newest first. */
data class MemberConsentPage(
    val items: List<MemberConsent>,
    val totalItems: Long,
)

/** The persistence port of `member_consent`: it appends and reads, nothing else. */
interface MemberConsentStore {
    /** Appends an entry and returns its id. */
    fun insert(consent: NewMemberConsent): UUID

    /** A page of the member's history. */
    fun history(
        organisationId: UUID,
        memberId: UUID,
        page: Int,
        size: Int,
    ): MemberConsentPage

    /** Every entry of the member, newest first: an access request's export. */
    fun all(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberConsent>

    /** The latest entry of each purpose and channel. */
    fun latest(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberConsent>

    /** Whether the member's personal data has been erased, after which nothing is consented. */
    fun memberErased(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean
}

/** A data-subject request. The string form holds no reason. */
data class DataSubjectRequest(
    val id: UUID,
    val organisationId: UUID,
    val memberId: UUID,
    val kind: DataSubjectRequestKind,
    val receivedOn: LocalDate,
    val dueOn: LocalDate?,
    val status: DataSubjectRequestStatus,
    val outcomeCode: DataSubjectOutcome?,
    val refusalReason: String?,
    val createdBy: UUID,
    val completedBy: UUID?,
    val completedAt: Instant?,
    val rowVersion: Long,
) {
    override fun toString(): String = "DataSubjectRequest(id=$id, kind=$kind, status=$status)"
}

/** A request to insert, `OPEN`. */
data class NewDataSubjectRequest(
    val organisationId: UUID,
    val memberId: UUID,
    val kind: DataSubjectRequestKind,
    val receivedOn: LocalDate,
    val dueOn: LocalDate?,
    val createdBy: UUID,
)

/** How an open request is answered: an outcome, or a reason for refusing. */
data class DataSubjectAnswer(
    val status: DataSubjectRequestStatus,
    val outcomeCode: DataSubjectOutcome?,
    val refusalReason: String?,
    val actorId: UUID,
) {
    override fun toString(): String = "DataSubjectAnswer(status=$status)"
}

/** A bounded search of a tenant's requests. [overdueBefore] keeps only open, late ones. */
data class DataSubjectRequestSearch(
    val organisationId: UUID,
    val status: DataSubjectRequestStatus?,
    val overdueBefore: LocalDate?,
    val memberId: UUID?,
    val page: Int,
    val size: Int,
)

/** One page of requests, the most urgent deadline first. */
data class DataSubjectRequestPage(
    val items: List<DataSubjectRequest>,
    val totalItems: Long,
)

/** The persistence port of `data_subject_request`. */
@Suppress("TooManyFunctions") // One method per query of the port.
interface DataSubjectRequestStore {
    /** The members among [memberIds] by id, in one read. */
    fun named(
        organisationId: UUID,
        memberIds: Collection<UUID>,
    ): Map<UUID, NamedMember>

    /** Inserts an `OPEN` request. */
    fun insert(request: NewDataSubjectRequest): DataSubjectRequest

    /** The tenant's request, or null. */
    fun find(
        organisationId: UUID,
        requestId: UUID,
    ): DataSubjectRequest?

    /** As [find], locking the row until the transaction ends. */
    fun lock(
        organisationId: UUID,
        requestId: UUID,
    ): DataSubjectRequest?

    /** Writes the answer of the locked, open [request]. */
    fun answer(
        request: DataSubjectRequest,
        answer: DataSubjectAnswer,
    ): DataSubjectRequest

    /**
     * The member's `OPEN` requests, locked in id order until the transaction ends. With
     * [skipLocked] one another transaction holds is left out rather than waited for.
     */
    fun lockOpenOfMember(
        organisationId: UUID,
        memberId: UUID,
        skipLocked: Boolean,
    ): List<DataSubjectRequest>

    /** A page of the requests matching [search]. */
    fun search(search: DataSubjectRequestSearch): DataSubjectRequestPage

    /** Every request of one member, newest first. */
    fun ofMember(
        organisationId: UUID,
        memberId: UUID,
    ): List<DataSubjectRequest>

    /** For every tenant, the deadlines of its open requests with how many share each. */
    fun openDeadlines(): Map<UUID, Map<LocalDate, Int>>
}

/** A member whose records are past the period they are kept for. */
data class ExpiredRecord(
    val memberId: UUID,
    val memberNumber: String?,
    val displayName: String,
    val memberStatus: String,
    val closedOn: LocalDate,
) {
    override fun toString(): String = "ExpiredRecord([redacted])"
}

/** One page of expired records. */
data class ExpiredRecordPage(
    val items: List<ExpiredRecord>,
    val totalItems: Long,
)

/**
 * Which records are past their period: rejected or withdrawn applications closed before
 * [applicationsBefore], and members who left on or before [exitedUntil], none when it is null.
 */
data class ExpiredRecordSearch(
    val organisationId: UUID,
    val applicationsBefore: LocalDate,
    val exitedUntil: LocalDate?,
    val page: Int,
    val size: Int,
)

/** Whose a row is: the number, null before admission, and the name, `[erased]` once erased. */
data class NamedMember(
    val memberNumber: String?,
    val displayName: String,
) {
    override fun toString(): String = "NamedMember([redacted])"
}

/** What erasure and its checks read of a member; nothing is decrypted. */
data class ErasureMember(
    val id: UUID,
    val organisationId: UUID,
    val homeBranchId: UUID,
    val subject: ErasureSubject,
    /** Null for an applicant who was never admitted. */
    val memberNumber: String?,
    val displayName: String,
) {
    /** What the approver of an erasure types back: the number, or an applicant's name. */
    fun confirms(typed: String): Boolean =
        memberNumber?.let { it == typed.trim() }
            ?: displayName.equals(typed.trim(), ignoreCase = true)

    override fun toString(): String = "ErasureMember(id=$id, status=${subject.status})"
}

/** A group or joint member that [rowId] names the erased member a signatory of. */
data class SigningFor(
    val rowId: UUID,
    val memberId: UUID,
    val homeBranchId: UUID,
)

/** The persistence port of erasure. */
interface MemberErasureStore {
    /** The member, holding the row `FOR UPDATE`; null when the tenant has none. */
    fun lock(
        organisationId: UUID,
        memberId: UUID,
    ): ErasureMember?

    /** The member, unlocked; null when the tenant has none. */
    fun find(
        organisationId: UUID,
        memberId: UUID,
    ): ErasureMember?

    /** The current signatory rows that name [memberId] as the signatory of another member. */
    fun signingFor(
        organisationId: UUID,
        memberId: UUID,
    ): List<SigningFor>

    /** A page of the members whose records are past their period. */
    fun expired(search: ExpiredRecordSearch): ExpiredRecordPage
}
