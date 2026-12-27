package com.finaxis.platform.payments.application.checkoff

import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.domain.CheckoffCycleStatus
import com.finaxis.platform.payments.domain.CheckoffFailure
import com.finaxis.platform.payments.domain.CheckoffLine
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A cycle to open. */
data class NewCheckoffCycle(
    val employerId: UUID,
    val period: LocalDate,
    val currencyCode: String,
)

/** The latest schedule that was asked for. */
data class CheckoffRequest(
    /** How often one was asked for. */
    val run: Int,
    val fileProfileId: UUID,
    /** The date whose obligations and staff it states. */
    val asOf: LocalDate,
    val requestedBy: UUID,
    /** Why it could not be built. */
    val failure: CheckoffFailure?,
)

/** A schedule that was built. */
data class CheckoffSchedule(
    val storedObjectId: UUID,
    /** SHA-256 of its lines, in hexadecimal. */
    val digest: String,
    /** The people in the file. */
    val lineCount: Int,
    /** The people left out of it. */
    val excludedCount: Int,
    val expectedAmount: BigDecimal,
    val scheduledAt: Instant,
)

/** A stored check-off cycle (`V118`). */
data class CheckoffCycle(
    val id: UUID,
    val organisationId: UUID,
    val employerId: UUID,
    val period: LocalDate,
    val currencyCode: String,
    val status: CheckoffCycleStatus,
    val request: CheckoffRequest?,
    val schedule: CheckoffSchedule?,
    val openedBy: UUID?,
    val openedAt: Instant,
    val closedAt: Instant?,
    val rowVersion: Long,
)

/** What a schedule comes to, with its file already stored. */
data class BuiltCheckoffSchedule(
    val storedObjectId: UUID,
    val lines: List<CheckoffLine>,
)

/** Which cycles a list shows; a null shows all. */
data class CheckoffFilter(
    val employerId: UUID? = null,
    val status: CheckoffCycleStatus? = null,
)

/** Stores the check-off cycles of a tenant and the lines of their schedules. */
interface CheckoffStore {
    /**
     * Inserts an `OPEN` cycle.
     *
     * @throws org.springframework.dao.DuplicateKeyException when the employer has one of the month
     */
    fun insert(
        organisationId: UUID,
        cycle: NewCheckoffCycle,
        actorId: UUID,
    ): CheckoffCycle

    /** One cycle of the tenant, held `FOR UPDATE` when [forUpdate]. */
    fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean = false,
    ): CheckoffCycle?

    /** A page of the tenant's cycles, the latest month first. */
    fun list(
        organisationId: UUID,
        filter: CheckoffFilter,
        page: Int,
        size: Int,
    ): PaymentPage<CheckoffCycle>

    /** Asks for the next schedule of the locked cycle and drops the one it had. */
    fun markBuilding(
        cycle: CheckoffCycle,
        fileProfileId: UUID,
        asOf: LocalDate,
        actorId: UUID,
    ): CheckoffCycle

    /** Keeps the schedule of the locked cycle's latest request, with its lines. */
    fun markScheduled(
        cycle: CheckoffCycle,
        built: BuiltCheckoffSchedule,
    ): CheckoffCycle

    /**
     * Opens the locked cycle again, whose schedule could not be built, and keeps who was
     * [excluded] from it and why.
     */
    fun markFailed(
        cycle: CheckoffCycle,
        failure: CheckoffFailure,
        excluded: List<CheckoffLine>,
    ): CheckoffCycle

    /** Moves the locked cycle to `REMITTED`, `RECONCILED` or, for good, `CLOSED`. */
    fun mark(
        cycle: CheckoffCycle,
        to: CheckoffCycleStatus,
        actorId: UUID,
    ): CheckoffCycle

    /**
     * A page of the lines of the cycle's schedule by member, of those left out, or not, when
     * [excluded] says so.
     */
    fun lines(
        cycle: CheckoffCycle,
        excluded: Boolean?,
        page: Int,
        size: Int,
    ): PaymentPage<CheckoffLine>
}
