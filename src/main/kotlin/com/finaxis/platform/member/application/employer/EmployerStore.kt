package com.finaxis.platform.member.application.employer

import com.finaxis.platform.member.domain.EmployerProposal
import com.finaxis.platform.member.domain.EmployerStatus
import java.time.Instant
import java.util.UUID

/**
 * One employer with what waits for a second person. [proposedName] set means a change of name and
 * check-off code (a null [proposedCheckOffCode] then removes the code); [proposedStatus] set means
 * a deactivation or a reactivation. [proposalWithdrawn] says the last proposal was ended by
 * its own proposer, who is then also [decidedBy].
 */
data class Employer(
    val id: UUID,
    val organisationId: UUID,
    val code: String,
    val name: String,
    val checkOffCode: String?,
    val status: EmployerStatus,
    val proposedName: String?,
    val proposedCheckOffCode: String?,
    val proposedStatus: EmployerStatus?,
    val proposedBy: UUID,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val proposalWithdrawn: Boolean,
    val createdAt: Instant,
    val rowVersion: Long,
) {
    /** What waits for a second person, or null. */
    val pending: EmployerProposal?
        get() =
            when {
                status == EmployerStatus.PENDING_APPROVAL -> EmployerProposal.REGISTRATION
                proposedName != null -> EmployerProposal.CHANGE
                proposedStatus == EmployerStatus.INACTIVE -> EmployerProposal.DEACTIVATION
                proposedStatus == EmployerStatus.ACTIVE -> EmployerProposal.REACTIVATION
                else -> null
            }
}

/** A registration to insert, awaiting approval. */
data class NewEmployer(
    val organisationId: UUID,
    val code: String,
    val name: String,
    val checkOffCode: String?,
    val proposedBy: UUID,
)

/**
 * The list filter; [page] is zero-based. [pending] true keeps what awaits a decision, false
 * the rest, and [q] matches part of a name or code in any case.
 */
data class EmployerFilter(
    val status: EmployerStatus?,
    val pending: Boolean?,
    val q: String?,
    val page: Int,
    val size: Int,
)

/** One page of employers and the total of all matches. */
data class EmployerPage(
    val items: List<Employer>,
    val totalItems: Long,
)

/** The persistence port of `employer` (`V84`). Every method is scoped to one tenant. */
interface EmployerStore {
    /** Inserts a `PENDING_APPROVAL` employer. */
    fun insert(employer: NewEmployer): Employer

    /** The employer [id], locked `FOR UPDATE` when [forUpdate], or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): Employer?

    /**
     * The employers among [ids] by id, locked `FOR SHARE` in id order so that none of them can be
     * deactivated before the caller's transaction ends.
     */
    fun findShared(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, Employer>

    /** The employers among [codes] by code, a rejected or withdrawn one not included. */
    fun byCode(
        organisationId: UUID,
        codes: Set<String>,
    ): List<Employer>

    /** The employers among [ids] by id, for display; nothing is locked. */
    fun describe(
        organisationId: UUID,
        ids: Collection<UUID>,
    ): Map<UUID, Employer>

    /** Writes the state of the locked [after] and bumps its version; returns it as stored. */
    fun update(
        after: Employer,
        actorId: UUID,
    ): Employer

    /** A page of the tenant's employers, by code. */
    fun search(
        organisationId: UUID,
        filter: EmployerFilter,
    ): EmployerPage
}
