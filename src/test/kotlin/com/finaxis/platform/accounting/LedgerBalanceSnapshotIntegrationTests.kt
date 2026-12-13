package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.balances.AccountBalanceQuery
import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.balances.SignedBalances
import com.finaxis.platform.accounting.application.reconciliation.LedgerBalanceQuery
import com.finaxis.platform.accounting.application.reporting.LedgerBalanceSnapshot
import com.finaxis.platform.accounting.application.reporting.LedgerReportingService
import com.finaxis.platform.accounting.application.reporting.TrialBalanceQuery
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.ForeignCurrencyJournals
import com.finaxis.platform.accounting.support.ReportReaderFixture
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The tenant-wide balance read (behind the trial balance and the financial statements) and the
 * per-account reader, each held to a sum taken straight off `journal_line` (BAL-02, BAL-03).
 *
 * A checkpoint rule fails in the one way a trial balance cannot show: a whole balanced journal
 * vanishes, the columns still agree, and the report says it is sound. Until now the per-account
 * reader had tests for the hazards and the bulk read did not, so this runs **the same scenarios
 * through both** and ties both to a raw oracle that uses no projection:
 *
 * - a posting backdated onto an already-projected day, recorded after the build;
 * - a straggler, business-dated behind the watermark, committed after the build that would have
 *   caught it (BAL-02: it must be in the balance before the next build, and counted once after);
 * - head-office (null-branch) postings beside a named branch's;
 * - a named branch's balance with a projection;
 * - the trial balance itself, the report a person reads, over the same late journals;
 * - a foreign-currency account's balance in its own currency (#443, ADR 0053 decision 4), through
 *   the per-account reader, against `SUM(amount)` taken off `journal_line`, over every one of the
 *   scenarios above.
 *
 * The oracle is the point of the comparison: both reads share the rule now, so agreeing with each
 * other would prove nothing, and the number they must equal is the one the journal holds.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class LedgerBalanceSnapshotIntegrationTests(
    private val dsl: DSLContext,
    private val snapshot: LedgerBalanceSnapshot,
    private val reader: LedgerBalanceQuery,
    private val accountBalances: AccountBalanceQuery,
    private val projection: DailyBalanceProjectionService,
    private val reports: LedgerReportingService,
) {
    private val fixture = JournalSchemaFixture(dsl)
    private val readers = ReportReaderFixture(dsl)
    private val foreign = ForeignCurrencyJournals(fixture)

    @Test
    fun `a posting backdated onto a projected day after the build is in both balances`() {
        val tenant = fixture.createTenant("snapshot-backdated")
        post(tenant, business = FIRST, posting = FIRST, amount = "100")
        projection.settleDay(tenant.organisationId, FIRST)
        post(tenant, business = SECOND, posting = SECOND, amount = "40")
        projection.settleDay(tenant.organisationId, SECOND)

        // Recorded on the third day, dated on the first: behind every projected row.
        post(tenant, business = THIRD, posting = FIRST, amount = "7")

        assertAgrees(tenant, null, SECOND)
        assertAgrees(tenant, null, FIRST)
        assertEquals(
            BigDecimal("147"),
            tenantWide(tenant, null, SECOND)[tenant.debitAccountId]?.stripTrailingZeros(),
            "100 and 40 projected, and the 7 backdated into the first day",
        )
    }

    @Test
    fun `a straggler behind the watermark is in the balance at once and counted once later`() {
        val tenant = fixture.createTenant("snapshot-straggler")
        post(tenant, business = FIRST, posting = FIRST, amount = "100")
        projection.settleDay(tenant.organisationId, FIRST)
        post(tenant, business = SECOND, posting = SECOND, amount = "40")
        projection.settleDay(tenant.organisationId, SECOND)

        // Business-dated on the FIRST day but committing only now, after both of that day's builds:
        // the build for the third day re-scans one day behind the watermark and will catch it.
        // Until then it is in no projection row, and a guard that started at the watermark (the
        // second day) would not look at it either, so the checkpoint would be taken after its
        // posting date and the balance would omit it (BAL-02).
        post(tenant, business = FIRST, posting = FIRST, amount = "7")

        assertAgrees(tenant, null, SECOND)
        assertEquals(
            BigDecimal("147"),
            tenantWide(tenant, null, SECOND)[tenant.debitAccountId]?.stripTrailingZeros(),
            "omitted by a guard narrower than the build's window",
        )
        assertEquals(
            BigDecimal("147"),
            reader
                .signedBalanceAsOf(tenant.organisationId, tenant.debitAccountId, null, SECOND)
                .stripTrailingZeros(),
            "the per-account reader reads the same rule",
        )

        projection.settleDay(tenant.organisationId, THIRD)

        assertAgrees(tenant, null, SECOND)
        assertEquals(
            BigDecimal("147"),
            tenantWide(tenant, null, SECOND)[tenant.debitAccountId]?.stripTrailingZeros(),
            "now in the projection, and not also in the delta",
        )
        assertEquals(
            BigDecimal("147"),
            reader
                .signedBalanceAsOf(tenant.organisationId, tenant.debitAccountId, null, THIRD)
                .stripTrailingZeros(),
        )
    }

    @Test
    fun `a trial balance counts journals recorded behind its projection, branch and head office`() {
        // The report is what a person reads, and a whole balanced journal missing from it is the
        // one failure its balanced check cannot see: the opening column would still agree with
        // itself.
        val tenant = fixture.createTenant("snapshot-trial-balance")
        val actor = readers.reader(tenant.organisationId, "behind")
        post(tenant, business = FIRST, posting = FIRST, amount = "100")
        projection.settleDay(tenant.organisationId, FIRST)
        post(tenant, business = SECOND, posting = FIRST, amount = "7")
        post(tenant, business = SECOND, posting = FIRST, amount = "3", branchId = null)

        fun openingOf(branchId: UUID?) =
            reports
                .trialBalance(
                    TrialBalanceQuery(
                        organisationId = tenant.organisationId,
                        actorId = actor,
                        branchId = branchId,
                        fromDate = SECOND,
                        toDate = SECOND,
                    ),
                ).lines
                .single { it.accountId == tenant.debitAccountId }
                .openingSigned

        assertEquals(
            BigDecimal("110.000000"),
            openingOf(null),
            "100 projected, 7 into the branch and 3 into head office behind it",
        )
        assertEquals(
            BigDecimal("107.000000"),
            openingOf(tenant.branchId),
            "the branch's own 100 and 7; head office's 3 belongs to no branch",
        )
    }

    @Test
    fun `head-office postings are counted beside a branch's, projected and late`() {
        val tenant = fixture.createTenant("snapshot-head-office")
        post(tenant, business = FIRST, posting = FIRST, amount = "100", branchId = null)
        post(tenant, business = FIRST, posting = FIRST, amount = "25")
        projection.settleDay(tenant.organisationId, FIRST)
        post(tenant, business = SECOND, posting = SECOND, amount = "40", branchId = null)
        projection.settleDay(tenant.organisationId, SECOND)
        // A head-office correction recorded later, dated behind the projection.
        post(tenant, business = THIRD, posting = FIRST, amount = "3", branchId = null)

        assertAgrees(tenant, null, SECOND)
        assertAgrees(tenant, tenant.branchId, SECOND)
        assertEquals(
            BigDecimal("168"),
            tenantWide(tenant, null, SECOND)[tenant.debitAccountId]?.stripTrailingZeros(),
            "a tenant-wide balance is head office (143) and the branch (25)",
        )
        assertEquals(
            BigDecimal("25"),
            tenantWide(
                tenant,
                tenant.branchId,
                SECOND,
            )[tenant.debitAccountId]?.stripTrailingZeros(),
            "a named branch never counts head office",
        )
    }

    @Test
    fun `a named branch's projected balance counts that branch only, late arrival too`() {
        val tenant = fixture.createTenant("snapshot-branch")
        val other = fixture.insertBranch(tenant.organisationId, "BR2")
        post(tenant, business = FIRST, posting = FIRST, amount = "100")
        post(tenant, business = FIRST, posting = FIRST, amount = "30", branchId = other)
        projection.settleDay(tenant.organisationId, FIRST)
        post(tenant, business = SECOND, posting = SECOND, amount = "40", branchId = other)
        projection.settleDay(tenant.organisationId, SECOND)
        post(tenant, business = THIRD, posting = FIRST, amount = "7", branchId = other)
        post(tenant, business = THIRD, posting = SECOND, amount = "5")

        assertAgrees(tenant, tenant.branchId, SECOND)
        assertAgrees(tenant, other, SECOND)
        assertAgrees(tenant, null, SECOND)
        assertEquals(
            BigDecimal("77"),
            tenantWide(tenant, other, SECOND)[tenant.debitAccountId]?.stripTrailingZeros(),
            "30 projected, 40 projected, and the 7 backdated into the first day",
        )
        assertEquals(
            BigDecimal("105"),
            tenantWide(tenant, tenant.branchId, SECOND)[tenant.debitAccountId]
                ?.stripTrailingZeros(),
            "the first branch: its own 100 and the 5 recorded late onto the second day",
        )
    }

    @Test
    fun `a foreign account's own-currency balance equals the journal's sum in every scenario`() {
        val tenant = fixture.createTenant("snapshot-own-currency")
        val other = fixture.insertBranch(tenant.organisationId, "BR2")
        val usd = fixture.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        foreign.post(tenant, usd, "100", "129.5", FIRST)
        foreign.post(tenant, usd, "30", "129.5", FIRST, branchId = other)
        foreign.post(tenant, usd, "20", "130", FIRST, branchId = null)
        projection.settleDay(tenant.organisationId, FIRST)
        foreign.post(tenant, usd, "40", "130", SECOND, direction = "CREDIT")
        projection.settleDay(tenant.organisationId, SECOND)

        // Recorded on the third day and dated on the first, at a third rate: behind every
        // projected row, so it is in the delta of both currencies and in neither checkpoint.
        foreign.post(tenant, usd, "7", "131", THIRD, FIRST)
        // A straggler business-dated behind the watermark, committed after its build, in a branch
        // and in head office.
        foreign.post(tenant, usd, "5", "132", FIRST, FIRST, branchId = other)
        foreign.post(tenant, usd, "3", "132", FIRST, FIRST, branchId = null)

        listOf(null, tenant.branchId, other).forEach { branch ->
            listOf(FIRST, SECOND, THIRD).forEach { asOf ->
                assertOwnAgrees(tenant, usd, branch, asOf)
            }
        }
        assertEquals(
            0,
            BigDecimal("125").compareTo(
                accountBalances
                    .balancesAsOf(
                        tenant.organisationId,
                        usd,
                        null,
                        SECOND,
                    ).accountCurrency,
            ),
            "100 + 30 + 20 - 40 + 7 + 5 + 3, in USD, whatever the rates",
        )

        projection.settleDay(tenant.organisationId, THIRD)
        listOf(null, tenant.branchId, other).forEach { branch ->
            listOf(FIRST, SECOND, THIRD).forEach { asOf ->
                assertOwnAgrees(tenant, usd, branch, asOf)
            }
        }
    }

    @Test
    fun `a functional account's own-currency balance is its functional balance`() {
        val tenant = fixture.createTenant("snapshot-own-currency-functional")
        post(tenant, business = FIRST, posting = FIRST, amount = "100")
        projection.settleDay(tenant.organisationId, FIRST)
        post(tenant, business = SECOND, posting = FIRST, amount = "7")

        val reading =
            accountBalances.balancesAsOf(
                tenant.organisationId,
                tenant.debitAccountId,
                null,
                SECOND,
            )

        assertEquals(0, BigDecimal("107").compareTo(reading.functional))
        assertEquals(0, reading.functional.compareTo(reading.accountCurrency))
    }

    /** Both figures of the per-account reader equal the journal's sums, `amount` and functional. */
    private fun assertOwnAgrees(
        tenant: JournalSchemaFixture.Tenant,
        accountId: UUID,
        branchId: UUID?,
        asOf: LocalDate,
    ) {
        val reading = accountBalances.balancesAsOf(tenant.organisationId, accountId, branchId, asOf)
        val own = ownOracle(tenant.organisationId, accountId, branchId, asOf)
        val functional = oracle(tenant.organisationId, branchId, asOf)[accountId] ?: BigDecimal.ZERO
        assertEquals(
            0,
            own.compareTo(reading.accountCurrency),
            "own currency of $accountId (branch $branchId, as of $asOf): journal $own, read " +
                reading.accountCurrency,
        )
        assertEquals(
            0,
            functional.compareTo(reading.functional),
            "functional of $accountId (branch $branchId, as of $asOf)",
        )
        // The tenant-wide read of the same account, from the same journal.
        val bulk = snapshot.balancesAsOf(tenant.organisationId, branchId, "KES", asOf)
        val tenantWide = bulk[accountId] ?: SignedBalances(BigDecimal.ZERO, BigDecimal.ZERO)
        assertEquals(
            0,
            own.compareTo(tenantWide.accountCurrency),
            "tenant-wide own currency of $accountId (branch $branchId, as of $asOf)",
        )
        assertEquals(
            0,
            functional.compareTo(tenantWide.functional),
            "tenant-wide functional of $accountId (branch $branchId, as of $asOf)",
        )
    }

    /** The journal's own signed `amount` for one account up to [asOf]: no projection. */
    private fun ownOracle(
        organisationId: UUID,
        accountId: UUID,
        branchId: UUID?,
        asOf: LocalDate,
    ): BigDecimal =
        dsl
            .select(
                DSL.coalesce(
                    DSL.sum(
                        DSL
                            .`when`(JOURNAL_LINE.DIRECTION.eq("DEBIT"), JOURNAL_LINE.AMOUNT)
                            .otherwise(JOURNAL_LINE.AMOUNT.neg()),
                    ),
                    BigDecimal.ZERO,
                ),
            ).from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(accountId))
            .and(JOURNAL_LINE.POSTING_DATE.le(asOf))
            .and(branchId?.let { JOURNAL_LINE.BRANCH_ID.eq(it) } ?: DSL.noCondition())
            .fetchOne(0, BigDecimal::class.java) ?: BigDecimal.ZERO

    /** Both reads, for the tenant or one branch, equal the journal's own sum for every account. */
    private fun assertAgrees(
        tenant: JournalSchemaFixture.Tenant,
        branchId: UUID?,
        asOf: LocalDate,
    ) {
        val raw = oracle(tenant.organisationId, branchId, asOf)
        val bulk = tenantWide(tenant, branchId, asOf)
        (raw.keys + bulk.keys).forEach { accountId ->
            assertEquals(
                0,
                (raw[accountId] ?: BigDecimal.ZERO).compareTo(bulk[accountId] ?: BigDecimal.ZERO),
                "the tenant-wide read of $accountId (branch $branchId, as of $asOf) must equal " +
                    "the journal's sum ${raw[accountId]}, got ${bulk[accountId]}",
            )
            assertEquals(
                0,
                (raw[accountId] ?: BigDecimal.ZERO)
                    .compareTo(
                        reader.signedBalanceAsOf(tenant.organisationId, accountId, branchId, asOf),
                    ),
                "the per-account reader of $accountId (branch $branchId, as of $asOf) must " +
                    "equal the journal's sum ${raw[accountId]}",
            )
        }
    }

    private fun tenantWide(
        tenant: JournalSchemaFixture.Tenant,
        branchId: UUID?,
        asOf: LocalDate,
    ): Map<UUID, BigDecimal> =
        snapshot
            .balancesAsOf(tenant.organisationId, branchId, "KES", asOf)
            .mapValues { it.value.functional }

    /** The journal's own signed sum per account up to [asOf]: no projection, no checkpoint. */
    private fun oracle(
        organisationId: UUID,
        branchId: UUID?,
        asOf: LocalDate,
    ): Map<UUID, BigDecimal> =
        dsl
            .select(JOURNAL_LINE.GL_ACCOUNT_ID, DSL.sum(JOURNAL_LINE.SIGNED_FUNCTIONAL_AMOUNT))
            .from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_LINE.POSTING_DATE.le(asOf))
            .and(branchId?.let { JOURNAL_LINE.BRANCH_ID.eq(it) } ?: DSL.noCondition())
            .groupBy(JOURNAL_LINE.GL_ACCOUNT_ID)
            .fetch()
            .associate { it.value1()!! to (it.value2() ?: BigDecimal.ZERO) }

    @Suppress("LongParameterList")
    private fun post(
        tenant: JournalSchemaFixture.Tenant,
        business: LocalDate,
        posting: LocalDate,
        amount: String,
        branchId: UUID? = tenant.branchId,
    ) {
        val money = BigDecimal(amount)
        fixture.inTransaction { journal ->
            val entryId =
                journal.insertJournalEntry(
                    tenant,
                    totalDebit = money,
                    totalCredit = money,
                    branchId = branchId,
                    businessDate = business,
                    postingDate = posting,
                )
            journal.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 1,
                glAccountId = tenant.debitAccountId,
                direction = "DEBIT",
                amount = money,
                postingDate = posting,
                branchId = branchId,
            )
            journal.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = "CREDIT",
                amount = money,
                postingDate = posting,
                branchId = branchId,
            )
        }
    }

    private companion object {
        val FIRST: LocalDate = LocalDate.of(2026, 8, 10)
        val SECOND: LocalDate = FIRST.plusDays(1)
        val THIRD: LocalDate = SECOND.plusDays(1)
    }
}
