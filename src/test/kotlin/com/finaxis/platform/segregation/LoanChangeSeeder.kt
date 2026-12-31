package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.LOAN_RESTRUCTURE
import org.jooq.DSLContext
import java.time.OffsetDateTime
import java.util.UUID

/** Plants the record of a new schedule for a loan (#615); any application of the tenant does. */
internal fun DSLContext.seedLoanChange(
    holder: ShareAccountSeeder.Holder,
    loan: UUID,
    application: UUID,
): UUID {
    val now = OffsetDateTime.now()
    return newRecord(LOAN_RESTRUCTURE)
        .apply {
            organisationId = holder.organisation
            loanAccountId = loan
            loanApplicationId = application
            kind = "RESCHEDULE"
            fromScheduleVersion = 1
            toScheduleVersion = 2
            daysPastDueBefore = 0
            appliedOn = holder.today
            appliedBy = holder.admin
            createdAt = now
            createdBy = holder.admin
            updatedAt = now
            updatedBy = holder.admin
            insert()
        }.id!!
}
