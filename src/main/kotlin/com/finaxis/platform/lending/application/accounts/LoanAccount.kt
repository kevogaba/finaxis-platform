package com.finaxis.platform.lending.application.accounts

import com.finaxis.platform.lending.SecuredCredit
import com.finaxis.platform.lending.application.CreatedRecord
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.domain.LoanChange
import com.finaxis.platform.lending.domain.LoanMovementType
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanStatus
import com.finaxis.platform.lending.domain.RepaymentSource
import com.finaxis.platform.lending.domain.RunningLoans
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** A loan with what is owed on it (`loan_account` and `loan_balance`). */
data class LoanAccount(
    override val id: UUID,
    override val organisationId: UUID,
    val loanNumber: String,
    val memberId: UUID,
    /** Where its application was made; it never changes, and every posting of the loan is there. */
    val branchId: UUID,
    /** Null for a loan the society brought in with its opening balances. */
    val applicationId: UUID?,
    val productVersionId: UUID,
    val currencyCode: String,
    val terms: AgreedLoan,
    val scheduleVersion: Int,
    val status: LoanStatus,
    val closedOn: LocalDate?,
    val position: LoanPosition,
    val rowVersion: Long,
) : CreatedRecord {
    override val resourceType = "LOAN_ACCOUNT"

    /** What its security stands for. */
    val credit: SecuredCredit get() = SecuredCredit(organisationId, applicationId, id)

    override fun auditFacts(): Map<String, Any> =
        mapOf(
            "loanNumber" to loanNumber,
            "memberId" to memberId.toString(),
            "branchId" to branchId.toString(),
            "productVersionId" to productVersionId.toString(),
        )

    override fun toString(): String = "LoanAccount(id=$id, status=$status)"
}

/** What was agreed when a loan was granted. */
data class AgreedLoan(
    val annualRate: BigDecimal,
    val approvedPrincipal: BigDecimal,
    val instalments: Int,
    /** The day of the first payout. */
    val disbursedOn: LocalDate,
    /** The day the last instalment is due. */
    val maturesOn: LocalDate,
    /** The loan that this one cleared. */
    val replacesLoanId: UUID?,
) {
    override fun toString(): String = "AgreedLoan(maturesOn=$maturesOn)"
}

/** What is owed on a loan, and how late it is. */
data class LoanPosition(
    val owed: LoanParts,
    /** What was paid of the principal and interest of the running schedule. */
    val scheduledPaid: BigDecimal,
    /** Of that, the principal. */
    val scheduledPrincipalPaid: BigDecimal,
    /** Of what is owed, the principal and interest that are due by now. */
    val principalDue: BigDecimal,
    val interestDue: BigDecimal,
    /** The due date of the oldest instalment that is not paid. */
    val pastDueSince: LocalDate?,
    val daysPastDue: Int,
    /** How far its interest and its charges are. */
    val earnings: LoanEarnings = LoanEarnings(),
) {
    override fun toString(): String = "LoanPosition(daysPastDue=$daysPastDue)"
}

/** One instalment of a loan (`loan_schedule_line`). */
data class LoanInstalment(
    val number: Int,
    val periodFrom: LocalDate,
    val dueOn: LocalDate,
    val principalDue: BigDecimal,
    val interestDue: BigDecimal,
    val feesDue: BigDecimal,
    /** What the period earns: not the same in interest grace, and just after it. */
    val interestEarned: BigDecimal,
) {
    override fun toString(): String = "LoanInstalment(number=$number)"
}

/** A loan to open, with nothing owed on it yet. */
data class NewLoanAccount(
    val organisationId: UUID,
    val loanNumber: String,
    val memberId: UUID,
    val branchId: UUID,
    val applicationId: UUID?,
    val productVersionId: UUID,
    val currencyCode: String,
    val terms: AgreedLoan,
    /** The instalments of its first schedule. */
    val schedule: List<LoanInstalment>,
    val openedBy: UUID,
) {
    override fun toString(): String = "NewLoanAccount(productVersionId=$productVersionId)"
}

