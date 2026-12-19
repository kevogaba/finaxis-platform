package com.finaxis.platform.regulatory.application.bindings

import com.finaxis.platform.regulatory.domain.OrganisationRegulatoryBinding
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * The port over `organisation_regulatory_binding` (#512, ADR 0060 W2, Q5). Every method is scoped
 * to one organisation: a binding id of another tenant reads as absent.
 *
 * Locking reads (`lock...`) and writes need an active transaction; the caller holds the locks until
 * it commits. Every update is conditional on the binding's `status` and `row_version` as read, so a
 * change made since the read writes nothing and returns `false`. The application role cannot
 * rewrite a binding's organisation, pack or requester, and nothing deletes a row (a pack change is
 * a successor or a withdraw-and-replace, ERD #512 decision D).
 *
 * A violated constraint is translated, by its name, into the refusal the service would have given:
 * a second pending request is `regulatory.binding_pending_exists`, and an overlapping window is
 * `regulatory.binding_dates_overlap` (the race backstop of the service's own checks).
 *
 * One port for the whole table: one insert, three locking reads, four lifecycle writes and two
 * unlocked reads (ten; the interface ceiling is eight). Splitting it would separate the conditional
 * updates from the rows they guard, so the ceiling is suppressed here, as on the store classes
 * JooqGlAccountStore and JooqManualJournalStore.
 */
@Suppress("TooManyFunctions")
interface OrganisationRegulatoryBindingStore {
    /**
     * Inserts a `PENDING_APPROVAL` binding of [packId] for [organisationId], requested by
     * [requestedBy] at [at], starting on [effectiveFrom] (null for a tenant draft). Returns the row
     * as written. Needs a transaction.
     */
    fun insertPending(
        organisationId: UUID,
        packId: UUID,
        requestedBy: UUID,
        effectiveFrom: LocalDate?,
        at: Instant,
    ): OrganisationRegulatoryBinding

    /** The organisation's pending binding, locked `FOR UPDATE`, or null. Needs a transaction. */
    fun lockPending(organisationId: UUID): OrganisationRegulatoryBinding?

    /** The binding [id] of [organisationId], locked `FOR UPDATE`, or null. Needs a transaction. */
    fun lockById(
        organisationId: UUID,
        id: UUID,
    ): OrganisationRegulatoryBinding?

    /**
     * The organisation's `ACTIVE` binding with no end, locked `FOR UPDATE`, or null. Needs a
     * transaction.
     */
    fun lockOpenActive(organisationId: UUID): OrganisationRegulatoryBinding?

    /**
     * Moves [binding] from `PENDING_APPROVAL` to `ACTIVE` from [effectiveFrom], approved by
     * [approvedBy] at [at]. Returns false when the row moved since it was read. Needs a
     * transaction.
     */
    fun activate(
        binding: OrganisationRegulatoryBinding,
        effectiveFrom: LocalDate,
        approvedBy: UUID,
        at: Instant,
    ): Boolean

    /**
     * Moves [binding] from `ACTIVE` to `ENDED` with [effectiveTo] (inclusive), by [actorId] at
     * [at]. Returns false when the row moved since it was read. Needs a transaction.
     */
    fun end(
        binding: OrganisationRegulatoryBinding,
        effectiveTo: LocalDate,
        actorId: UUID,
        at: Instant,
    ): Boolean

    /**
     * Moves [binding] from `PENDING_APPROVAL` to `REJECTED`, decided by [rejectedBy] at [at] with
     * [reason]. Returns false when the row moved since it was read. Needs a transaction.
     */
    fun reject(
        binding: OrganisationRegulatoryBinding,
        rejectedBy: UUID,
        reason: String,
        at: Instant,
    ): Boolean

    /**
     * Moves [binding] from `PENDING_APPROVAL` to `WITHDRAWN` by [actorId] at [at], with no checker.
     * Returns false when the row moved since it was read. Needs a transaction.
     */
    fun withdraw(
        binding: OrganisationRegulatoryBinding,
        actorId: UUID,
        at: Instant,
    ): Boolean

    /**
     * The organisation's pending binding, read without locking, or null. For an unlocked read only
     * (the tenant detail); a write path locks it with [lockPending].
     */
    fun findPending(organisationId: UUID): OrganisationRegulatoryBinding?

    /** Re-reads the binding [id] of [organisationId] without locking; null when none. */
    fun findById(
        organisationId: UUID,
        id: UUID,
    ): OrganisationRegulatoryBinding?
}
