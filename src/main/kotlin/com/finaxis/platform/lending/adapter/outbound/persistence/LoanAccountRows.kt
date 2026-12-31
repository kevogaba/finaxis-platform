package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanAccountRecord
import com.finaxis.platform.jooq.tables.records.LoanBalanceRecord
import com.finaxis.platform.jooq.tables.records.LoanMovementRecord
import com.finaxis.platform.jooq.tables.records.LoanScheduleLineRecord
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.lending.application.accounts.AgreedLoan
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanDelinquency
import com.finaxis.platform.lending.application.accounts.LoanEarnings
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.application.accounts.LoanMovement
import com.finaxis.platform.lending.application.accounts.LoanPosition
import com.finaxis.platform.lending.domain.LoanMovementType
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanStatus
import com.finaxis.platform.lending.domain.RepaymentSource
import org.jooq.DSLContext
import org.jooq.Record2
import org.jooq.SelectOnConditionStep

/** Every loan with its balance; a caller adds the tenant and which. */
internal fun DSLContext.selectLoans():
    SelectOnConditionStep<Record2<LoanAccountRecord, LoanBalanceRecord>> =
    select(LOAN_ACCOUNT, LOAN_BALANCE)
        .from(LOAN_ACCOUNT)
        .join(LOAN_BALANCE)
        .on(LOAN_BALANCE.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
        .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(LOAN_ACCOUNT.ID))

/** The loan of a row with its balance. */
internal fun toLoanAccount(row: Record2<LoanAccountRecord, LoanBalanceRecord>): LoanAccount {
    val loan = row.value1()
    val balance = row.value2()
    return LoanAccount(
        id = checkNotNull(loan.id),
        organisationId = checkNotNull(loan.organisationId),
        loanNumber = checkNotNull(loan.loanNumber),
        memberId = checkNotNull(loan.memberId),
        branchId = checkNotNull(loan.branchId),
        applicationId = loan.loanApplicationId,
        productVersionId = checkNotNull(loan.loanProductVersionId),
        currencyCode = checkNotNull(loan.currencyCode),
        terms =
            AgreedLoan(
                annualRate = checkNotNull(loan.annualRate),
                approvedPrincipal = checkNotNull(loan.approvedPrincipal),
                instalments = checkNotNull(loan.instalments).toInt(),
                disbursedOn = checkNotNull(loan.disbursedOn),
                maturesOn = checkNotNull(loan.maturesOn),
                replacesLoanId = loan.replacesLoanId,
            ),
        scheduleVersion = checkNotNull(loan.scheduleVersion),
        status = LoanStatus.valueOf(checkNotNull(loan.status)),
        closedOn = loan.closedOn,
        position =
            LoanPosition(
                owed =
                    LoanParts(
                        principal = checkNotNull(balance.principalOutstanding),
                        interest = checkNotNull(balance.interestAccrued),
                        fees = checkNotNull(balance.feesDue),
                        penalty = checkNotNull(balance.penaltyDue),
                    ),
                scheduledPaid = checkNotNull(balance.scheduledPaid),
                scheduledPrincipalPaid = checkNotNull(balance.scheduledPrincipalPaid),
                principalDue = checkNotNull(balance.principalDue),
                interestDue = checkNotNull(balance.interestDue),
                pastDueSince = balance.pastDueSince,
                daysPastDue = checkNotNull(balance.daysPastDue),
                earnings = toEarnings(balance),
            ),
        rowVersion = checkNotNull(loan.rowVersion),
    )
}

private fun toEarnings(balance: LoanBalanceRecord) =
    LoanEarnings(
        accruedTo = balance.accruedTo,
        ahead = checkNotNull(balance.accruedAhead),
        feesChargedTo = balance.feesChargedTo,
        penalisedTo = balance.penalisedTo,
        suspendedFrom = balance.accrualSuspendedFrom,
        delinquency =
            balance.delinquentSince?.let {
                LoanDelinquency(
                    since = it,
                    owedThen = checkNotNull(balance.owedWhenDelinquent),
                    chargedSince = checkNotNull(balance.chargedSince),
                )
            },
    )

/** The movement of a row. */
internal fun toLoanMovement(row: LoanMovementRecord) =
    LoanMovement(
        id = checkNotNull(row.id),
        loanId = checkNotNull(row.loanAccountId),
        type = LoanMovementType.valueOf(checkNotNull(row.movementType)),
        parts =
            LoanParts(
                principal = checkNotNull(row.principal),
                interest = checkNotNull(row.interest),
                fees = checkNotNull(row.fees),
                penalty = checkNotNull(row.penalty),
            ),
        valueDate = checkNotNull(row.valueDate),
        sourceReference = checkNotNull(row.sourceReference),
        paidFrom = row.paidFrom?.let(RepaymentSource::valueOf),
        interestAdjustment = row.interestAdjustment,
        journalEntryId = checkNotNull(row.journalEntryId),
        reversesMovementId = row.reversesMovementId,
        clearsLoan = checkNotNull(row.clearsLoan),
        scheduleVersion = checkNotNull(row.scheduleVersion),
        madeScheduleVersion = row.madeScheduleVersion,
        recordedAt = checkNotNull(row.createdAt).toInstant(),
        recordedBy = row.createdBy,
    )

/** The instalment of a row. */
internal fun toInstalment(row: LoanScheduleLineRecord) =
    LoanInstalment(
        number = checkNotNull(row.instalmentNumber).toInt(),
        periodFrom = checkNotNull(row.periodFrom),
        dueOn = checkNotNull(row.dueOn),
        principalDue = checkNotNull(row.principalDue),
        interestDue = checkNotNull(row.interestDue),
        feesDue = checkNotNull(row.feesDue),
        interestEarned = checkNotNull(row.interestEarned),
    )
