package com.finaxis.platform.lending.application.change

import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.domain.LoanApplicationKind
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Which schedule of a loan took the place of which. */
data class ScheduleChange(
    val from: Int,
    val to: Int,
)

/** A decided new schedule to record. */
data class NewLoanRestructure(
    val applicationId: UUID,
    val kind: LoanApplicationKind,
    val versions: ScheduleChange,
    /** How late the loan was, which the new schedule does away with. */
    val daysPastDueBefore: Int,
    /** What added the arrears to the principal; null when nothing was added. */
    val capitalisedMovementId: UUID?,
    val appliedOn: LocalDate,
    val appliedBy: UUID,
)

/** A schedule of a running loan that was replaced by a decision (`V146`). It never changes. */
data class LoanRestructure(
    val id: UUID,
    val loanId: UUID,
    val applicationId: UUID,
    val kind: LoanApplicationKind,
    val versions: ScheduleChange,
    val daysPastDueBefore: Int,
    val capitalisedMovementId: UUID?,
    val appliedOn: LocalDate,
    val appliedBy: UUID,
    val createdAt: Instant,
)

/** `loan_restructure`, always within one tenant. */
interface LoanRestructureStore {
    /** Records that [loan] got another schedule. */
    fun insert(
        loan: LoanAccount,
        new: NewLoanRestructure,
    ): LoanRestructure

    /** A page of those of [loan], the newest first. */
    fun list(
        loan: LoanAccount,
        page: Int,
        size: Int,
    ): LendingPage<LoanRestructure>

    /** How many each of [loanIds] has; one that has none is left out. */
    fun countsOf(
        organisationId: UUID,
        loanIds: Collection<UUID>,
    ): Map<UUID, Int>
}
