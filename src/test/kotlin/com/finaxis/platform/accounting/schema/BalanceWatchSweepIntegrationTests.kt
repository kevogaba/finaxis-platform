package com.finaxis.platform.accounting.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.watch.BalanceWatchProof
import com.finaxis.platform.accounting.application.watch.BalanceWatchSweep
import com.finaxis.platform.accounting.application.watch.BalanceWatchSweepStore
import com.finaxis.platform.accounting.application.watch.WatchedAccount
import com.finaxis.platform.accounting.domain.BalanceWatchKind
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.PERIOD_DAY
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Tenant
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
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
import kotlin.test.assertTrue

/**
 * The balance-watch step against PostgreSQL (#449): the sweep's own statement lists exactly the
 * tagged accounts of tenants with an approved threshold for the tag's kind and a business date,
 * and the real balance read (the checkpoint plus the journal delta) is compared strictly to the
 * threshold in both directions.
 *
 * The context's database is shared with other suites, so the whole-population numbers are lower
 * bounds; exactness is asserted over this test's own tenant.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BalanceWatchSweepIntegrationTests(
    private val dsl: DSLContext,
    private val store: BalanceWatchSweepStore,
    private val proof: BalanceWatchProof,
    private val sweep: BalanceWatchSweep,
) {
    private val fixture = JournalSchemaFixture(dsl)

    @Test
    fun `only tagged accounts of tenants with an approved threshold for the kind are listed`() {
        val tenant = tenantWithBalances("watch-list")
        tag(tenant.debitAccountId, "SUSPENSE")
        tag(tenant.creditAccountId, "CLEARING")
        val cancelled = fixture.insertAccount(tenant.organisationId, "1777", "ASSET")
        tag(cancelled, "SUSPENSE")
        dsl.execute("UPDATE public.gl_account SET status = 'CANCELLED' WHERE id = ?", cancelled)
        threshold(tenant, "SUSPENSE", "50", "APPROVED")
        threshold(tenant, "CLEARING", "50", "PENDING")

        val own = ownAccounts(tenant)

        assertEquals(
            setOf(tenant.debitAccountId to BalanceWatchKind.SUSPENSE),
            own.map { it.accountId to it.watchKind }.toSet(),
            "the pending kind and the cancelled account are not watched",
        )
        assertEquals(BigDecimal("50.000000"), own.single().thresholdAmount)
        assertEquals(CURRENT, own.single().businessDate)
        assertTrue(store.countWatchedAccounts() >= 1)
    }

    @Test
    fun `a tenant with no business date or no approved threshold is not watched`() {
        val noThreshold = tenantWithBalances("watch-none")
        tag(noThreshold.debitAccountId, "SUSPENSE")
        val noDate = fixture.createTenant("watch-no-date")
        tag(noDate.debitAccountId, "SUSPENSE")
        threshold(noDate, "SUSPENSE", "1", "APPROVED")

        assertTrue(ownAccounts(noThreshold).isEmpty())
        assertTrue(ownAccounts(noDate).isEmpty())
    }

    @Test
    fun `the balance is compared strictly to the threshold, a credit balance by its size`() {
        val tenant = tenantWithBalances("watch-compare")
        tag(tenant.debitAccountId, "SUSPENSE")
        tag(tenant.creditAccountId, "CLEARING")

        // The debit account holds +100.00 and the credit account -100.00.
        assertTrue(over(tenant, "SUSPENSE", "99.99", tenant.debitAccountId))
        assertTrue(!over(tenant, "SUSPENSE", "100", tenant.debitAccountId), "equal is within")
        assertTrue(over(tenant, "CLEARING", "99.99", tenant.creditAccountId))
        assertTrue(!over(tenant, "CLEARING", "100.00", tenant.creditAccountId))
    }

    @Test
    fun `the sweep counts an account over its threshold by kind`() {
        val tenant = tenantWithBalances("watch-sweep")
        tag(tenant.debitAccountId, "SUSPENSE")
        threshold(tenant, "SUSPENSE", "10", "APPROVED")

        val tally = sweep.run()

        assertTrue(tally.accounts >= 1, "$tally")
        assertTrue(tally.suspenseOverThreshold >= 1, "$tally")
    }

    // ---- helpers --------------------------------------------------------------------------------

    /** A tenant on [CURRENT] with one balanced journal: 100.00 debit and 100.00 credit. */
    private fun tenantWithBalances(label: String): Tenant {
        val tenant = fixture.createTenant(label)
        dsl
            .insertInto(BUSINESS_DATE)
            .set(BUSINESS_DATE.ORGANISATION_ID, tenant.organisationId)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, CURRENT)
            .set(BUSINESS_DATE.STATUS, "OPEN")
            .onConflict(BUSINESS_DATE.ORGANISATION_ID)
            .doUpdate()
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, CURRENT)
            .execute()
        fixture.inTransaction { journal ->
            val id =
                journal.insertJournalEntry(
                    tenant,
                    businessDate = PERIOD_DAY,
                    postingDate = PERIOD_DAY,
                )
            journal.insertBalancedLines(tenant, id)
        }
        return tenant
    }

    private fun ownAccounts(tenant: Tenant): List<WatchedAccount> =
        store
            .watchedAccounts(Int.MAX_VALUE, 0)
            .filter { it.organisationId == tenant.organisationId }

    /** Whether [accountId] is over a freshly approved [amount] threshold of [kind]. */
    private fun over(
        tenant: Tenant,
        kind: String,
        amount: String,
        accountId: UUID,
    ): Boolean {
        dsl.execute(
            "UPDATE public.balance_watch_threshold SET status = 'SUPERSEDED' " +
                "WHERE organisation_id = ? AND watch_kind = ? AND status = 'APPROVED'",
            tenant.organisationId,
            kind,
        )
        threshold(tenant, kind, amount, "APPROVED")
        val account = ownAccounts(tenant).single { it.accountId == accountId }
        return proof.isOverThreshold(account)
    }

    private fun tag(
        accountId: UUID,
        kind: String,
    ) {
        dsl.execute("UPDATE public.gl_account SET balance_watch = ? WHERE id = ?", kind, accountId)
    }

    private fun threshold(
        tenant: Tenant,
        kind: String,
        amount: String,
        status: String,
    ) {
        val now = OffsetDateTime.now()
        val decidedBy = if (status == "PENDING") null else CHECKER
        dsl.execute(
            "INSERT INTO public.balance_watch_threshold (organisation_id, watch_kind, " +
                "threshold_amount, status, proposed_by, proposed_at, decided_by, decided_at, " +
                "created_at, updated_at) VALUES (?, ?, ?::numeric, ?, ?, ?::timestamptz, " +
                "?::uuid, ?::timestamptz, ?::timestamptz, ?::timestamptz)",
            tenant.organisationId,
            kind,
            amount,
            status,
            MAKER,
            now,
            decidedBy,
            if (decidedBy == null) null else now,
            now,
            now,
        )
    }

    private companion object {
        val MAKER: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
        val CHECKER: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000b2")

        /** Ten days after the fixture's period day. */
        val CURRENT: LocalDate = PERIOD_DAY.plusDays(10)
    }
}
