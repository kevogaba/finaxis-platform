package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.LOAN_ADJUSTMENT
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/** Plants a PENDING request to waive a penalty of a loan (#614). */
internal fun DSLContext.seedLoanWaiver(
    holder: ShareAccountSeeder.Holder,
    loan: UUID,
): UUID {
    val now = OffsetDateTime.now()
    return newRecord(LOAN_ADJUSTMENT)
        .apply {
            organisationId = holder.organisation
            loanAccountId = loan
            kind = "PENALTY_WAIVER"
            amount = BigDecimal.ONE
            requestReason = "Segregation"
            status = "PENDING"
            proposedBy = holder.admin
            proposedAt = now
            createdAt = now
            createdBy = holder.admin
            updatedAt = now
            updatedBy = holder.admin
            insert()
        }.id!!
}
