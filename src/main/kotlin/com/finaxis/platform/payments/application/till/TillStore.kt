package com.finaxis.platform.payments.application.till

import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.domain.CashCount
import com.finaxis.platform.payments.domain.TillKind
import com.finaxis.platform.payments.domain.TillMovementOriginType
import com.finaxis.platform.payments.domain.TillMovementType
import com.finaxis.platform.payments.domain.TillSessionStatus
import com.finaxis.platform.payments.domain.TillStatus
import com.finaxis.platform.payments.domain.TillVarianceStatus
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A till or vault to create. */
data class NewTill(
    val branchId: UUID,
    val code: String,
    val name: String,
    val kind: TillKind,
    /** The most it should hold; a `TILL` always has one. */
    val cashLimit: BigDecimal?,
)

/** A teller's till or a branch's vault. */
data class Till(
    val id: UUID,
    val organisationId: UUID,
    val branchId: UUID,
    val code: String,
    val name: String,
    val kind: TillKind,
    val currencyCode: String,
    val cashLimit: BigDecimal?,
    /** Written by [TillCash] only. */
    val cashBalance: BigDecimal,
    val status: TillStatus,
    val rowVersion: Long,
) {
    /**
     * Whether it holds more than its limit. It then takes no further receipt until cash has gone
     * to the vault (ADR 0067 M10).
     */
    val overLimit: Boolean get() = cashLimit != null && cashBalance > cashLimit
}

/** What a session's cash was counted as. */
data class TillCount(
    /** The till's balance when it was counted. */
    val expected: BigDecimal,
    val counted: BigDecimal,
    val denominations: List<CashCount>,
    /** The excess or shortage; null when there is none. */
    val variance: TillVariance?,
)

/** An excess (positive) or a shortage (negative) of cash. */
data class TillVariance(
    val amount: BigDecimal,
    val status: TillVarianceStatus,
    val reason: String,
    /** Who approved it, and the journal that did; null while it waits. */
    val approval: TillVarianceApproval? = null,
)

/** The approval of an excess or shortage. */
data class TillVarianceApproval(
    val by: UUID,
    val at: Instant,
    val journalEntryId: UUID,
    /** Whether the person who holds the till approved it (ADR 0066). */
    val selfApproved: Boolean,
)

/** The latest reopening of a session. */
data class TillReopening(
    val by: UUID,
    val at: Instant,
    val reason: String,
)

/** One person's day at one till. */
data class TillSession(
    val id: UUID,
    val organisationId: UUID,
    val tillId: UUID,
    val tellerUserId: UUID,
    val businessDate: LocalDate,
    val status: TillSessionStatus,
    val openingBalance: BigDecimal,
    val openedAt: Instant,
    /** Null while it is `OPEN`. */
    val count: TillCount?,
    val reopening: TillReopening?,
    val closedAt: Instant?,
    val rowVersion: Long,
)

/** What a movement was made for: the record to open, and whose it is. */
data class TillMovementOrigin(
    val type: TillMovementOriginType,
    val id: UUID,
    /** The number of a receipt or payout; the others have none. */
    val number: String?,
    /** The member of a receipt or payout; null too while nobody knows whose the money is. */
    val memberId: UUID?,
)

/** How often a session's cash changed for one reason, and by how much in all. */
data class TillMovementTotal(
    val type: TillMovementType,
    val count: Int,
    /** Signed as the movements are. */
    val amount: BigDecimal,
)

/** One change of a till's cash and the journal it was posted with. */
data class TillMovement(
    val id: UUID,
    val tillId: UUID,
    val sessionId: UUID,
    val type: TillMovementType,
    val amount: BigDecimal,
    val businessDate: LocalDate,
    val sourceReference: String,
    val origin: TillMovementOrigin?,
    val journalEntryId: UUID,
    val createdBy: UUID?,
    val createdAt: Instant,
)

/** A movement to write. [amount] is signed as its [type] requires. */
data class NewTillMovement(
    val type: TillMovementType,
    val amount: BigDecimal,
    val businessDate: LocalDate,
    /** Names it for good, once for each till. */
    val sourceReference: String,
    val journalEntryId: UUID,
)

/** Which tills to list. */
data class TillFilter(
    val status: TillStatus? = null,
    val branchId: UUID? = null,
)

