package com.finaxis.platform.lending

import com.finaxis.platform.accounting.application.opening.OpeningBatchPostingService
import com.finaxis.platform.accounting.application.opening.OpeningBatchPreparationService
import com.finaxis.platform.accounting.application.opening.OpeningLineInput
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.application.opening.LoanImportReport
import com.finaxis.platform.lending.application.opening.LoanOpeningImportService
import com.finaxis.platform.lending.application.opening.LoanOpeningService
import com.finaxis.platform.lending.application.opening.LoanOpeningTotal
import com.finaxis.platform.lending.application.opening.OldLoan
import com.finaxis.platform.lending.application.opening.OverduePart
import com.finaxis.platform.lending.application.opening.RemainingInstalments
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.LoanParts
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** One society's opening batch (#618): who prepares, approves and reverses it, and their acts. */
internal class LoanOpeningBooks(
    private val fixture: LoanAccountFixture,
    private val context: ApplicationContext,
    private val dsl: DSLContext,
    val at: Office = fixture.office(),
) {
    private val lending = fixture.lending
    private val society = at.tenant.id
    val maker = lending.officer(society, AccountingPermissions.OPENING_BALANCE_PREPARE)
    val checker =
        lending.officer(
            society,
            AccountingPermissions.OPENING_BALANCE_PREPARE,
            AccountingPermissions.OPENING_BALANCE_APPROVE,
        )
    private val reverser =
        lending.officer(society, AccountingPermissions.OPENING_BALANCE_REVERSE)

    /** A draft batch dated [OPENING_DATE]. */
    fun draft(): UUID =
        act(maker) {
            bean<OpeningBatchPreparationService>().create(books(maker), OPENING_DATE, "Loans").id
        }

    /** States [loans] as [by]. */
    fun detail(
        batch: UUID,
        vararg loans: OldLoan,
        by: UUID = maker,
    ): List<LoanOpeningTotal> =
        act(by) {
            bean<LoanOpeningService>().state(LendingActor(by, society), batch, loans.toList())
        }

    /** Loads the file [csv], or only checks it. */
    fun load(
        batch: UUID,
        csv: String,
        checkOnly: Boolean = false,
    ): LoanImportReport =
        act(maker) {
            bean<LoanOpeningImportService>()
                .import(LendingActor(maker, society), batch, csv, checkOnly)
        }

    /** Debits of the accounts that hold loans, in the one branch, against a liability. */
    fun lines(
        batch: UUID,
        principal: String,
        interest: String = "0",
        fees: String = "0",
    ) {
        val debits =
            listOf(
                AccountRole.PRINCIPAL to principal,
                AccountRole.INTEREST_RECEIVABLE to interest,
                AccountRole.FEES_RECEIVABLE to fees,
            ).map { (role, amount) -> role to BigDecimal(amount) }
                .filter { it.second.signum() > 0 }
        val sides =
            debits.map { Triple(it.first, PostingSide.DEBIT, it.second) } +
                Triple(AccountRole.MEMBER_PAYABLE, PostingSide.CREDIT, debits.sumOf { it.second })
        val lines =
            sides.mapIndexed { index, (role, side, amount) ->
                OpeningLineInput(
                    lineNumber = index + 1,
                    accountId = at.society.accounts.getValue(role),
                    branchId = at.tenant.branch,
                    branchUnresolved = false,
                    side = side,
                    amount = amount,
                    currencyCode = "KES",
                    exchangeRate = null,
                    subledgerItemCount = null,
                )
            }
        act(maker) {
            bean<OpeningBatchPreparationService>()
                .replaceLines(books(maker), batch, lines, version(batch))
        }
    }

    /** Moves the opening date of the draft. */
    fun date(
        batch: UUID,
        openingDate: LocalDate,
    ) = act(maker) {
        bean<OpeningBatchPreparationService>()
            .amend(books(maker), batch, openingDate, null, version(batch))
    }

    fun submit(batch: UUID) =
        act(maker) { bean<OpeningBatchPreparationService>().submit(books(maker), batch) }

    fun approve(batch: UUID) = act(checker) { approveJoining(batch) }

    /** The approval, in the transaction the caller holds. */
    fun approveJoining(batch: UUID) =
        bean<OpeningBatchPostingService>().approve(books(checker), batch, null)

    fun reverse(batch: UUID) =
        act(reverser) {
            bean<OpeningBatchPostingService>().reverse(books(reverser), batch, "Wrong file")
        }

    /** A draft that states [loans] and has the lines they come to. */
    fun stated(vararg loans: OldLoan): UUID {
        val batch = draft()
        detail(batch, *loans)
        lines(
            batch,
            principal = loans.sumOf { it.owed.principal }.toPlainString(),
            interest = loans.sumOf { it.owed.interest }.toPlainString(),
            fees = loans.sumOf { it.owed.fees + it.owed.penalty }.toPlainString(),
        )
        return batch
    }

    /** What [stated] gives, submitted and approved. */
    fun posted(vararg loans: OldLoan): UUID =
        stated(*loans).also {
            submit(it)
            approve(it)
        }

    /**
     * A loan of 12,000 at 12 %, paid out six months before the opening date. It still owes 8,000,
     * 1,000 of it and 40 of its 70 of interest a month late, and has seven instalments left.
     */
    fun late(
        member: UUID,
        number: String = "OLD-1",
    ) = OldLoan(
        memberId = member,
        loanProductId = at.product,
        number = number,
        disbursedOn = LocalDate.of(2092, 11, 30),
        originalPrincipal = BigDecimal("12000"),
        owed =
            LoanParts(
                principal = BigDecimal("8000"),
                interest = BigDecimal("70"),
                fees = BigDecimal("25"),
                penalty = BigDecimal("10"),
            ),
        overdue =
            OverduePart(BigDecimal("1000"), BigDecimal("40"), LocalDate.of(2093, 4, 30)),
        annualRate = BigDecimal("12"),
        remaining = RemainingInstalments(SEVEN, LocalDate.of(2093, 6, 30)),
        timesRestructured = 0,
        pledged = BigDecimal.ZERO,
    )

    /** A loan of 5,000 on which [principal] is owed in three instalments, and nothing is late. */
    fun current(
        member: UUID,
        number: String,
        principal: String = "3000",
    ) = late(member, number).copy(
        originalPrincipal = BigDecimal("5000"),
        owed = LoanParts(principal = BigDecimal(principal)),
        overdue = OverduePart(BigDecimal.ZERO, BigDecimal.ZERO, null),
        remaining = RemainingInstalments(THREE, LocalDate.of(2093, 6, 30)),
    )

    private fun books(person: UUID) = AccountingContext(society, null, person)

    private fun version(batch: UUID): Long =
        dsl.fetchSingle(OPENING_BALANCE_BATCH, OPENING_BALANCE_BATCH.ID.eq(batch)).rowVersion!!

    private fun <T : Any> act(
        person: UUID,
        block: () -> T,
    ): T = fixture.posting(at, person = person, block = block)

    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

    companion object {
        /** The day before the business date of [LendingFixture]'s tenants. */
        val OPENING_DATE: LocalDate = LocalDate.of(2093, 5, 31)
        private const val SEVEN = 7
        private const val THREE = 3
    }
}
