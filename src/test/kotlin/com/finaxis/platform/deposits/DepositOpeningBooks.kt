package com.finaxis.platform.deposits

import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.opening.OpeningBatchPostingService
import com.finaxis.platform.accounting.application.opening.OpeningBatchPreparationService
import com.finaxis.platform.accounting.application.opening.OpeningLineInput
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.opening.AccountOpeningBalance
import com.finaxis.platform.deposits.application.opening.DepositImportReport
import com.finaxis.platform.deposits.application.opening.DepositOpeningImportService
import com.finaxis.platform.deposits.application.opening.DepositOpeningService
import com.finaxis.platform.deposits.application.opening.DepositOpeningTotal
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** One society's opening batch (#591): who prepares, approves and reverses it, and their acts. */
internal class DepositOpeningBooks(
    private val fixture: DepositAccountFixture,
    private val context: ApplicationContext,
    private val dsl: DSLContext,
    val society: Society = fixture.society(),
) {
    val maker = fixture.officer(society.id, AccountingPermissions.OPENING_BALANCE_PREPARE)
    val checker =
        fixture.officer(
            society.id,
            AccountingPermissions.OPENING_BALANCE_PREPARE,
            AccountingPermissions.OPENING_BALANCE_APPROVE,
        )
    private val reverser =
        fixture.officer(society.id, AccountingPermissions.OPENING_BALANCE_REVERSE)

    /** A draft batch dated [OPENING_DATE]. */
    fun draft(): UUID =
        act(maker) {
            bean<OpeningBatchPreparationService>()
                .create(books(maker), OPENING_DATE, "Deposits")
                .id
        }

    /** States [lines] of [policy]'s family. */
    fun detail(
        batch: UUID,
        policy: FamilyPolicy,
        vararg lines: AccountOpeningBalance,
        by: UUID = maker,
    ): List<DepositOpeningTotal> =
        act(by) {
            bean<DepositOpeningService>()
                .state(DepositActor(by, society.id), policy, batch, lines.toList())
        }

    /** Loads the file [csv] of [policy]'s family, or only checks it. */
    fun load(
        batch: UUID,
        policy: FamilyPolicy,
        csv: String,
        checkOnly: Boolean = false,
    ): DepositImportReport =
        act(maker) {
            bean<DepositOpeningImportService>()
                .import(DepositActor(maker, society.id), policy, batch, csv, checkOnly)
        }

    /** An asset against each control account of [amounts], in its branch. */
    fun lines(
        batch: UUID,
        vararg amounts: Triple<AccountRole, UUID, String>,
    ) {
        // A batch holds one line for an account and branch, so each branch's asset is one line.
        val assets =
            amounts.groupBy { it.second }.map { (branch, own) ->
                val total = own.sumOf { BigDecimal(it.third) }.toPlainString()
                Triple(AccountRole.PRINCIPAL, PostingSide.DEBIT, branch to total)
            }
        val controls =
            amounts.map { (control, branch, amount) ->
                Triple(control, PostingSide.CREDIT, branch to amount)
            }
        val lines =
            (assets + controls)
                .mapIndexed { index, (role, side, line) ->
                    OpeningLineInput(
                        lineNumber = index + 1,
                        accountId = society.tenant.accounts.getValue(role),
                        branchId = line.first,
                        branchUnresolved = false,
                        side = side,
                        amount = BigDecimal(line.second),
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

    private fun books(person: UUID) = AccountingContext(society.id, null, person)

    private fun version(batch: UUID): Long =
        dsl.fetchSingle(OPENING_BALANCE_BATCH, OPENING_BALANCE_BATCH.ID.eq(batch)).rowVersion!!

    private fun <T : Any> act(
        person: UUID,
        block: () -> T,
    ): T =
        fixture.asOfficer(society, person, society.branch) {
            bean<PostingTransactionBoundary>().execute("deposit opening test") { block() }
        }

    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

    companion object {
        /** The day before the business date of [DepositProductFixture]'s tenants. */
        val OPENING_DATE: LocalDate = LocalDate.of(2093, 5, 31)
    }
}
