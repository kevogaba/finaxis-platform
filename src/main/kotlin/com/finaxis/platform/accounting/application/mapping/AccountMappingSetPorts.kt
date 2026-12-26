package com.finaxis.platform.accounting.application.mapping

import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountMappingSet
import com.finaxis.platform.accounting.domain.AccountMappingSetStatus
import com.finaxis.platform.accounting.domain.AccountRole
import java.time.OffsetDateTime
import java.util.UUID

/** A mapping set before the database has given it an identity; always created as `DRAFT`. */
data class NewAccountMappingSet(
    val organisationId: UUID,
    val code: String,
    val name: String,
    val description: String?,
    val actorId: UUID,
)

/**
 * A status change of a mapping set, with the actor and reason it records (#518, ADR 0061 W1).
 *
 * The store sets the columns the target status owns: `PENDING_APPROVAL` records the submission,
 * `DRAFT` (a return) clears it and keeps the [reason], `APPROVED` records the decision, `CANCELLED`
 * and `RETIRED` keep the [reason] and, for a retirement, the retirer.
 */
data class AccountMappingSetMove(
    val to: AccountMappingSetStatus,
    val actorId: UUID,
    val reason: String? = null,
    val at: OffsetDateTime,
)

/**
 * The `gl_account_mapping_set` port (#518, ADR 0061 D2). Every locking or writing method requires
 * an active transaction. The production adapter is
 * [com.finaxis.platform.accounting.adapter.outbound.persistence.JooqAccountMappingSetStore].
 *
 * `updateDraft` and `move` compare the status and the `row_version` the caller read, and return
 * null when either no longer holds, as the balance-watch threshold store does: the service turns
 * null into a stale refusal.
 *
 * Twelve functions, on purpose: one table, its mappings and the reads that the service, the query
 * service and the posting paths make of it. Splitting "read one" from "read a page" would hand the
 * adapter two interfaces over one table that no caller can tell apart (the same reasoning as
 * `JournalReadStore`).
 */
@Suppress("TooManyFunctions")
interface AccountMappingSetStore {
    /** Inserts a `DRAFT` set and returns it with its generated id. */
    fun insert(new: NewAccountMappingSet): AccountMappingSet

    /** One set by id, tenant-scoped, without locking; null when the tenant has no such id. */
    fun findById(
        organisationId: UUID,
        setId: UUID,
    ): AccountMappingSet?

    /** Takes the set `FOR UPDATE` and returns it as read under the lock; null when none. */
    fun lockForChange(
        organisationId: UUID,
        setId: UUID,
    ): AccountMappingSet?

    /**
     * Replaces the name and description of [set], a `DRAFT` at [AccountMappingSet.rowVersion], and
     * increments its row version; null when the set has left `DRAFT` or was changed since.
     */
    fun updateDraft(
        set: AccountMappingSet,
        name: String,
        description: String?,
        actorId: UUID,
    ): AccountMappingSet?

    /** Moves [set] to [move]'s status as a compare-and-set on its status and row version. */
    fun move(
        set: AccountMappingSet,
        move: AccountMappingSetMove,
    ): AccountMappingSet?

    /**
     * Replaces every mapping of a `DRAFT` set: the rows are deleted, then one row per mapping is
     * inserted. The caller has checked the set is a draft under its lock.
     */
    fun replaceMappings(
        organisationId: UUID,
        setId: UUID,
        mappings: List<AccountMapping>,
        actorId: UUID,
    )

    /** The mappings of a set, in role order (the [AccountRole] declaration order). */
    fun findMappings(
        organisationId: UUID,
        setId: UUID,
    ): List<AccountMapping>

    /** The mapping set the posting behind [journalEntryId] named, in any state, or null. */
    fun findIdByJournal(
        organisationId: UUID,
        journalEntryId: UUID,
    ): UUID?

    /** Every `APPROVED` set of the tenant, in code order: the sets a posting may resolve by. */
    fun findApprovedSets(organisationId: UUID): List<AccountMappingSet>

    /** Whether the tenant holds a set with this id, in any state. */
    fun exists(
        organisationId: UUID,
        setId: UUID,
    ): Boolean

    /** Up to [limit] of the tenant's sets, optionally of one [status], in code order. */
    fun list(
        organisationId: UUID,
        status: AccountMappingSetStatus?,
        offset: Long,
        limit: Int,
    ): List<AccountMappingSet>

    /** How many of the tenant's sets there are, optionally of one [status]. */
    fun count(
        organisationId: UUID,
        status: AccountMappingSetStatus?,
    ): Long
}
