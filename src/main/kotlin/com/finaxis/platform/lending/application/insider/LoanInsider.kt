package com.finaxis.platform.lending.application.insider

import com.finaxis.platform.jooq.tables.references.LOAN_INSIDER
import com.finaxis.platform.lending.application.DecidedRecord
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.domain.Decision
import com.finaxis.platform.lending.domain.DecisionStatus
import com.finaxis.platform.lending.domain.InsiderCapacity
import com.finaxis.platform.lending.domain.InsiderRelationship
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** What a proposer states about a member who is an insider. */
data class InsiderTerms(
    val memberId: UUID,
    val capacity: InsiderCapacity,
    /** The insider the member is related to; exactly for `RELATED`. */
    val relatedToMemberId: UUID?,
    val relationship: InsiderRelationship?,
    /** The member's own staff login, if they have one. */
    val userAccountId: UUID?,
    val effectiveFrom: LocalDate,
) {
    override fun toString(): String = "InsiderTerms(memberId=$memberId, capacity=$capacity)"
}

/** That an entry ends after [endsOn], once a second person agreed. */
data class InsiderEnd(
    val endsOn: LocalDate,
    val proposedBy: UUID,
    val proposedAt: Instant,
    val agreedBy: UUID?,
    val agreedAt: Instant?,
    val selfApproved: Boolean,
)

/** An entry of the insider register (`loan_insider`). */
data class LoanInsider(
    override val id: UUID,
    override val organisationId: UUID,
    val terms: InsiderTerms,
    override val decision: Decision,
    val end: InsiderEnd?,
    val rowVersion: Long,
) : DecidedRecord {
    override val resourceType = "LOAN_INSIDER"

    override fun auditFacts(): Map<String, Any> =
        buildMap {
            put("memberId", terms.memberId.toString())
            put("capacity", terms.capacity.name)
            put("effectiveFrom", terms.effectiveFrom.toString())
            terms.userAccountId?.let { put("loginUserId", it.toString()) }
            end?.let { put("endsOn", it.endsOn.toString()) }
        }
}

/** Which entries a list shows; a null leaves the choice open. */
data class InsiderFilter(
    val memberId: UUID? = null,
    val status: DecisionStatus? = null,
)

/** `loan_insider` (`V138`), always within one tenant. */
interface LoanInsiderStore {
    /** Inserts a `PENDING` entry. One the member already has fails with a duplicate key. */
    fun insert(
        organisationId: UUID,
        terms: InsiderTerms,
        proposedBy: UUID,
    ): LoanInsider

    /** One entry of any status, locked `FOR UPDATE` when asked. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): LoanInsider?

    /**
     * Whether another member than [memberId] has an entry with the login [userAccountId] that
     * waits, or that did not end before [today].
     */
    fun loginOfAnother(
        organisationId: UUID,
        userAccountId: UUID,
        memberId: UUID,
        today: LocalDate,
    ): Boolean

    /** Moves a `PENDING` entry to [to]; false when it was not pending. */
    fun decide(
        entry: LoanInsider,
        to: DecisionStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean

    /** Records that [actorId] asks for an approved entry to end; false when it cannot. */
    fun proposeEnd(
        entry: LoanInsider,
        endsOn: LocalDate,
        actorId: UUID,
    ): Boolean

    /** Records that [actorId] agreed to the end; false when none waited. */
    fun agreeEnd(
        entry: LoanInsider,
        actorId: UUID,
    ): Boolean

    /** Drops an end that nobody agreed to yet; false when none waited. */
    fun dropEnd(
        entry: LoanInsider,
        actorId: UUID,
    ): Boolean

    /** A page of entries, newest first. */
    fun list(
        organisationId: UUID,
        filter: InsiderFilter,
        page: Int,
        size: Int,
    ): LendingPage<LoanInsider>
}

/** What a decision on a loan asks of the register, always within one tenant. */
interface InsiderLookup {
    /** Whether [memberId] is an insider on [date]. */
    fun isCurrent(
        organisationId: UUID,
        memberId: UUID,
        date: LocalDate,
    ): Boolean

    /**
     * Whether the login [userAccountId] is that of one of [memberIds], or of somebody whom an
     * entry relates to one of them; see [interestsOf].
     */
    fun isLoginOfOrRelatedTo(
        organisationId: UUID,
        userAccountId: UUID,
        memberIds: Set<UUID>,
        today: LocalDate,
    ): Boolean = interestsOf(organisationId, userAccountId, today).any { it in memberIds }

    /**
     * The members whose login [userAccountId] is, with everybody an entry relates to one of them,
     * either way round; empty for a login of no member. It goes by the entries that wait too, and
     * by those that did not end before [today].
     */
    fun interestsOf(
        organisationId: UUID,
        userAccountId: UUID,
        today: LocalDate,
    ): Set<UUID>
}
