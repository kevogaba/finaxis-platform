package com.finaxis.platform.architecture.fixtures.checkpointrule

import com.finaxis.platform.accounting.application.balances.LedgerMovementSource
import java.time.LocalDate
import java.util.UUID

/**
 * Non-compliant: a third class that asks for the earliest unprojected posting date, as a second
 * checkpoint rule would. `CheckpointRuleOnceRuleTests` must refuse it, which proves the rule bites.
 */
class ThirdCheckpointCaller(
    private val journal: LedgerMovementSource,
) {
    /** Places a checkpoint by its own arithmetic instead of through `ProjectionCheckpointRule`. */
    fun checkpointFor(
        organisationId: UUID,
        asOf: LocalDate,
    ): LocalDate? = journal.earliestPostingDateRecordedAfter(organisationId, asOf)?.minusDays(1)
}
