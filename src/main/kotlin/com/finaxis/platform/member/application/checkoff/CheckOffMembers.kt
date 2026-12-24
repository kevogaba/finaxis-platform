package com.finaxis.platform.member.application.checkoff

import java.time.LocalDate
import java.util.UUID

/** The largest page [CheckOffMembers] answers. */
const val MAX_CHECK_OFF_PAGE = 1000

/**
 * The read port of check-off (E4, SASRA 4.1.1.d): the admitted members employed on a date, by
 * employer or by check-off code, which several employers may share. It answers member ids only, in
 * ascending order, and never opens a payroll number. It asks no permission: the consumer's own
 * route does. A draft, exited, rejected or withdrawn member is never answered.
 */
interface CheckOffMembers {
    /**
     * Up to [limit] (1 to [MAX_CHECK_OFF_PAGE]) members of [organisationId] employed by
     * [employerId] on [on], with ids above [after].
     */
    fun byEmployer(
        organisationId: UUID,
        employerId: UUID,
        on: LocalDate,
        after: UUID?,
        limit: Int,
    ): List<UUID>

    /** As [byEmployer], for every employer whose approved check-off code is [checkOffCode]. */
    fun byCheckOffCode(
        organisationId: UUID,
        checkOffCode: String,
        on: LocalDate,
        after: UUID?,
        limit: Int,
    ): List<UUID>
}
