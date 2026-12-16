package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals

/**
 * What PostgreSQL enforces about the daily-balance projection, proved against PostgreSQL.
 *
 * Every rule is stated in `docs/database/accounting-erd.md` under the issue #47 column definitions;
 * each rejection asserts the **named** constraint rather than merely the exception type, so a test
 * cannot pass because a different constraint happened to fire first.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class GlAccountDailyBalanceSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val fixture = JournalSchemaFixture(dsl)

    @Test
    fun `a row records a day's movement and generates its movement and closing balances`() {
        val tenant = fixture.createTenant("daily-balance-schema")

        insertRow(
            tenant.organisationId,
            tenant.debitAccountId,
            tenant.branchId,
            opening = "40.000000",
        )

        val stored =
            dsl
                .select(
                    GL_ACCOUNT_DAILY_BALANCE.MOVEMENT_SIGNED_FUNCTIONAL,
                    GL_ACCOUNT_DAILY_BALANCE.CLOSING_SIGNED_FUNCTIONAL,
                ).from(GL_ACCOUNT_DAILY_BALANCE)
                .where(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID.eq(tenant.organisationId))
                .fetchOne()!!

        // 100 debit, 30 credit: the movement is +70, and the closing is the 40 brought forward
        // plus that movement.
        assertEquals(
            BigDecimal("70.000000"),
            stored[GL_ACCOUNT_DAILY_BALANCE.MOVEMENT_SIGNED_FUNCTIONAL],
        )
        assertEquals(
            BigDecimal("110.000000"),
            stored[GL_ACCOUNT_DAILY_BALANCE.CLOSING_SIGNED_FUNCTIONAL],
        )
    }

    @Test
    fun `two head-office rows for one account and day collide rather than coexist`() {
        val tenant = fixture.createTenant("daily-balance-null-branch")

        insertRow(tenant.organisationId, tenant.debitAccountId, branchId = null)

        // The case NULLS NOT DISTINCT exists for. Under the default NULLS DISTINCT this second row
        // would be accepted, and the projection would hold two contradictory balances for one key
        // with neither of them violating the constraint.
        assertViolates("uq_gl_account_daily_balance_key") {
            insertRow(
                tenant.organisationId,
                tenant.debitAccountId,
                branchId = null,
                debit = "5.000000",
            )
        }
    }

    @Test
    fun `a branch row and a head-office row for one account and day are different keys`() {
        val tenant = fixture.createTenant("daily-balance-branch-split")

        insertRow(tenant.organisationId, tenant.debitAccountId, tenant.branchId)
        insertRow(tenant.organisationId, tenant.debitAccountId, branchId = null)

        assertEquals(
            2,
            dsl
                .fetchCount(
                    GL_ACCOUNT_DAILY_BALANCE,
                    GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID.eq(tenant.organisationId),
                ),
        )
    }

    @Test
    fun `a zero-movement row is refused, from both sides`() {
        val tenant = fixture.createTenant("daily-balance-sparse")

        // Sparseness is not a convention the build is trusted to honour. A zero row would answer
        // an as-of read for a day the account did not move, which is exactly what the "latest row
        // wins" reasoning assumes cannot happen.
        // A foreign account, so the own-currency figures can stand apart from the zero functional
        // ones: on a functional account V51's identity check and own-currency twin fire first.
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        assertViolates("chk_gl_account_daily_balance_movement") {
            insertRow(
                tenant.organisationId,
                usd,
                tenant.branchId,
                debit = "0.000000",
                credit = "0.000000",
                accountCurrency = "USD",
                ownDebit = "100.000000",
                ownCredit = "30.000000",
            )
        }
        assertViolates("chk_gl_account_daily_balance_line_count") {
            insertRow(tenant.organisationId, tenant.debitAccountId, tenant.branchId, lineCount = 0)
        }
    }

    @Test
    fun `a negative side total, a bad currency and a foreign account are refused`() {
        val tenant = fixture.createTenant("daily-balance-checks")
        val other = fixture.createTenant("daily-balance-checks-other")

        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        assertViolates("chk_gl_account_daily_balance_debit") {
            insertRow(
                tenant.organisationId,
                usd,
                tenant.branchId,
                debit = "-1.000000",
                accountCurrency = "USD",
                ownDebit = "100.000000",
            )
        }
        assertViolates("chk_gl_account_daily_balance_credit") {
            insertRow(
                tenant.organisationId,
                usd,
                tenant.branchId,
                credit = "-1.000000",
                accountCurrency = "USD",
                ownCredit = "30.000000",
            )
        }
        assertViolates("chk_gl_account_daily_balance_currency") {
            insertRow(
                tenant.organisationId,
                tenant.debitAccountId,
                tenant.branchId,
                currency = "ke1",
            )
        }
        // V51 replaced V14's fk_gl_account_daily_balance_account: the key says the account is the
        // tenant's and that the row's own currency is the account's.
        assertViolates("fk_gl_account_daily_balance_account_currency") {
            insertRow(tenant.organisationId, other.debitAccountId, tenant.branchId)
        }
        assertViolates("fk_gl_account_daily_balance_branch") {
            insertRow(tenant.organisationId, tenant.debitAccountId, other.branchId)
        }
    }

    @Test
    fun `a foreign account's row holds its own-currency figures apart`() {
        val tenant = fixture.createTenant("daily-balance-own-currency")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")

        // 100.00 USD debit and 30.00 USD credit, opening 40.00 USD, at rates that make the
        // functional figures anything but a copy.
        insertRow(
            tenant.organisationId,
            usd,
            tenant.branchId,
            opening = "5180.000000",
            debit = "12950.000000",
            credit = "3900.000000",
            accountCurrency = "USD",
            ownOpening = "40.000000",
            ownDebit = "100.000000",
            ownCredit = "30.000000",
        )

        val stored =
            dsl
                .select(
                    GL_ACCOUNT_DAILY_BALANCE.ACCOUNT_CURRENCY_CODE,
                    GL_ACCOUNT_DAILY_BALANCE.MOVEMENT_SIGNED_ACCOUNT_CURRENCY,
                    GL_ACCOUNT_DAILY_BALANCE.CLOSING_SIGNED_ACCOUNT_CURRENCY,
                    GL_ACCOUNT_DAILY_BALANCE.CLOSING_SIGNED_FUNCTIONAL,
                ).from(GL_ACCOUNT_DAILY_BALANCE)
                .where(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID.eq(usd))
                .fetchOne()!!
        assertEquals("USD", stored[GL_ACCOUNT_DAILY_BALANCE.ACCOUNT_CURRENCY_CODE]!!.trim())
        assertEquals(
            BigDecimal("70.000000"),
            stored[GL_ACCOUNT_DAILY_BALANCE.MOVEMENT_SIGNED_ACCOUNT_CURRENCY],
        )
        assertEquals(
            BigDecimal("110.000000"),
            stored[GL_ACCOUNT_DAILY_BALANCE.CLOSING_SIGNED_ACCOUNT_CURRENCY],
        )
        assertEquals(
            BigDecimal("14230.000000"),
            stored[GL_ACCOUNT_DAILY_BALANCE.CLOSING_SIGNED_FUNCTIONAL],
        )
    }

    @Test
    fun `a functional account's own-currency figures are generated like its functional ones`() {
        val tenant = fixture.createTenant("daily-balance-own-currency-functional")

        insertRow(
            tenant.organisationId,
            tenant.debitAccountId,
            tenant.branchId,
            opening = "40.000000",
        )

        val stored =
            dsl
                .select(
                    GL_ACCOUNT_DAILY_BALANCE.MOVEMENT_SIGNED_ACCOUNT_CURRENCY,
                    GL_ACCOUNT_DAILY_BALANCE.CLOSING_SIGNED_ACCOUNT_CURRENCY,
                ).from(GL_ACCOUNT_DAILY_BALANCE)
                .where(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID.eq(tenant.organisationId))
                .fetchOne()!!
        assertEquals(
            BigDecimal("70.000000"),
            stored[GL_ACCOUNT_DAILY_BALANCE.MOVEMENT_SIGNED_ACCOUNT_CURRENCY],
        )
        assertEquals(
            BigDecimal("110.000000"),
            stored[GL_ACCOUNT_DAILY_BALANCE.CLOSING_SIGNED_ACCOUNT_CURRENCY],
        )
    }

    @Test
    fun `a functional-currency row whose two sets of figures differ is refused, field by field`() {
        val tenant = fixture.createTenant("daily-balance-identity")
        val account = tenant.debitAccountId

        // Each of the three stored figures alone, because the CHECK has to compare all three: a
        // row that disagreed in only one would otherwise be a silent drift between the two sets.
        assertViolates("chk_gl_account_daily_balance_same_currency_identity") {
            insertRow(tenant.organisationId, account, tenant.branchId, ownOpening = "1.000000")
        }
        assertViolates("chk_gl_account_daily_balance_same_currency_identity") {
            insertRow(tenant.organisationId, account, tenant.branchId, ownDebit = "99.000000")
        }
        assertViolates("chk_gl_account_daily_balance_same_currency_identity") {
            insertRow(tenant.organisationId, account, tenant.branchId, ownCredit = "29.000000")
        }
    }

    @Test
    fun `own-currency side totals and shape are checked, and a zero movement is admitted`() {
        val tenant = fixture.createTenant("daily-balance-own-currency-checks")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")

        assertViolates("chk_gl_account_daily_balance_account_currency_debit") {
            insertRow(
                tenant.organisationId,
                usd,
                tenant.branchId,
                accountCurrency = "USD",
                ownDebit = "-1.000000",
            )
        }
        assertViolates("chk_gl_account_daily_balance_account_currency_credit") {
            insertRow(
                tenant.organisationId,
                usd,
                tenant.branchId,
                accountCurrency = "USD",
                ownCredit = "-1.000000",
            )
        }
        assertViolates("chk_gl_account_daily_balance_account_currency") {
            insertRow(
                tenant.organisationId,
                usd,
                tenant.branchId,
                accountCurrency = "us1",
            )
        }
        // Functional figures move, own-currency figures do not: a revaluation's line on a foreign
        // account (V54, ADR 0055 decision 3). Admitted for a foreign account, and only for one.
        insertRow(
            tenant.organisationId,
            usd,
            tenant.branchId,
            accountCurrency = "USD",
            ownDebit = "0.000000",
            ownCredit = "0.000000",
        )
        // A functional account's own-currency figures are its functional ones (V51's identity),
        // so a functional row cannot claim a zero own-currency movement: the movement CHECK
        // (relaxed by V54 for a foreign account only) refuses it before the identity would.
        assertViolates("chk_gl_account_daily_balance_account_currency_movement") {
            insertRow(
                tenant.organisationId,
                tenant.debitAccountId,
                tenant.branchId,
                ownDebit = "0.000000",
                ownCredit = "0.000000",
            )
        }
    }

    @Test
    fun `a row whose own currency is not its account's is refused, in either direction`() {
        val tenant = fixture.createTenant("daily-balance-account-currency-key")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")

        // A USD account claimed to be a KES one, and a KES account claimed to be a USD one: the
        // second is a foreign-currency row (so the identity check does not fire) that only the
        // key can refuse.
        assertViolates("fk_gl_account_daily_balance_account_currency") {
            insertRow(tenant.organisationId, usd, tenant.branchId, accountCurrency = "KES")
        }
        assertViolates("fk_gl_account_daily_balance_account_currency") {
            insertRow(
                tenant.organisationId,
                tenant.debitAccountId,
                tenant.branchId,
                accountCurrency = "USD",
                ownOpening = "40.000000",
            )
        }
    }

    @Test
    fun `an account's currency cannot be updated under its projection rows`() {
        val tenant = fixture.createTenant("daily-balance-currency-freeze")
        insertRow(tenant.organisationId, tenant.debitAccountId, tenant.branchId)

        assertViolates("fk_gl_account_daily_balance_account_currency") {
            dsl
                .update(GL_ACCOUNT)
                .set(GL_ACCOUNT.CURRENCY_CODE, "USD")
                .where(GL_ACCOUNT.ID.eq(tenant.debitAccountId))
                .execute()
        }
    }

    @Suppress("LongParameterList")
    private fun insertRow(
        organisationId: UUID,
        accountId: UUID,
        branchId: UUID? = null,
        postingDate: LocalDate = PERIOD_DAY,
        opening: String = "0.000000",
        debit: String = "100.000000",
        credit: String = "30.000000",
        lineCount: Int = 2,
        currency: String = "KES",
        accountCurrency: String = "KES",
        ownOpening: String = opening,
        ownDebit: String = debit,
        ownCredit: String = credit,
    ) {
        dsl
            .insertInto(GL_ACCOUNT_DAILY_BALANCE)
            .set(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID, organisationId)
            .set(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID, accountId)
            .set(GL_ACCOUNT_DAILY_BALANCE.BRANCH_ID, branchId)
            .set(GL_ACCOUNT_DAILY_BALANCE.CURRENCY_CODE, currency)
            .set(GL_ACCOUNT_DAILY_BALANCE.POSTING_DATE, postingDate)
            .set(GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_FUNCTIONAL, BigDecimal(opening))
            .set(GL_ACCOUNT_DAILY_BALANCE.DEBIT_FUNCTIONAL, BigDecimal(debit))
            .set(GL_ACCOUNT_DAILY_BALANCE.CREDIT_FUNCTIONAL, BigDecimal(credit))
            .set(GL_ACCOUNT_DAILY_BALANCE.ACCOUNT_CURRENCY_CODE, accountCurrency)
            .set(GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_ACCOUNT_CURRENCY, BigDecimal(ownOpening))
            .set(GL_ACCOUNT_DAILY_BALANCE.DEBIT_ACCOUNT_CURRENCY, BigDecimal(ownDebit))
            .set(GL_ACCOUNT_DAILY_BALANCE.CREDIT_ACCOUNT_CURRENCY, BigDecimal(ownCredit))
            .set(GL_ACCOUNT_DAILY_BALANCE.LINE_COUNT, lineCount)
            .set(GL_ACCOUNT_DAILY_BALANCE.BUILT_AT, OffsetDateTime.now())
            .set(GL_ACCOUNT_DAILY_BALANCE.BUILT_FOR_BUSINESS_DATE, postingDate)
            .execute()
    }
}
