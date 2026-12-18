package com.finaxis.platform.iam.application.authority

import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.iam.domain.AuthorityLimitStatus
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The largest page a limit list may ask for, the cap the other paged lists use (ADR 0060). */
const val MAXIMUM_AUTHORITY_LIMIT_PAGE_SIZE: Int = 100

/** The values a limit proposal is stored with; the id, status and timestamps are the database's. */
data class NewAuthorityLimit(
    val organisationId: UUID,
    val subjectType: AuthoritySubjectType,
    val roleId: UUID?,
    val userId: UUID?,
    val operationClass: AuthorityOperationClass,
    val currencyCode: String,
    val maxAmount: BigDecimal,
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate?,
    val proposedBy: UUID,
)

/** Optional filters of the limit list, AND-combined; [page] is zero-based. */
data class AuthorityLimitFilter(
    val organisationId: UUID,
    val subjectType: AuthoritySubjectType? = null,
    val roleId: UUID? = null,
    val userId: UUID? = null,
    val operationClass: AuthorityOperationClass? = null,
    val status: AuthorityLimitStatus? = null,
    val page: Int = 0,
    val size: Int = 25,
)

/** A limit in force for one subject, as the resolver reads it (ADR 0060 Q11). */
data class LimitInForce(
    val subjectType: AuthoritySubjectType,
    val subjectKey: UUID,
    val maxAmount: BigDecimal,
)

/** The key and the date a resolver reads the limits in force for (ADR 0060 Q11). */
data class LimitsInForceQuery(
    val organisationId: UUID,
    val operationClass: AuthorityOperationClass,
    val currencyCode: String,
    val onDate: LocalDate,
    val userId: UUID,
    val roleIds: Collection<UUID>,
)

/**
 * Persistence port for `authority_limit` (#508, ADR 0060 D10, W5). Every method is scoped to one
 * tenant. The guarded writes return whether they moved the row, so a caller that lost a race to
 * another decision refuses with the status it read rather than writing over it.
 *
 * **Approval statement order.** `ex_authority_limit_no_overlap` is NOT deferrable, so approving a
 * successor while its predecessor is still open (`effective_to` null) fails with SQLSTATE `23P01`.
 * An approval therefore runs, in one transaction, in exactly this order:
 * 1. [lockById] the PENDING successor;
 * 2. [lockLatestApproved] the predecessor of its key;
 * 3. [supersede] the predecessor with `effective_to = successor.effective_from - 1 day`;
 * 4. [decide] the successor to APPROVED.
 *
 * The lock order across the approval is: the pending row, then the predecessor, then the business
 * date `FOR SHARE` (taken by the service, not by this port). Every approval takes the locks in that
 * order, so two approvals of one key cannot deadlock.
 */
interface AuthorityLimitStore {
    /**
     * Inserts a PENDING limit proposal. A second pending proposal for the same subject, class and
     * currency fails with `DuplicateKeyException` on `uq_authority_limit_pending`.
     */
    fun insert(limit: NewAuthorityLimit): AuthorityLimit

    /** The limit with [id] in [organisationId], whatever its status, or null. */
    fun findById(
        organisationId: UUID,
        id: UUID,
    ): AuthorityLimit?

    /** Locks the limit with [id] `FOR UPDATE`; requires an active transaction. */
    fun lockById(
        organisationId: UUID,
        id: UUID,
    ): AuthorityLimit?

    /**
     * Locks the APPROVED row of the key with the greatest `effective_from` `FOR UPDATE`, or null
     * when the key has none. The key is the subject, the class and the currency. Taken after the
     * pending row's [lockById] and before the business date `FOR SHARE` (see the interface KDoc).
     */
    fun lockLatestApproved(
        organisationId: UUID,
        subjectKey: UUID,
        operationClass: AuthorityOperationClass,
        currencyCode: String,
    ): AuthorityLimit?

    /** The APPROVED row of the key with the greatest `effective_from`, unlocked, or null. */
    fun latestApproved(
        organisationId: UUID,
        subjectKey: UUID,
        operationClass: AuthorityOperationClass,
        currencyCode: String,
    ): AuthorityLimit?

    /**
     * Moves a PENDING limit to [to] (APPROVED, REJECTED or WITHDRAWN), recording [actorId] and
     * [reason]. Returns false when the row is no longer PENDING. Refused with
     * [IllegalArgumentException] for any other target. Approve only after [supersede] of the
     * predecessor (see the interface KDoc), or the exclusion constraint refuses with `23P01`.
     */
    fun decide(
        organisationId: UUID,
        id: UUID,
        to: AuthorityLimitStatus,
        actorId: UUID,
        reason: String?,
    ): Boolean

    /**
     * Closes an APPROVED limit as SUPERSEDED on [effectiveTo]. Returns false when the row is no
     * longer APPROVED.
     */
    fun supersede(
        organisationId: UUID,
        id: UUID,
        effectiveTo: LocalDate,
        actorId: UUID,
    ): Boolean
}

/** The read side of `authority_limit` for the tenant's list (ADR 0060 P), always paged. */
interface AuthorityLimitListing {
    /** One page of the tenant's limits, newest proposal first (`proposed_at`, then `id`). */
    fun search(filter: AuthorityLimitFilter): List<AuthorityLimit>

    /** The number of limits [filter] matches, across all pages. */
    fun count(filter: AuthorityLimitFilter): Long
}

/** The reads the amount resolver makes of `authority_limit` and of the actor's roles (Q11). */
interface AuthorityLimitResolutionStore {
    /**
     * The APPROVED and SUPERSEDED limits whose window holds [onDate] for the user [userId] or for
     * one of [roleIds], of the given class and currency (ADR 0060 Q11).
     */
    fun limitsInForce(query: LimitsInForceQuery): List<LimitInForce>

    /**
     * The role ids [userId] holds at the act's scope (ADR 0060 F): an ACTIVE membership, an ACTIVE
     * assignment and an ACTIVE role, at TENANT scope, or at BRANCH scope on [branchId] while that
     * branch is ACTIVE. A null [branchId] counts TENANT-scope assignments only.
     */
    fun heldRoleIds(
        organisationId: UUID,
        userId: UUID,
        branchId: UUID?,
    ): Set<UUID>

    /** The tenant's functional currency (`organisation.base_currency_code`), or null if unknown. */
    fun functionalCurrencyOf(organisationId: UUID): String?
}
