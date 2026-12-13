package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.TestMemberNumbers
import com.finaxis.platform.accounting.application.balances.BalanceKey
import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.balances.DailyBalanceStore
import com.finaxis.platform.accounting.application.balances.DriftKind
import com.finaxis.platform.accounting.application.balances.ProveDailyBalancesQuery
import com.finaxis.platform.accounting.application.balances.RebuildDailyBalancesCommand
import com.finaxis.platform.accounting.application.reconciliation.LedgerBalanceQuery
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.foundation.ViewCoupledGrants
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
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
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The daily-balance projection of a foreign-currency account, proved against PostgreSQL (#443,
 * ADR 0053): own-currency figures built apart from the functional ones, rebuilt, proven and
 * repaired. The functional half is in [DailyBalanceProjectionIntegrationTests].
 *
 * The journals are inserted directly, as there, so the dates and the rates are the test's choice.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DailyBalanceForeignCurrencyIntegrationTests(
    private val dsl: DSLContext,
    private val projection: DailyBalanceProjectionService,
    private val store: DailyBalanceStore,
    private val database: IsolatedPostgresDatabase,
) {
    private val fixture = JournalSchemaFixture(dsl)

    @Test
    fun `a foreign account's build carries its own currency apart from the functional figures`() {
        val tenant = fixture.createTenant("projection-foreign-build")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val first = LocalDate.of(2026, 8, 10)
        val second = LocalDate.of(2026, 8, 11)
        postForeign(tenant, usd, first, first, "100", "129.5")
        postForeign(tenant, usd, second, second, "100", "130")

        projection.settleDay(tenant.organisationId, first)
        projection.settleDay(tenant.organisationId, second)

        val key = BalanceKey(tenant.organisationId, usd, tenant.branchId, "KES")
        val latest = store.latestRowAsOf(key, second)!!
        assertEquals("USD", latest.accountCurrencyCode)
        assertEquals(BigDecimal("12950.000000"), latest.openingSignedFunctional)
        assertEquals(BigDecimal("13000.000000"), latest.debitFunctional)
        assertEquals(BigDecimal("100.000000"), latest.openingSignedAccountCurrency)
        assertEquals(BigDecimal("100.000000"), latest.debitAccountCurrency)
        assertEquals(BigDecimal("200.000000"), latest.closingSignedAccountCurrency)
        assertEquals(BigDecimal("25950.000000"), latest.closingSignedFunctional)
        assertTrue(
            store.drift(tenant.organisationId, usd, first, second).isEmpty(),
            "a freshly built foreign projection agrees with the journal in both currencies",
        )
        assertTrue(store.openingChainBreaks(tenant.organisationId, usd, first, second).isEmpty())
    }

    @Test
    fun `a backdated foreign posting rebuilds both currencies from the backdated day forward`() {
        val tenant = fixture.createTenant("projection-foreign-backdated")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val first = LocalDate.of(2026, 8, 10)
        val second = LocalDate.of(2026, 8, 11)
        val recordedOn = LocalDate.of(2026, 8, 12)
        postForeign(tenant, usd, first, first, "100", "129.5")
        postForeign(tenant, usd, second, second, "100", "130")
        projection.settleDay(tenant.organisationId, first)
        projection.settleDay(tenant.organisationId, second)

        // Recorded on the 12th, landing on the 10th, at a third rate: each currency's tail moves
        // by its own amount, and the own-currency one by 25 whatever the rate.
        postForeign(tenant, usd, recordedOn, first, "25", "131")
        projection.settleDay(tenant.organisationId, recordedOn)

        val key = BalanceKey(tenant.organisationId, usd, tenant.branchId, "KES")
        assertEquals(
            BigDecimal("125.000000"),
            store.latestRowAsOf(key, first)!!.closingSignedAccountCurrency,
        )
        val tail = store.latestRowAsOf(key, second)!!
        assertEquals(BigDecimal("225.000000"), tail.closingSignedAccountCurrency)
        assertEquals(BigDecimal("29225.000000"), tail.closingSignedFunctional)
        assertTrue(store.drift(tenant.organisationId, usd, first, second).isEmpty())
        assertTrue(store.openingChainBreaks(tenant.organisationId, usd, first, second).isEmpty())
    }

    @Test
    fun `a foreign reversal nets both currencies to zero`() {
        val tenant = fixture.createTenant("projection-foreign-reversal")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val day = LocalDate.of(2026, 8, 10)
        postForeign(tenant, usd, day, day, "100", "129.5")
        postForeign(tenant, usd, day, day, "100", "129.5", direction = "CREDIT")

        projection.settleDay(tenant.organisationId, day)

        val closing =
            store.latestRowAsOf(
                BalanceKey(tenant.organisationId, usd, tenant.branchId, "KES"),
                day,
            )!!
        assertEquals(BigDecimal("0.000000"), closing.closingSignedFunctional)
        assertEquals(BigDecimal("0.000000"), closing.closingSignedAccountCurrency)
        assertEquals(2, closing.lineCount)
    }

    @Test
    fun `a rate difference leaves a balance in its own currency with none in the functional`() {
        val tenant = fixture.createTenant("projection-foreign-zero-functional")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val first = LocalDate.of(2026, 8, 10)
        val second = LocalDate.of(2026, 8, 11)
        // 12950 KES in and 12950 KES out, but 100 USD in and only 99.6 USD out (at the dearer rate
        // the second leg was converted at): the residue is unrealised FX, ADR 0050 decision 10.
        postForeign(tenant, usd, first, first, "100", "129.5")
        postForeign(
            tenant,
            usd,
            second,
            second,
            "99.6",
            "130.0200803213",
            direction = "CREDIT",
            functional = "12950",
        )

        projection.settleDay(tenant.organisationId, first)
        projection.settleDay(tenant.organisationId, second)

        val latest =
            store.latestRowAsOf(
                BalanceKey(tenant.organisationId, usd, tenant.branchId, "KES"),
                second,
            )!!
        assertEquals(0, BigDecimal.ZERO.compareTo(latest.closingSignedFunctional))
        assertEquals(0, BigDecimal("0.4").compareTo(latest.closingSignedAccountCurrency))
    }

    @Test
    fun `the proof catches a corrupted own-currency figure, and a rebuild repairs it`() {
        val tenant = fixture.createTenant("projection-foreign-drift")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val day = LocalDate.of(2026, 8, 10)
        postForeign(tenant, usd, day, day, "100", "129.5")
        projection.settleDay(tenant.organisationId, day)

        // The functional figures are right and the own-currency debit is not: exactly the row a
        // proof over functional amounts alone would have passed.
        dsl
            .update(GL_ACCOUNT_DAILY_BALANCE)
            .set(GL_ACCOUNT_DAILY_BALANCE.DEBIT_ACCOUNT_CURRENCY, BigDecimal("99.000000"))
            .where(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID.eq(usd))
            .execute()

        val drift = store.drift(tenant.organisationId, usd, day, day).single()
        assertEquals(DriftKind.AMOUNTS_DISAGREE, drift.kind)
        assertEquals(drift.projectedDebit, drift.journalDebit, "the functional side agrees")
        assertEquals(BigDecimal("99.000000"), drift.projectedDebitAccountCurrency)
        assertEquals(BigDecimal("100.000000"), drift.journalDebitAccountCurrency)
        assertEquals("USD", drift.projectedAccountCurrencyCode)

        val actor =
            actorWith(tenant.organisationId, "foreign", AccountingPermissions.RECONCILIATION_RUN)
        projection.rebuild(
            RebuildDailyBalancesCommand(
                organisationId = tenant.organisationId,
                accountId = usd,
                fromDate = day,
                actorId = actor,
                reason = "own-currency drift under test",
            ),
        )

        assertTrue(store.drift(tenant.organisationId, usd, day, day).isEmpty())
    }

    @Test
    fun `the proof catches a corrupted functional figure on a foreign row`() {
        val tenant = fixture.createTenant("projection-foreign-functional-drift")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val day = LocalDate.of(2026, 8, 10)
        postForeign(tenant, usd, day, day, "100", "129.5")
        projection.settleDay(tenant.organisationId, day)

        // Allowed by the schema for a foreign account (the identity check binds only a functional
        // one), and the case the migration's refusal names.
        dsl
            .update(GL_ACCOUNT_DAILY_BALANCE)
            .set(GL_ACCOUNT_DAILY_BALANCE.DEBIT_FUNCTIONAL, BigDecimal("999.000000"))
            .where(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID.eq(usd))
            .execute()

        assertEquals(1, store.drift(tenant.organisationId, usd, day, day).size)

        projection.settleDay(tenant.organisationId, day)

        assertTrue(store.drift(tenant.organisationId, usd, day, day).isEmpty())
    }

    @Test
    fun `an own-currency opening that breaks its chain is reported alone`() {
        val tenant = fixture.createTenant("projection-foreign-chain")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val first = LocalDate.of(2026, 8, 10)
        val second = LocalDate.of(2026, 8, 11)
        postForeign(tenant, usd, first, first, "100", "129.5")
        postForeign(tenant, usd, second, second, "100", "130")
        projection.settleDay(tenant.organisationId, first)
        projection.settleDay(tenant.organisationId, second)

        dsl
            .update(GL_ACCOUNT_DAILY_BALANCE)
            .set(GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_ACCOUNT_CURRENCY, BigDecimal("5.000000"))
            .where(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID.eq(usd))
            .and(GL_ACCOUNT_DAILY_BALANCE.POSTING_DATE.eq(second))
            .execute()

        val breaks = store.openingChainBreaks(tenant.organisationId, usd, first, second)
        assertEquals(second, breaks.single().postingDate)
        assertTrue(breaks.single().accountCurrencyBroken)
        assertTrue(!breaks.single().functionalBroken, "the functional chain is intact")
        assertEquals(BigDecimal("5.000000"), breaks.single().recordedOpeningAccountCurrency)
        assertEquals(BigDecimal("100.000000"), breaks.single().expectedOpeningAccountCurrency)
        // The drift proof compares days, not chains, and sees nothing here: the chain proof is
        // the one that covers the own-currency opening.
        assertTrue(store.drift(tenant.organisationId, usd, first, second).isEmpty())
    }

    @Test
    fun `a foreign series rebuilt from a date opens from the journal in both currencies`() {
        val tenant = fixture.createTenant("projection-foreign-cold-open")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val first = LocalDate.of(2026, 8, 10)
        val second = LocalDate.of(2026, 8, 11)
        val third = LocalDate.of(2026, 8, 12)
        postForeign(tenant, usd, first, first, "100", "129.5")
        postForeign(tenant, usd, second, second, "100", "130")
        postForeign(tenant, usd, third, third, "60", "129", direction = "CREDIT")
        val actor =
            actorWith(
                tenant.organisationId,
                "foreign-cold",
                AccountingPermissions.RECONCILIATION_RUN,
            )

        projection.rebuild(
            RebuildDailyBalancesCommand(
                organisationId = tenant.organisationId,
                accountId = usd,
                fromDate = third,
                actorId = actor,
                reason = "operator repair under test",
            ),
        )

        val row =
            store.latestRowAsOf(
                BalanceKey(tenant.organisationId, usd, tenant.branchId, "KES"),
                third,
            )!!
        assertEquals(BigDecimal("25950.000000"), row.openingSignedFunctional)
        assertEquals(BigDecimal("200.000000"), row.openingSignedAccountCurrency)
        assertEquals(BigDecimal("140.000000"), row.closingSignedAccountCurrency)
    }

    @Test
    fun `a line in a currency its account does not hold is drift, which only the proof can see`() {
        val tenant = fixture.createTenant("projection-foreign-stray-line")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val day = LocalDate.of(2026, 8, 10)
        postForeign(tenant, usd, day, day, "100", "129.5")
        projection.settleDay(tenant.organisationId, day)
        // A KES line against the USD account: fk_journal_line_account_currency refuses it, so it
        // is planted with the foreign keys' triggers off, as a writer that bypassed them would.
        JournalSchemaFixture.plantBypassingTriggers(database.ownerDsl) { planter ->
            val entryId =
                planter.insertJournalEntry(
                    tenant,
                    totalDebit = BigDecimal("50.000000"),
                    totalCredit = BigDecimal("50.000000"),
                    businessDate = day,
                    postingDate = day,
                )
            planter.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 1,
                glAccountId = usd,
                direction = "DEBIT",
                amount = BigDecimal("50.000000"),
                postingDate = day,
            )
            planter.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
                amount = BigDecimal("50.000000"),
                postingDate = day,
            )
        }

        val drift = store.drift(tenant.organisationId, usd, day, day).single()

        assertEquals(DriftKind.MISSING_FROM_PROJECTION, drift.kind)
        assertEquals("KES", drift.journalAccountCurrencyCode)
    }

    /**
     * An active member of the tenant, holding [permissionCode] when one is named.
     *
     * Written directly rather than through provisioning because these tests care about one thing -
     * whether the guard admits this actor - and a full tenant-admin fixture would make that the
     * least visible part of the setup.
     */
    private fun actorWith(
        organisationId: UUID,
        label: String,
        permissionCode: String?,
    ): UUID {
        val now = OffsetDateTime.now()
        val userId =
            dsl
                .insertInto(USER_ACCOUNT)
                .set(USER_ACCOUNT.USERNAME, "balances.$label.${UUID.randomUUID()}")
                .set(USER_ACCOUNT.EMAIL, "balances.$label.${UUID.randomUUID()}@finaxis.test")
                .set(USER_ACCOUNT.DISPLAY_NAME, "Balances $label")
                .set(USER_ACCOUNT.STATUS, "ACTIVE")
                .set(USER_ACCOUNT.CREATED_AT, now)
                .set(USER_ACCOUNT.UPDATED_AT, now)
                .returning(USER_ACCOUNT.ID)
                .fetchOne()!!
                .id!!
        dsl
            .insertInto(USER_ORGANISATION_MEMBERSHIP)
            .set(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID, organisationId)
            .set(USER_ORGANISATION_MEMBERSHIP.USER_ID, userId)
            .set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS, "ACTIVE")
            .set(
                USER_ORGANISATION_MEMBERSHIP.MEMBER_NUMBER,
                TestMemberNumbers.next(dsl, organisationId),
            ).set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_TYPE, "STAFF")
            .set(USER_ORGANISATION_MEMBERSHIP.JOINED_AT, now)
            .set(USER_ORGANISATION_MEMBERSHIP.CREATED_AT, now)
            .set(USER_ORGANISATION_MEMBERSHIP.UPDATED_AT, now)
            .execute()
        if (permissionCode != null) {
            // The mutation code and the views the catalogue pairs with it (ADR 0030).
            ViewCoupledGrants.grantDirectly(dsl, organisationId, userId, permissionCode)
        }
        return userId
    }

    /**
     * A journal that moves [usd], a USD account, by [usdAmount] USD at [rate] against the tenant's
     * functional liability: a KES header over a USD line and a KES line, as the engine writes it.
     * [direction] is the USD line's.
     */
    @Suppress("LongParameterList")
    private fun postForeign(
        tenant: JournalSchemaFixture.Tenant,
        usd: UUID,
        businessDate: LocalDate,
        postingDate: LocalDate,
        usdAmount: String,
        rate: String,
        direction: String = "DEBIT",
        functional: String? = null,
    ) {
        val foreignAmount = BigDecimal(usdAmount)
        val functionalAmount =
            functional?.let { BigDecimal(it) }
                ?: foreignAmount.multiply(BigDecimal(rate)).setScale(6)
        val opposite = if (direction == "DEBIT") "CREDIT" else "DEBIT"
        fixture.inTransaction { journal ->
            val entryId =
                journal.insertJournalEntry(
                    tenant,
                    totalDebit = functionalAmount,
                    totalCredit = functionalAmount,
                    businessDate = businessDate,
                    postingDate = postingDate,
                )
            journal.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 1,
                glAccountId = usd,
                direction = direction,
                amount = foreignAmount,
                functionalAmount = functionalAmount,
                exchangeRate = BigDecimal(rate),
                postingDate = postingDate,
                currencyCode = "USD",
            )
            journal.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = opposite,
                amount = functionalAmount,
                postingDate = postingDate,
            )
        }
    }
}
