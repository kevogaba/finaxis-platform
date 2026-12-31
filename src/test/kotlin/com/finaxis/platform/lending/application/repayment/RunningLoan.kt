package com.finaxis.platform.lending.application.repayment

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lending.application.accounts.AgreedLoan
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.application.accounts.LoanPosition
import com.finaxis.platform.lending.application.payout.LoanSchedules
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanQuoteTests
import com.finaxis.platform.lending.domain.LoanQuotes
import com.finaxis.platform.lending.domain.LoanStatus
import com.finaxis.platform.lending.domain.LoanTerms
import com.finaxis.platform.lending.domain.QuoteRequest
import java.math.BigDecimal
import java.time.LocalDate

/** Loans of 60,000 over twelve months at 12 %, paid out on [START], without a database. */
internal object RunningLoan {
    /** The day it was paid out. */
    val START: LocalDate = LocalDate.of(2027, 1, 15)

    /** What it is of. */
    val PRINCIPAL = BigDecimal("60000")

    /** The schedule it started with. */
    fun schedule(terms: LoanTerms = LoanQuoteTests.TERMS): List<LoanInstalment> {
        val quote =
            checkNotNull(LoanQuotes.of(terms, QuoteRequest(PRINCIPAL, INSTALMENTS, START), KES))
        return checkNotNull(LoanSchedules.first(terms, quote, PRINCIPAL, KES))
    }

    /** The loan with [owed] on it, after [principalPaid] and [interestPaid]. */
    fun loan(
        owed: LoanParts,
        principalPaid: String = "0",
        interestPaid: String = "0",
    ): LoanAccount {
        val principal = BigDecimal(principalPaid)
        return LoanAccount(
            id = uuidV7(),
            organisationId = uuidV7(),
            loanNumber = "L-1-DEV-1",
            memberId = uuidV7(),
            branchId = uuidV7(),
            applicationId = null,
            productVersionId = uuidV7(),
            currencyCode = KES,
            terms =
                AgreedLoan(
                    annualRate = BigDecimal(ANNUAL_RATE),
                    approvedPrincipal = PRINCIPAL,
                    instalments = INSTALMENTS,
                    disbursedOn = START,
                    maturesOn = START.plusMonths(INSTALMENTS.toLong()),
                    replacesLoanId = null,
                ),
            scheduleVersion = 1,
            status = LoanStatus.ACTIVE,
            closedOn = null,
            position =
                LoanPosition(
                    owed = owed,
                    scheduledPaid = principal + BigDecimal(interestPaid),
                    scheduledPrincipalPaid = principal,
                    principalDue = BigDecimal.ZERO,
                    interestDue = BigDecimal.ZERO,
                    pastDueSince = null,
                    daysPastDue = 0,
                ),
            rowVersion = 0,
        )
    }

    /** Parts of a debt, from decimal strings. */
    fun parts(
        principal: String,
        interest: String = "0",
        fees: String = "0",
        penalty: String = "0",
    ) = LoanParts(
        BigDecimal(principal),
        BigDecimal(interest),
        BigDecimal(fees),
        BigDecimal(penalty),
    )

    private const val KES = "KES"
    private const val INSTALMENTS = 12
    private const val ANNUAL_RATE = 12
}
