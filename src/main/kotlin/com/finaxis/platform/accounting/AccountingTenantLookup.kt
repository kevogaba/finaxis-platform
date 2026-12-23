package com.finaxis.platform.accounting

import java.util.UUID

/**
 * Accounting-owned read port for the tenant and branch facts accounting validates before accepting
 * a posting, implemented by the lifecycle module which owns organisation and branch lifecycle
 * state.
 *
 * Deliberately boolean-only: accounting never sees lifecycle state enums, so a new lifecycle state
 * cannot silently change accounting behaviour.
 */
interface AccountingTenantLookup {
    /** Returns whether the organisation is in a state that permits financial activity. */
    fun isOrganisationPostable(organisationId: UUID): Boolean

    /** Returns whether [branchId] exists within [organisationId] and permits financial activity. */
    fun isBranchPostable(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean

    /**
     * The same answer as [isBranchPostable], read under a shared lock on the branch row, for the
     * one caller that commits a journal into the branch: `PostingEngine.postNew` (#357).
     *
     * A locking read for the reason [functionalCurrencyForPosting] is one. The posting path runs
     * at `SERIALIZABLE`, so a plain read answers from the snapshot the posting pinned at its first
     * statement, and a suspension or closure committed after that pin is invisible to it - one
     * rw-dependency edge, no cycle, nothing for SSI to abort - and the journal commits into a
     * branch that was no longer postable when it committed. A read that locks either answers from
     * a row this transaction holds, and makes a later suspension wait for the posting, or fails
     * with a serialization error when the row changed after the snapshot, and the retry reads the
     * new state. This is the fifth real-time gate of ADR 0026.
     *
     * Requires an active transaction; the lock is held to its end. A replay never takes it.
     */
    fun isBranchPostableForPosting(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean

    /**
     * Returns whether [branchId] is a branch of [organisationId] at all, whatever its state.
     *
     * Existence, deliberately not postability. Reconciliation is historical: a branch closed last
     * year is a legitimate subject of a proof of a date on which it was open, so reusing
     * [isBranchPostable] there would refuse a question the ledger can answer. A scope naming a
     * branch that does not exist is a different thing entirely and is refused before either side
     * of a proof is read, rather than surfacing as a foreign-key violation on the evidence insert.
     */
    fun branchBelongsTo(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean

    /**
     * The members of [branchIds] that are branches of [organisationId] (#520). An adapter answers
     * it in one read; this default asks [branchBelongsTo] once per id, for a fake that needs no
     * more.
     */
    fun branchIdsWithin(
        organisationId: UUID,
        branchIds: Set<UUID>,
    ): Set<UUID> = branchIds.filterTo(HashSet()) { branchBelongsTo(organisationId, it) }

    /**
     * Returns the organisation's functional currency - `organisation.base_currency_code` - or null
     * when the organisation does not exist.
     *
     * The column, not the `base_currency` tenant setting, which is a read-only mirror of it. The
     * column is written only at draft creation and by a draft-only amendment, and a journal can be
     * posted only by an `ACTIVE` organisation, so once a journal can exist the column can no longer
     * change.
     *
     * Non-locking, and its answer may be stale by the time the caller acts on it. Never use it to
     * decide the currency a posting is denominated in once that posting holds the tenant-currency
     * lock: that decision is [functionalCurrencyForPosting]'s, and it answers from a row the
     * posting transaction holds. This one is for read-side queries and for the pre-claim read the
     * idempotency fingerprint is computed from, which must not lock.
     */
    fun functionalCurrencyOf(organisationId: UUID): String?

    /**
     * The same value, read under a shared lock on the organisation row, for the one caller that
     * decides a journal's currency: `PostingEngine.postNew`, after the tenant-currency lock.
     *
     * A locking read, because nothing weaker closes the window. The posting reads the currency
     * *before* its idempotency claim - the fingerprint is computed from it, and that read cannot
     * lock, because a replay is answered from the claim and a replay deliberately takes no locks
     * at all. A `base_currency` change committing between that read and the lock is therefore
     * invisible to any plain re-read: the posting path runs at `SERIALIZABLE`, where both reads
     * come from one snapshot and so always agree. Measured on the pinned PostgreSQL, the tenant's
     * first journal then commits in the superseded currency.
     *
     * Rejected alternatives, both measured rather than reasoned about. The tenant-currency
     * advisory lock does not close it: it does not participate in MVCC, so there is no re-read to
     * correct the second value and no serialization failure to abort on. Hoisting that lock above
     * the pre-claim read does not close it either - the snapshot was already fixed by work the
     * transaction had done before the lock, and waiting on a lock is precisely what guarantees a
     * stale snapshot. Making [functionalCurrencyOf] itself locking would close it and cost far
     * more than it is worth: it would hold the organisation row for every read-side caller, and
     * for the whole of every replay, which is the one path that must take no locks.
     *
     * What this read guarantees is *not* that the caller sees the new value. At `SERIALIZABLE` a
     * concurrent committed change makes this read fail rather than answer, the transaction aborts,
     * and the retry re-reads at a fresh snapshot and fingerprints against the currency that won.
     * The application layer does not get to know that the mechanism is a PostgreSQL row lock, only
     * that this read either answers from a row this transaction holds or fails.
     *
     * Requires an active transaction; the lock is held to its end.
     */
    fun functionalCurrencyForPosting(organisationId: UUID): String?

    /**
     * The branch ids of [organisationId] named by [codes], keyed by code, in one read (#520). A
     * code that names no branch of the tenant is absent. Existence only, as [branchBelongsTo]:
     * a branch's state is the posting path's question, not the batch's.
     */
    fun branchIdsByCode(
        organisationId: UUID,
        codes: Set<String>,
    ): Map<String, UUID>
}
