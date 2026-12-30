package com.finaxis.platform.common.dayend

import java.time.LocalDate
import java.util.UUID

/**
 * Work a module does once a tenant's business date has moved past a day (#592, ADR 0068 N5), such
 * as working out the interest of that day. `lifecycle` queues one background job for each task
 * each time the date moves, after the move has committed, so a slow or failed task never holds
 * the date back and one task never waits for another.
 *
 * **A task is safe to run twice and catches up by itself.** The job is retried, two of them can
 * overlap, and the date may jump over days, so a task works out what is left to do up to the day
 * it is given instead of doing one day's work. It opens its own transactions, and does nothing
 * for a tenant that does not use the module.
 */
interface DayLeftTask {
    /** Names the task for good, in lower case with dashes: a waiting job finds it by its name. */
    val name: String

    /** Does the work of [organisationId] for every day up to and including [businessDate]. */
    fun dayLeft(
        organisationId: UUID,
        businessDate: LocalDate,
    )
}
