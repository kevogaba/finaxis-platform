package com.finaxis.platform.common.dayend

import java.time.LocalDate
import java.util.UUID

/**
 * A module's own checks of whether a business day may end (#582, ADR 0067 M14). `lifecycle` asks
 * every implementation before close of business starts and before the date moves, under the lock of
 * the business-date row.
 *
 * **Every act that can make a blocking check fail takes that row `FOR SHARE` and needs an `OPEN`
 * day**, or it could slip in after the check. An implementation reads the current state, takes no
 * lock, and answers "nothing open" for a tenant that does not use the module.
 */
interface DayEndChecks {
    /** What is open for [organisationId] at the end of [businessDate], in a fixed order. */
    fun of(
        organisationId: UUID,
        businessDate: LocalDate,
    ): List<DayEndCheck>
}

/**
 * One check and what it found.
 *
 * @property code a stable machine-readable name, unique across the modules.
 * @property blocking whether something open stops the day; otherwise it only warns.
 * @property open how many items are open; zero passes.
 * @property detail what a person reads; never an id, a name or an amount.
 */
data class DayEndCheck(
    val code: String,
    val blocking: Boolean,
    val open: Long,
    val detail: String,
) {
    init {
        require(open >= 0) { "A check cannot find fewer than no items: $code" }
    }
}
