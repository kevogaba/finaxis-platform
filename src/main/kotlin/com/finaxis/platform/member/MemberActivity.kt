package com.finaxis.platform.member

import java.time.LocalDate
import java.util.UUID

/**
 * What a product knows of its members' own activity, for dormancy (ADR 0062, "Dormancy"). Each
 * product a member transacts with implements it; with none, nobody becomes dormant.
 *
 * Activity is the member's own act (a deposit, a repayment), never a posting the society or a job
 * makes on its own, such as interest or a charge.
 */
interface MemberActivity {
    /**
     * The day from which this product's history of [organisationId] is complete, or null when the
     * product does not run for the tenant (it is then not asked). Nobody becomes dormant until a
     * whole dormancy period has passed since the latest such day, so that a product that has just
     * started does not make every long-standing member dormant at once.
     */
    fun coversFrom(organisationId: UUID): LocalDate?

    /**
     * The business date of the latest activity of each of [memberIds] that has any since
     * [coversFrom]; a member with none is absent. At most 500 ids are asked at once.
     */
    fun lastActivity(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Map<UUID, LocalDate>
}
