package com.finaxis.platform.member.application.bylaw

import com.finaxis.platform.member.domain.BylawStatus
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** One by-law version with its values, canonical as [BylawParameterCatalog] returns them. */
data class BylawPolicyVersion(
    val id: UUID,
    val organisationId: UUID,
    val versionNumber: Int,
    val status: BylawStatus,
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate?,
    val proposedBy: UUID,
    val proposedAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val rowVersion: Long,
    val parameters: Map<BylawParameterKey, Any>,
)

/** A version and those of its values that are looser than the law, whose limits apply instead. */
data class FlaggedBylawVersion(
    val version: BylawPolicyVersion,
    val breaches: List<BylawLimitBreach>,
)

/** One page of versions as a reader sees them, and the total of all matches. */
data class FlaggedBylawPage(
    val items: List<FlaggedBylawVersion>,
    val totalItems: Long,
)

/** What a proposal is stored with; the id, status and timestamps are the database's. */
data class NewBylawPolicyVersion(
    val organisationId: UUID,
    val versionNumber: Int,
    val effectiveFrom: LocalDate,
    val proposedBy: UUID,
    val parameters: Map<BylawParameterKey, Any>,
)

/** The list filter; [page] is zero-based. */
data class BylawPolicyFilter(
    val status: BylawStatus?,
    val page: Int,
    val size: Int,
)

/** One page of versions and the total of all matches. */
data class BylawPolicyPage(
    val items: List<BylawPolicyVersion>,
    val totalItems: Long,
)

/**
 * Persistence port of `bylaw_policy_version` and `bylaw_parameter` (`V77`). Every method is scoped
 * to one tenant; the guarded writes answer false when the row left the state they move it from.
 *
 * `ex_bylaw_policy_version_no_overlap` is not deferrable, so an approval supersedes the
 * predecessor before it approves the successor.
 */
@Suppress("TooManyFunctions") // One table and its parameters: each act and each read is one method.
interface BylawPolicyStore {
    /** Every version that applied on some day up to [until], in force or superseded, in order. */
    fun appliedUntil(
        organisationId: UUID,
        until: LocalDate,
    ): List<BylawPolicyVersion>

    /** Inserts a PENDING version and its parameters. */
    fun insert(version: NewBylawPolicyVersion): BylawPolicyVersion

    /** One more than the tenant's highest version number. */
    fun nextVersionNumber(organisationId: UUID): Int

    /** The version [id] of the tenant, locked `FOR UPDATE` when [forUpdate], or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): BylawPolicyVersion?

    /** The tenant's `APPROVED` version, locked `FOR UPDATE` when [forUpdate], or null. */
    fun latestApproved(
        organisationId: UUID,
        forUpdate: Boolean,
    ): BylawPolicyVersion?

    /** The `APPROVED` or `SUPERSEDED` version whose window holds [date], or null. */
    fun inForce(
        organisationId: UUID,
        date: LocalDate,
    ): BylawPolicyVersion?

    /** Moves a PENDING version to [to], recording [actorId] and [reason]. */
    fun decide(
        organisationId: UUID,
        id: UUID,
        to: BylawStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean

    /** Closes an APPROVED version as SUPERSEDED on [effectiveTo]. */
    fun supersede(
        organisationId: UUID,
        id: UUID,
        effectiveTo: LocalDate,
        actorId: UUID,
    ): Boolean

    /** A page of the tenant's versions, highest number first. */
    fun search(
        organisationId: UUID,
        filter: BylawPolicyFilter,
    ): BylawPolicyPage
}
