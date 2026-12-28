package com.finaxis.platform.deposits.application.charge

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.deposits.DepositAccountFixture
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.account.CreditTarget
import com.finaxis.platform.deposits.application.interest.InterestRunStore
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositCharges
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.DepositTerms
import com.finaxis.platform.deposits.domain.InterestPayment
import com.finaxis.platform.deposits.domain.MonthChargeKind
import com.finaxis.platform.deposits.domain.SavingsPolicy
import com.finaxis.platform.jooq.tables.records.DepositBalanceRecord
import com.finaxis.platform.jooq.tables.records.DepositMovementRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a savings account is charged once a month is over (#597, ADR 0068 N8). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList") // What Spring hands the test.
class DepositChargeIntegrationTests(
    private val dsl: DSLContext,
    private val charges: DepositChargeTask,
    private val batches: MonthCharges,
    private val scopes: InterestRunStore,
    private val versions: DepositProductVersionStore,
    private val transactionManager: PlatformTransactionManager,
    context: ApplicationContext,
    database: IsolatedPostgresDatabase,
) {
    private val fixture = DepositAccountFixture(context, dsl, database)

    /** A society whose savings cost 20 a month, and 100 in a month that ends below 500. */
    private inner class Setting {
        val society = fixture.society()
        val member = fixture.member(society, "M-0001")
        val product =
            fixture.product(society.tenant, SavingsPolicy, DepositProductType.ORDINARY, "PAID") {
                it.copy(
                    interestPayment = InterestPayment.NONE,
                    rateTiers = emptyList(),
                    tierMethod = null,
                    minimumBalance = BigDecimal("500"),
                    charges =
                        DepositCharges(
                            monthly = BigDecimal("20"),
                            belowMinimum = BigDecimal("100"),
                        ),
                )
            }

        fun account(amount: String?): UUID =
            fixture.openSavings(society, member, product).also { account ->
                amount?.let { fixture.credit(society, member, CreditTarget.Account(account), it) }
            }
    }

    @Test
    fun `a month costs what the terms say, once, and only what the account has`() {
        val at = Setting()
        val rich = at.account("1000")
        val poor = at.account("15")
        val free = fixture.openSavings(at.society, at.member)
        fixture.credit(at.society, at.member, CreditTarget.Account(free), "1000")
        val empty = at.account(null)

        left(at.society, JUNE)

        assertEquals(listOf("-20"), chargesOf(rich))
        assertEquals("980", balance(rich).ledgerBalance!!.plain())
        // It had nothing left for what a month below the minimum costs, and does not owe it.
        assertEquals(listOf("-15"), chargesOf(poor))
        listOf(free, empty).forEach { assertEquals(emptyList(), chargesOf(it)) }
        val before = state(at.society)
        left(at.society, JUNE)
        assertEquals(before, state(at.society), "the end of a month again changes nothing")

        fixture.moveTo(at.society, LocalDate.of(2093, 8, 1))
        charges.dayLeft(at.society.id, JUNE.plusDays(1))
        assertEquals(listOf("-20", "-20"), chargesOf(rich))
    }

    @Test
    fun `money that comes in later pays nothing a past month could not take`() {
        val at = Setting()
        val poor = at.account("15")
        val empty = at.account(null)
        left(at.society, JUNE)
        listOf(poor, empty).forEach {
            fixture.credit(at.society, at.member, CreditTarget.Account(it), "1000")
        }

        // Such as when the job failed for another product and is tried again.
        charges.dayLeft(at.society.id, JUNE)

        assertEquals(listOf("-15"), chargesOf(poor))
        assertEquals(emptyList(), chargesOf(empty))
        assertEquals("1000", balance(poor).ledgerBalance!!.plain())
    }

    @Test
    fun `the charges of a branch are one posting to the fees, audited without an amount`() {
        val at = Setting()
        val accounts = List(3) { at.account("1000") }

        left(at.society, JUNE)

        val journal =
            accounts
                .flatMap(::movements)
                .map { it.journalEntryId }
                .toSet()
                .single()
        assertEquals(
            listOf(AccountRole.SAVINGS_DEPOSITS, AccountRole.FEES).map {
                at.society.tenant.accounts
                    .getValue(it) to "60"
            },
            dsl
                .selectFrom(JOURNAL_LINE)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journal))
                .orderBy(JOURNAL_LINE.LINE_NUMBER)
                .fetch { it.glAccountId!! to it.amount!!.plain() },
        )
        val audited =
            dsl.fetchSingle(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(at.society.id)
                    .and(AUDIT_EVENT.ACTION.eq("deposit_charge.month")),
            )
        assertEquals("SYSTEM", audited.actorType)
        assertTrue("60" !in "${audited.metadataJsonb}".replace(IDS, ""), "no amount is audited")
    }

    @Test
    fun `a month that ended below the minimum costs more, whatever came in since`() {
        val at = Setting()
        val account = at.account("400")
        val kept = at.account("500")
        fixture.moveTo(at.society, JUNE.plusDays(1))
        listOf(account, kept).forEach {
            fixture.credit(at.society, at.member, CreditTarget.Account(it), "1000")
        }

        charges.dayLeft(at.society.id, JUNE)

        assertEquals(listOf("-20", "-100"), chargesOf(account))
        assertEquals(listOf("-20"), chargesOf(kept))
    }

    @Test
    fun `an account opened in the month, or frozen, is not charged`() {
        val at = Setting()
        val frozen = at.account("1000")
        dsl
            .update(DEPOSIT_ACCOUNT)
            .set(DEPOSIT_ACCOUNT.STATUS, "FROZEN")
            .where(DEPOSIT_ACCOUNT.ID.eq(frozen))
            .execute()
        fixture.moveTo(at.society, at.society.today.plusDays(1))
        val young = at.account("1000")

        left(at.society, JUNE)

        listOf(frozen, young).forEach { assertEquals(emptyList(), chargesOf(it)) }
    }

    @Test
    fun `a charge is no sign of the member`() {
        val at = Setting()
        val account = at.account("1000")
        val before = balance(account).lastMemberActivityOn

        left(at.society, JUNE)

        assertEquals(before, balance(account).lastMemberActivityOn)
    }

    @Test
    fun `charges that fail leave nothing of themselves`() {
        val at = Setting()
        val account = at.account("1000")
        val scope =
            scopes.scopes(at.society.id, setOf(DepositProductType.ORDINARY)).single {
                it.productId == at.product
            }
        val family = FamilyScope(at.society.id, DepositFamily.FOSA)
        val terms: DepositTerms = checkNotNull(versions.inForce(family, at.product, JUNE)).terms
        fixture.moveTo(at.society, JUNE.plusDays(1))
        val charge = MonthCharge(scope, MonthChargeKind.MONTHLY, YearMonth.from(JUNE))

        atomicity(at.society).assertRollsBackAtomically(IllegalStateException::class) {
            batches.chargeBatch(charge, terms)
            error("injected")
        }

        assertEquals(emptyList(), chargesOf(account))
    }

    /** [date] is over, as the job hears it when the business date left it. */
    private fun left(
        society: Society,
        date: LocalDate,
    ) {
        fixture.moveTo(society, date.plusDays(1))
        charges.dayLeft(society.id, date)
    }

    private fun atomicity(society: Society) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("deposit_movement") {
                    val own = DEPOSIT_MOVEMENT.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(DEPOSIT_MOVEMENT, own).toLong()
                },
                AtomicityProbe("journal_entry") {
                    val own = JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(JOURNAL_ENTRY, own).toLong()
                },
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    /** What [account] was charged, in the order it was. */
    private fun chargesOf(account: UUID): List<String> =
        movements(account).map { it.amount!!.plain() }

    private fun movements(account: UUID): List<DepositMovementRecord> =
        dsl
            .selectFrom(DEPOSIT_MOVEMENT)
            .where(DEPOSIT_MOVEMENT.DEPOSIT_ACCOUNT_ID.eq(account))
            .and(DEPOSIT_MOVEMENT.MOVEMENT_TYPE.eq("CHARGE"))
            .orderBy(DEPOSIT_MOVEMENT.ID)
            .fetch()

    private fun balance(account: UUID): DepositBalanceRecord =
        dsl.fetchSingle(DEPOSIT_BALANCE, DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))

    private fun state(society: Society) =
        dsl
            .fetch(DEPOSIT_BALANCE, DEPOSIT_BALANCE.ORGANISATION_ID.eq(society.id))
            .map { it.intoMap() } to
            dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id))

    private fun BigDecimal.plain() = stripTrailingZeros().toPlainString()

    private companion object {
        /** The last day of the month every society of the fixture is in. */
        val JUNE: LocalDate = LocalDate.of(2093, 6, 30)
        val IDS = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    }
}