/** The tills of a tenant and their cash. */
interface TillStore {
    /** Inserts an empty till. A taken code or a second vault raises a duplicate-key exception. */
    fun insert(
        organisationId: UUID,
        till: NewTill,
        currencyCode: String,
        actorId: UUID,
    ): Till

    /** The till, or null. */
    fun find(
        organisationId: UUID,
        id: UUID,
    ): Till?

    /** The tills [ids] names, locked for update in ascending id. */
    fun lock(
        organisationId: UUID,
        ids: Set<UUID>,
    ): List<Till>

    /** A page by code, of [visibleBranchIds] or of every branch when null. */
    fun list(
        organisationId: UUID,
        filter: TillFilter,
        visibleBranchIds: Set<UUID>?,
        page: Int,
        size: Int,
    ): PaymentPage<Till>

    /** Changes the name and limit of the locked [till]. */
    fun update(
        till: Till,
        name: String,
        cashLimit: BigDecimal?,
        actorId: UUID,
    ): Till

    /** Closes the locked, empty [till] for good. */
    fun close(
        till: Till,
        actorId: UUID,
    ): Till

    /** Writes [movement] and the balance it leaves of the locked [till], which it returns. */
    fun move(
        till: Till,
        session: TillSession,
        movement: NewTillMovement,
        actorId: UUID,
    ): Till
}

/** The movements of a session, as its readers see them. */
interface TillMovementReader {
    /** The movements of [sessionId], in the order they were made, or [newestFirst]. */
    fun movements(
        organisationId: UUID,
        sessionId: UUID,
        newestFirst: Boolean,
        page: Int,
        size: Int,
    ): PaymentPage<TillMovement>

    /** What the movements of [sessionId] add up to, for each type it has. */
    fun totals(
        organisationId: UUID,
        sessionId: UUID,
    ): List<TillMovementTotal>
}

/** The sessions of the tenant's tills. */
@Suppress("TooManyFunctions") // One port for one table; each is one step of a session.
interface TillSessionStore {
    /** Opens a session. A second one that day, or on the till, raises a duplicate-key exception. */
    fun open(
        till: Till,
        tellerUserId: UUID,
        businessDate: LocalDate,
    ): TillSession

    /** The session, locked for update when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): TillSession?

    /**
     * The session [tellerUserId] still has to close, or else theirs of [businessDate]; null when
     * they have neither.
     */
    fun current(
        organisationId: UUID,
        tellerUserId: UUID,
        businessDate: LocalDate?,
    ): TillSession?

    /** The sessions of [tillIds] that are not closed, locked for update in ascending id. */
    fun lockLive(
        organisationId: UUID,
        tillIds: Set<UUID>,
    ): List<TillSession>

    /**
     * Whether [tillId] has a session that is not closed. It locks nothing: a session is locked
     * before its till, so who holds the till may not wait for one. Under the till's lock a `false`
     * stays true, because a session is opened under that lock.
     */
    fun hasLive(
        organisationId: UUID,
        tillId: UUID,
    ): Boolean

    /** A page of [tillId]'s sessions, latest first. */
    fun list(
        organisationId: UUID,
        tillId: UUID,
        page: Int,
        size: Int,
    ): PaymentPage<TillSession>

    /** Records what the locked [session] was counted as, which makes it `BALANCING`. */
    fun count(
        session: TillSession,
        count: TillCount,
        actorId: UUID,
    ): TillSession

    /** Settles the difference of the locked, counted [session] by [journalId]. */
    fun approveVariance(
        session: TillSession,
        journalId: UUID,
        actorId: UUID,
    ): TillSession

    /** Makes the settled difference of the locked, counted [session] wait again. */
    fun unsettle(
        session: TillSession,
        actorId: UUID,
    ): TillSession

    /** Drops the count of the locked [session], which makes it `OPEN` again. */
    fun resume(
        session: TillSession,
        actorId: UUID,
    ): TillSession

    /** Closes the locked, counted [session]. */
    fun close(
        session: TillSession,
        actorId: UUID,
    ): TillSession

    /** Opens the locked, closed [session] again for its teller. */
    fun reopen(
        session: TillSession,
        reason: String,
        actorId: UUID,
    ): TillSession
}