/** One thing that happened to a loan (`loan_movement`). */
data class LoanMovement(
    val id: UUID,
    val loanId: UUID,
    val type: LoanMovementType,
    val parts: LoanParts,
    val valueDate: LocalDate,
    val sourceReference: String,
    val paidFrom: RepaymentSource?,
    /** What it took from or gave to the accrued interest beside [LoanParts.interest]. */
    val interestAdjustment: BigDecimal?,
    val journalEntryId: UUID,
    val reversesMovementId: UUID?,
    /** Whether it left nothing owed, and so closed the loan. */
    val clearsLoan: Boolean,
    /** The schedule that ran when it happened. */
    val scheduleVersion: Int,
    /** The schedule that an early repayment gave the loan. */
    val madeScheduleVersion: Int?,
    val recordedAt: Instant,
    val recordedBy: UUID?,
) {
    /** What it did to the balance. */
    val effect: LoanParts get() = parts + LoanParts(interest = interestAdjustment.orZero())

    override fun toString(): String = "LoanMovement(id=$id, type=$type)"
}

/** A movement to record with the journal that posted it. */
data class NewLoanMovement(
    val type: LoanMovementType,
    val parts: LoanParts,
    val valueDate: LocalDate,
    val sourceReference: String,
    val journalEntryId: UUID,
    val actorId: UUID,
    val paidFrom: RepaymentSource? = null,
    val interestAdjustment: BigDecimal? = null,
    val reversesMovementId: UUID? = null,
    /** What it settles of the running schedule; negative when it undoes a settlement. */
    val settles: ScheduleSettlement = ScheduleSettlement(),
    val clearsLoan: Boolean = false,
    val madeScheduleVersion: Int? = null,
) {
    /** What it does to the balance. */
    val effect: LoanParts get() = parts + LoanParts(interest = interestAdjustment.orZero())

    override fun toString(): String = "NewLoanMovement(type=$type)"
}

/** What was settled of a schedule's principal and interest, repaid or waived (ADR 0069 N10). */
data class ScheduleSettlement(
    val principal: BigDecimal = BigDecimal.ZERO,
    val interest: BigDecimal = BigDecimal.ZERO,
) {
    override fun toString(): String = "ScheduleSettlement([redacted])"
}

private fun BigDecimal?.orZero(): BigDecimal = this ?: BigDecimal.ZERO

/** Which loans a list shows. */
data class LoanFilter(
    val status: LoanStatus? = null,
    val memberId: UUID? = null,
    val branchId: UUID? = null,
    /** Only those with an instalment that is late. */
    val late: Boolean = false,
    /** The loan of this number, in whatever case it is typed. */
    val loanNumber: String? = null,
    val productId: UUID? = null,
    val applicationId: UUID? = null,
    /** Only those at least, and at most, so many days late. */
    val daysLateFrom: Int? = null,
    val daysLateTo: Int? = null,
)

/**
 * The writes of `loan_account`, `loan_movement` and `loan_balance`, always within one tenant and
 * inside the caller's posting transaction. [LoanMovementService] and [LoanUpkeep] are their
 * callers.
 */
interface LoanPositionStore {
    /** Locks the balance of a loan `FOR UPDATE` and reads the loan; null when there is none. */
    fun lock(
        organisationId: UUID,
        loanId: UUID,
    ): LoanAccount?

    /** The loan of an application whose payout still stands, locked, or null. */
    fun lockOfApplication(
        organisationId: UUID,
        applicationId: UUID,
    ): LoanAccount?

    /**
     * The highest counter that follows [stem] in the number of a loan, or zero. The caller holds
     * the member, so two loans never get the same. A loan of the old books, whoever's it is, may
     * have such a number too.
     */
    fun lastNumbered(
        organisationId: UUID,
        stem: String,
    ): Int

    /** Inserts the loan, its first schedule and an empty balance. */
    fun open(loan: NewLoanAccount): LoanAccount

    /** The movement of [loan] with this reference, or null. */
    fun movementBySource(
        loan: LoanAccount,
        sourceReference: String,
    ): LoanMovement?

    /** Appends [movement] and applies it to the balance the caller holds. */
    fun apply(
        loan: LoanAccount,
        movement: NewLoanMovement,
    ): LoanMovement

