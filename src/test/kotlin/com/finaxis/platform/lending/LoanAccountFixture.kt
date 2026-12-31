package com.finaxis.platform.lending

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.LoanProductVersionRecord
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.lending.LendingFixture.Tenant
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.application.accounts.AgreedLoan
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.LoanInstalment
import com.finaxis.platform.lending.application.accounts.LoanMovement
import com.finaxis.platform.lending.application.accounts.LoanMovementService
import com.finaxis.platform.lending.application.accounts.MoveLoanCommand
import com.finaxis.platform.lending.application.accounts.OpenLoanCommand
import com.finaxis.platform.lending.domain.LoanMovementType
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.domain.RepaymentSource
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A society with running loans (#609): what [LoanApplicationFixture] gives it, open books, and
 * loans whose movements are posted as the module's own acts post them.
 */
internal class LoanAccountFixture(
    private val context: ApplicationContext,
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    val applications = LoanApplicationFixture(context, dsl, database)
    val lending = applications.lending
    private val journals = JournalSchemaFixture(dsl)

    /** An office whose periods around the business date are open, under a pack that says [law]. */
    fun office(
        law: Map<String, String> = emptyMap(),
        change: LoanProductVersionRecord.() -> Unit = {},
    ): Office = applications.office(law = law, change = change).also { openBooks(it.tenant) }

    /** A loan of 12,000 in twelve instalments to [member], with nothing posted on it. */
    fun open(
        at: Office,
        member: UUID = lending.member(at.tenant),
        application: UUID? = null,
        branch: UUID = at.tenant.branch,
    ): LoanAccount = posting(at, branch) { opened(at, member, application, branch) }

    /** What [open] does, inside a posting transaction of the caller. */
    fun opened(
        at: Office,
        member: UUID,
        application: UUID? = null,
        branch: UUID = at.tenant.branch,
    ): LoanAccount {
        val today = at.tenant.today
        val schedule =
            (1..INSTALMENTS).map {
                LoanInstalment(
                    number = it,
                    periodFrom = today.plusMonths(it - 1L),
                    dueOn = today.plusMonths(it.toLong()),
                    principalDue = BigDecimal("1000"),
                    interestDue = BigDecimal("120"),
                    feesDue = BigDecimal.ZERO,
                    interestEarned = BigDecimal("120"),
                )
            }
        val terms =
            AgreedLoan(
                annualRate = BigDecimal("12"),
                approvedPrincipal = PRINCIPAL,
                instalments = INSTALMENTS,
                disbursedOn = today,
                maturesOn = schedule.last().dueOn,
                replacesLoanId = null,
            )
        return bean<LoanMovementService>().open(
            OpenLoanCommand(
                organisationId = at.tenant.id,
                actorId = at.captor,
                memberId = member,
                branchId = branch,
                applicationId = application,
                productVersionId = at.version,
                terms = terms,
                schedule = schedule,
            ),
        )
    }

    /** A loan of [member] whose 12,000 were paid out. */
    fun paidOut(
        at: Office,
        member: UUID = lending.member(at.tenant),
        branch: UUID = at.tenant.branch,
    ): LoanAccount {
        val loan = open(at, member, branch = branch)
        move(at, loan, LoanPostingEvent.LOAN_PAID_OUT, LoanParts(principal = PRINCIPAL))
        return loan
    }

    /** Posts [event] on [loan] in a posting transaction of its own. */
    fun move(
        at: Office,
        loan: LoanAccount,
        event: LoanPostingEvent,
        parts: LoanParts,
        reference: String = "test-${uuidV7()}",
    ): LoanMovement =
        posting(at, loan.branchId) {
            bean<LoanMovementService>().move(command(at, loan, event, parts, reference))
        }

    /** The command that [move] carries out. */
    fun command(
        at: Office,
        loan: LoanAccount,
        event: LoanPostingEvent,
        parts: LoanParts,
        reference: String,
    ) = MoveLoanCommand(
        organisationId = at.tenant.id,
        actorId = at.captor,
        loanId = loan.id,
        event = event,
        parts = parts,
        reference = reference,
        paidFrom =
            RepaymentSource.RECEIPT.takeIf { event.movement == LoanMovementType.REPAYMENT },
    )

    /** Adds a charge of [amount] to [loan]. */
    fun owe(
        at: Office,
        loan: LoanAccount,
        amount: String,
    ): LoanMovement =
        move(at, loan, LoanPostingEvent.LOAN_CHARGE_DUE, LoanParts(fees = BigDecimal(amount)))

    /** Gives [loan] the accrued interest [amount], which no daily run has counted yet. */
    fun earn(
        loan: LoanAccount,
        amount: String,
    ) {
        dsl
            .update(LOAN_BALANCE)
            .set(LOAN_BALANCE.INTEREST_ACCRUED, BigDecimal(amount))
            .set(LOAN_BALANCE.ACCRUED_AHEAD, BigDecimal(amount))
            .where(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))
            .execute()
    }

    /** Makes [date] the business date of [at]. */
    fun moveTo(
        at: Office,
        date: LocalDate,
    ) {
        dsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(at.tenant.id))
            .execute()
    }

    /** Undoes the movement [reference] of [loan] as [person]. */
    fun reverse(
        at: Office,
        loan: LoanAccount,
        reference: String,
        person: UUID,
    ): LoanMovement =
        posting(at, loan.branchId, person) {
            bean<LoanMovementService>().reverse(at.tenant.id, person, loan.id, reference)
        }

    /** Runs [block] in a posting transaction of [person] in [branch], as a request would. */
    fun <T : Any> posting(
        at: Office,
        branch: UUID = at.tenant.branch,
        person: UUID = at.captor,
        block: () -> T,
    ): T =
        asOfficer(at, branch, person) {
            bean<PostingTransactionBoundary>().execute("lending test", block)
        }

    /** Runs [block] as a request of [person] in [branch], which the ledger checks. */
    fun <T> asOfficer(
        at: Office,
        branch: UUID = at.tenant.branch,
        person: UUID = at.captor,
        block: () -> T,
    ): T =
        RequestContexts.with(
            RequestContext(
                tenant = TenantContext(at.tenant.id),
                branch = BranchContext(branch),
                actor = ActorContext(person, null, null, null),
            ),
        ) { withRequestContext { block() } }

    /** The fiscal periods from the last month to three months on, open, and the counter. */
    fun openBooks(tenant: Tenant) {
        val today = tenant.today
        val now = OffsetDateTime.now()
        val year =
            dsl
                .newRecord(ACCOUNTING_FISCAL_YEAR)
                .apply {
                    organisationId = tenant.id
                    yearCode = "FY${today.year}"
                    yearName = "Financial year ${today.year}"
                    startDate = today.withDayOfYear(1)
                    endDate = today.withDayOfYear(today.lengthOfYear())
                    createdAt = now
                    updatedAt = now
                    insert()
                }.id
        (-1L..3L).map(today::plusMonths).forEach { day ->
            dsl.newRecord(ACCOUNTING_FISCAL_PERIOD).apply {
                organisationId = tenant.id
                fiscalYearId = year
                periodNumber = day.monthValue
                periodName = "Period ${day.monthValue}"
                startDate = day.withDayOfMonth(1)
                endDate = day.withDayOfMonth(day.lengthOfMonth())
                status = "OPEN"
                createdAt = now
                updatedAt = now
                insert()
            }
        }
        journals.insertJournalCounter(tenant.id, 1)
    }

    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

    companion object {
        /** What each loan of this fixture is of. */
        val PRINCIPAL: BigDecimal = BigDecimal("12000")
        private const val INSTALMENTS = 12
    }
}
