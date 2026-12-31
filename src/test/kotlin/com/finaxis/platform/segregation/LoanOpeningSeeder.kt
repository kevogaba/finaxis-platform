package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.LOAN_OPENING_LINE
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/** Plants an old loan of the holder's member in the tenant's opening batch, as a row (#618). */
internal fun DSLContext.seedLoanOpening(
    holder: ShareAccountSeeder.Holder,
    product: UUID,
) {
    val now = OffsetDateTime.now()
    newRecord(LOAN_OPENING_LINE).apply {
        organisationId = holder.organisation
        openingBalanceBatchId = holder.openingBatch
        memberId = holder.member
        branchId = holder.branch
        loanProductId = product
        legacyNumber = "${holder.marker}-OLD"
        disbursedOn = holder.today.minusYears(1)
        originalPrincipal = BigDecimal("100")
        principal = BigDecimal("50")
        accruedInterest = BigDecimal.ONE
        feesDue = BigDecimal.ZERO
        penaltyDue = BigDecimal.ZERO
        principalOverdue = BigDecimal.ZERO
        interestOverdue = BigDecimal.ZERO
        annualRate = BigDecimal("12")
        instalmentsLeft = 1
        nextDueOn = holder.today.plusYears(1)
        timesRestructured = 0
        pledgedAmount = BigDecimal.ZERO
        createdAt = now
        createdBy = holder.admin
        updatedAt = now
        updatedBy = holder.admin
        insert()
    }
}