    /**
     * Gives [loan], whose balance the caller holds, [schedule] as its schedule [version], of which
     * nothing is due or paid yet.
     */
    fun reschedule(
        loan: LoanAccount,
        version: Int,
        schedule: List<LoanInstalment>,
        actorId: UUID,
    ): LoanAccount

    /** Cancels [loan], whose balance the caller holds. */
    fun cancel(
        loan: LoanAccount,
        on: LocalDate,
        actorId: UUID,
    )
}

/**
 * How far a loan is, always inside the caller's posting transaction with the loan's balance held.
 * [LoanProgress] is its one caller.
 */
interface LoanProgressStore {
    /** The number of the next schedule: one more than any that [loan] ever had. */
    fun nextScheduleVersion(loan: LoanAccount): Int

    /** The principal that repayments of [loan] paid, without those that were undone. */
    fun repaidPrincipal(loan: LoanAccount): BigDecimal

    /** Whether a repayment or waiver under the schedule [version] of [loan] still stands. */
    fun isSettledUnder(
        loan: LoanAccount,
        version: Int,
    ): Boolean

    /** Runs the earlier schedule [version] of [loan] again, with what was settled under it. */
    fun returnTo(
        loan: LoanAccount,
        version: Int,
        actorId: UUID,
    )

    /** Closes [loan] on [on]. */
    fun close(
        loan: LoanAccount,
        on: LocalDate,
        actorId: UUID,
    )

    /** Runs the closed [loan] again; it earns nothing for the days up to [accruedTo]. */
    fun reopen(
        loan: LoanAccount,
        accruedTo: LocalDate,
        actorId: UUID,
    )

    /** Keeps what is due on [loan] and how late it is. */
    fun keepDue(
        loan: LoanAccount,
        due: LoanDue,
        actorId: UUID,
    )
}

/** The reads of loans, always within one tenant. */
interface LoanAccountStore {
    /** One loan, or null when the tenant has none of [id]. */
    fun find(
        organisationId: UUID,
        id: UUID,
    ): LoanAccount?

    /** A page of loans, the newest first, of [branches] only unless it is null. */
    fun list(
        organisationId: UUID,
        filter: LoanFilter,
        branches: Set<UUID>?,
        page: Int,
        size: Int,
    ): LendingPage<LoanAccount>

    /** A page of the instalments of the running schedule, in order. */
    fun schedule(
        loan: LoanAccount,
        page: Int,
        size: Int,
    ): LendingPage<LoanInstalment>

    /** A page of what happened to a loan, the newest first. */
    fun movements(
        loan: LoanAccount,
        page: Int,
        size: Int,
    ): LendingPage<LoanMovement>

    /**
     * The movements of [loan] whose reference is [stem], or that and a colon with more, the first
     * one first.
     */
    fun movementsNamed(
        loan: LoanAccount,
        stem: String,
    ): List<LoanMovement>

    /**
     * The loans the member still has; [productVersionId] names the product asked for. The loan of
     * [except] is about to be replaced and does not count, except that being late on it still
     * does unless it only gets another schedule.
     */
    fun running(
        organisationId: UUID,
        memberId: UUID,
        productVersionId: UUID,
        today: LocalDate,
        except: LoanChange? = null,
    ): RunningLoans

    /** The repayment that [journalEntryId] posted, or null. */
    fun repaymentBy(
        organisationId: UUID,
        journalEntryId: UUID,
    ): LoanMovement?

    /** The product versions that loans still run under. */
    fun runningVersions(organisationId: UUID): Set<UUID>
}

/** More instalments than any product may have. */
private const val EVERY_INSTALMENT = 1000

/** The whole running schedule of [loan], in order. */
fun LoanAccountStore.runningSchedule(loan: LoanAccount): List<LoanInstalment> =
    schedule(loan, 0, EVERY_INSTALMENT).items

/** Whether something of this loan is due by [today] under its [schedule] and not paid. */
fun LoanAccount.isOverdue(
    schedule: List<LoanInstalment>,
    today: LocalDate,
): Boolean =
    LoanDues
        .on(this, schedule, today)
        .parts.total
        .signum() > 0
