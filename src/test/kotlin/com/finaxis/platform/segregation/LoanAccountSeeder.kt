package com.finaxis.platform.segregation

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_ACCRUAL_RUN
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_DISBURSEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/** Plants a loan that was paid out, as rows (#609): its payout names a journal of the tenant. */
internal class LoanAccountSeeder(
    private val dsl: DSLContext,
) {
    /** A loan of the holder's member with one instalment, one movement and a balance. */
    fun seed(
        holder: ShareAccountSeeder.Holder,
        version: UUID,
        application: UUID,
    ): Map<ResourceKind, UUID> {
        val now = OffsetDateTime.now()
        val loan =
            dsl.newRecord(LOAN_ACCOUNT).apply {
                organisationId = holder.organisation
                loanNumber = "L-${holder.marker}"
                memberId = holder.member
                branchId = holder.branch
                loanProductVersionId = version
                loanApplicationId = application
                currencyCode = "KES"
                annualRate = BigDecimal("12")
                approvedPrincipal = AMOUNT
                instalments = 1
                scheduleVersion = 1
                status = "ACTIVE"
                disbursedOn = holder.today
                maturesOn = holder.today.plusMonths(1)
                createdAt = now
                createdBy = holder.admin
                updatedAt = now
                updatedBy = holder.admin
                insert()
            }
        line(holder, loan.id!!, now)
        val movement = payout(holder, loan.id!!, now)
        balance(holder, loan.id!!, movement, now)
        accrual(holder, version, now)
        return mapOf(
            ResourceKind.LOAN to loan.id!!,
            ResourceKind.LOAN_MOVEMENT to movement,
            ResourceKind.GUARANTEE to dsl.seedGuarantee(holder, loan.id!!, application),
            ResourceKind.LOAN_WAIVER to dsl.seedLoanWaiver(holder, loan.id!!),
            ResourceKind.LOAN_DISBURSEMENT to disbursement(holder, loan.id!!, now),
        )
    }

    private fun disbursement(
        holder: ShareAccountSeeder.Holder,
        loan: UUID,
        now: OffsetDateTime,
    ): UUID =
        dsl
            .newRecord(LOAN_DISBURSEMENT)
            .apply {
                organisationId = holder.organisation
                loanAccountId = loan
                trancheNumber = 1
                grossAmount = AMOUNT
                chargesAmount = BigDecimal.ZERO
                clearedAmount = BigDecimal.ZERO
                netAmount = AMOUNT
                channel = "BANK"
                payoutId = uuidV7()
                status = "PAID"
                authorisedBy = holder.admin
                createdAt = now
                createdBy = holder.admin
                updatedAt = now
                updatedBy = holder.admin
                insert()
            }.id!!

    /** A day on which nothing was earned, so that nothing had to be posted. */
    private fun accrual(
        holder: ShareAccountSeeder.Holder,
        version: UUID,
        now: OffsetDateTime,
    ) {
        dsl.newRecord(LOAN_ACCRUAL_RUN).apply {
            organisationId = holder.organisation
            accruedOn = holder.today.minusDays(1)
            loanProductVersionId = version
            branchId = holder.branch
            status = "POSTED"
            loans = 0
            totalAccrued = BigDecimal.ZERO
            carriedIn = BigDecimal.ZERO
            carriedOut = BigDecimal.ZERO
            createdAt = now
            updatedAt = now
            insert()
        }
    }

    private fun line(
        holder: ShareAccountSeeder.Holder,
        loan: UUID,
        now: OffsetDateTime,
    ) {
        dsl.newRecord(LOAN_SCHEDULE_LINE).apply {
            organisationId = holder.organisation
            loanAccountId = loan
            scheduleVersion = 1
            instalmentNumber = 1
            periodFrom = holder.today
            dueOn = holder.today.plusMonths(1)
            principalDue = AMOUNT
            interestDue = BigDecimal.ONE
            feesDue = BigDecimal.ZERO
            interestEarned = BigDecimal.ONE
            createdAt = now
            createdBy = holder.admin
            insert()
        }
    }

    private fun payout(
        holder: ShareAccountSeeder.Holder,
        loan: UUID,
        now: OffsetDateTime,
    ): UUID =
        dsl
            .newRecord(LOAN_MOVEMENT)
            .apply {
                organisationId = holder.organisation
                loanAccountId = loan
                movementType = "DISBURSEMENT"
                principal = AMOUNT
                interest = BigDecimal.ZERO
                fees = BigDecimal.ZERO
                penalty = BigDecimal.ZERO
                valueDate = holder.today
                sourceReference = "seg"
                clearsLoan = false
                scheduleVersion = 1
                journalEntryId = holder.journal
                createdAt = now
                createdBy = holder.admin
                insert()
            }.id!!

    private fun balance(
        holder: ShareAccountSeeder.Holder,
        loan: UUID,
        movement: UUID,
        now: OffsetDateTime,
    ) {
        dsl.newRecord(LOAN_BALANCE).apply {
            organisationId = holder.organisation
            loanAccountId = loan
            principalOutstanding = AMOUNT
            interestAccrued = BigDecimal.ZERO
            feesDue = BigDecimal.ZERO
            penaltyDue = BigDecimal.ZERO
            scheduledPaid = BigDecimal.ZERO
            scheduledPrincipalPaid = BigDecimal.ZERO
            principalDue = BigDecimal.ZERO
            interestDue = BigDecimal.ZERO
            daysPastDue = 0
            lastMovementId = movement
            createdAt = now
            createdBy = holder.admin
            updatedAt = now
            updatedBy = holder.admin
            insert()
        }
    }

    private companion object {
        val AMOUNT: BigDecimal = BigDecimal("100")
    }
}
