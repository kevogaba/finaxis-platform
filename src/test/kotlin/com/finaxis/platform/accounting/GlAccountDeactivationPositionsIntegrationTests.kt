package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.reconciliation.LedgerBalanceQuery
import com.finaxis.platform.accounting.config.AccountingProperties
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Deactivation is refused while **any** (branch, currency) series of the account has a balance,
 * not only when the account's tenant-wide total does (#368, controller ruling on COA-07).
 *
 * Deactivation is irreversible, and a branch-scoped trial balance still shows the position of an
 * account that was withdrawn with `+x` at one branch and `-x` at another: only reversing the
 * journals can clear it. So the rule is per series, and these scenarios are exactly the ones a
 * tenant-wide net would let through.
 *
 * The journals are planted with the schema fixture's direct inserts, not posted through the engine:
 * the scenarios need branch and currency combinations, and a posting date arranged relative to the
 * projection's watermark, that the engine would not let a test choose. A series' currency is the
 * **functional** currency the projection is keyed by (`V14`: never the transaction currency), and
 * the engine converts every line into the tenant's single functional currency, so the scenario of
 * two functional currencies is planted with the fixture's inserts too and says so. An account
 * outside the functional currency also has a position in its own currency (#122, ADR 0050
 * decision 10), which the last scenarios plant as the engine would write it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class GlAccountDeactivationPositionsIntegrationTests(
    private val lifecycle: GlAccountLifecycleService,
    private val accounts: GlAccountStore,
    private val projection: DailyBalanceProjectionService,
    private val balances: LedgerBalanceQuery,
    private val properties: AccountingProperties,
    private val dsl: DSLContext,
    engine: PostingEngine,
    postings: PostingTransactionBoundary,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fx = JournalReversalFixture(dsl, engine, tenants, schema, postings)

    // ---- no projection: the whole history is the delta ----------------------------------------

    @Test
    fun `plus x at one branch and minus x at another is refused though the account nets to zero`() {
        val tenant = fx.provisionTenant("positions-branches")
        val other = schema.insertBranch(tenant.organisationId, "BR2")
        plant(tenant, tenant.branchId, DAY, "DEBIT", "100.00")
        plant(tenant, other, DAY, "CREDIT", "100.00")

        // The tenant-wide figure the earlier rule read: zero.
        assertEquals(0, tenantTotal(tenant).signum(), "the net is zero, which is the whole point")
        val refusal = assertFailsWith<ConflictException> { deactivate(tenant) }

        assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION, refusal.code)
        assertTrue("2 " in refusal.safeDetail, "the detail names how many: ${refusal.safeDetail}")
        assertEquals(GlAccountStatus.ACTIVE, statusOf(tenant))
    }

    @Test
    fun `a branch against head office is a position too`() {
        val tenant = fx.provisionTenant("positions-head-office")
        plant(tenant, tenant.branchId, DAY, "DEBIT", "100.00")
        plant(tenant, null, DAY, "CREDIT", "100.00")

        assertEquals(0, tenantTotal(tenant).signum())
        val refusal = assertFailsWith<ConflictException> { deactivate(tenant) }

        assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION, refusal.code)
    }

    @Test
    fun `offsetting functional currencies are refused though their total nets to zero`() {
        // Planted with the fixture's direct inserts: the engine stamps every line with the
        // tenant's one functional currency, so no posting can produce two series of one branch.
        // Each line is in its own header's functional currency, as the agreement key requires,
        // and in its account's transaction currency (KES), as fk_journal_line_account_currency
        // (V48) requires: a series is keyed by the functional currency, never the transaction one.
        val tenant = fx.provisionTenant("positions-currencies")
        plant(tenant, tenant.branchId, DAY, "DEBIT", "100.00", currency = "KES")
        plant(tenant, tenant.branchId, DAY, "CREDIT", "100.00", currency = "USD")

        assertEquals(0, tenantTotal(tenant).signum())
        val refusal = assertFailsWith<ConflictException> { deactivate(tenant) }

        assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION, refusal.code)
        assertTrue("2 " in refusal.safeDetail, "the detail names how many: ${refusal.safeDetail}")
    }

    @Test
    fun `an account that is zero in every series is withdrawn, with its history intact`() {
        val tenant = fx.provisionTenant("positions-zero")
        val other = schema.insertBranch(tenant.organisationId, "BR2")
        plant(tenant, tenant.branchId, DAY, "DEBIT", "100.00")
        plant(tenant, tenant.branchId, DAY.plusDays(1), "CREDIT", "100.00")
        plant(tenant, other, DAY, "CREDIT", "40.00")
        plant(tenant, other, DAY.plusDays(2), "DEBIT", "40.00")

        deactivate(tenant)

        assertEquals(GlAccountStatus.INACTIVE, statusOf(tenant))
    }

    // ---- with a projection: the checkpoint plus the delta ------------------------------------

    @Test
    fun `the same refusal comes from the checkpoint alone`() {
        val tenant = fx.provisionTenant("positions-checkpoint")
        val other = schema.insertBranch(tenant.organisationId, "BR2")
        plant(tenant, tenant.branchId, DAY, "DEBIT", "100.00")
        plant(tenant, other, DAY, "CREDIT", "100.00")
        settle(tenant, DAY)
        // A later build is what puts the watermark beyond the day the positions were recorded on.
        advanceWatermark(tenant, DAY.plusDays(1))

        assertCheckpointLeansOn(tenant, DAY, projectedSeries = 2)
        val refusal = assertFailsWith<ConflictException> { deactivate(tenant) }

        assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION, refusal.code)
        assertTrue("2 " in refusal.safeDetail, "the detail names how many: ${refusal.safeDetail}")
    }

    @Test
    fun `the checkpoint and the delta are compared series by series, not netted`() {
        // The branch-A position is in the checkpoint and the branch-B position in the delta, and
        // together they net to zero. Netting the two halves, or the series, would let this through.
        val tenant = fx.provisionTenant("positions-checkpoint-delta")
        val other = schema.insertBranch(tenant.organisationId, "BR2")
        plant(tenant, tenant.branchId, DAY, "DEBIT", "100.00")
        settle(tenant, DAY)
        advanceWatermark(tenant, DAY.plusDays(1))
        plant(tenant, other, DAY.plusDays(2), "CREDIT", "100.00")

        assertCheckpointLeansOn(tenant, DAY, projectedSeries = 1)
        assertEquals(0, tenantTotal(tenant).signum())
        val refusal = assertFailsWith<ConflictException> { deactivate(tenant) }

        assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION, refusal.code)
        assertTrue("2 " in refusal.safeDetail, "two series, not netted: ${refusal.safeDetail}")
    }

    @Test
    fun `a delta that settles the checkpoint's own series lets the account go`() {
        // The positive control for the two above: a series projected at +100 and then moved by
        // -100 after the watermark is zero, so the delta must be added to the checkpoint's series
        // of the same key and not counted as a series of its own.
        val tenant = fx.provisionTenant("positions-delta-settles")
        plant(tenant, tenant.branchId, DAY, "DEBIT", "100.00")
        settle(tenant, DAY)
        advanceWatermark(tenant, DAY.plusDays(1))
        plant(tenant, tenant.branchId, DAY.plusDays(2), "CREDIT", "100.00")

        assertCheckpointLeansOn(tenant, DAY, projectedSeries = 1)
        deactivate(tenant)

        assertEquals(GlAccountStatus.INACTIVE, statusOf(tenant))
    }

    @Test
    fun `a series projected at zero and moved since is open`() {
        // The checkpoint's row for the series is there and closes at zero (+100 and -100 on the
        // same day), so a reader that treated "zero in the checkpoint" as "nothing to add" would
        // drop the delta of the same key: the only scenario the two above leave unpinned, since
        // theirs project a non-zero closing or a key the checkpoint does not hold at all.
        val tenant = fx.provisionTenant("positions-zero-then-delta")
        plant(tenant, tenant.branchId, DAY, "DEBIT", "100.00")
        plant(tenant, tenant.branchId, DAY, "CREDIT", "100.00")
        settle(tenant, DAY)
        advanceWatermark(tenant, DAY.plusDays(1))
        plant(tenant, tenant.branchId, DAY.plusDays(2), "DEBIT", "30.00")

        assertCheckpointLeansOn(tenant, DAY, projectedSeries = 0)
        assertEquals(1, zeroClosingRows(tenant, DAY), "the series must be projected, at zero")
        val refusal = assertFailsWith<ConflictException> { deactivate(tenant) }

        assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION, refusal.code)
        assertTrue("1 " in refusal.safeDetail, "one series carries it: ${refusal.safeDetail}")
    }

    @Test
    fun `a checkpoint retreated behind a backdated line is zero and the delta carries it`() {
        // Step 4 of ProjectionCheckpointRule: the checkpoint is `min(asOfDate, P - 1)`, P being the
        // earliest posting date of a journal recorded since the build's re-scan start. Here that
        // journal is backdated before the series' only projected row, so the checkpoint retreats
        // to a day the series has no row on: a zero checkpoint, and the whole series (the
        // projected +100 and the backdated -100) in the non-zero journal delta. Taken at the
        // latest projected row instead, the checkpoint would hold +100 and the delta would miss
        // the backdated line, so the account would be refused for a balance it does not carry.
        // What this pins is the checkpoint-retreat rule: a checkpoint on a day the series has no
        // row at all. A row projected at zero and moved since is the other zero checkpoint, and
        // #385's `a series projected at zero and moved since is open` above pins that one.
        val tenant = fx.provisionTenant("positions-retreated-checkpoint")
        plant(tenant, tenant.branchId, DAY, "DEBIT", "100.00")
        settle(tenant, DAY)
        advanceWatermark(tenant, DAY.plusDays(1))
        val backdated = DAY.minusDays(2)
        plant(tenant, tenant.branchId, backdated, "CREDIT", "100.00", recordedOn = FAR_RECORDED)

        val reading =
            balances.readingAsOf(tenant.organisationId, tenant.debitAccountId, null, FAR)
        assertEquals(backdated.minusDays(1), reading.checkpointDate, "the checkpoint retreats")
        assertEquals(0, projectedRows(tenant, backdated.minusDays(1)), "no row of any closing")
        deactivate(tenant)

        assertEquals(GlAccountStatus.INACTIVE, statusOf(tenant))
    }

    // ---- an account outside the functional currency ------------------------------------------

    @Test
    fun `a foreign account at zero in functional terms but holding its own currency is refused`() {
        // 100.00 USD in at 129.5 and 50.00 USD out at 259: 12950.00 KES each way, so every
        // functional series is closed and 50.00 USD is still on the account (ADR 0050 decision
        // 10). Withdrawing it would strand that balance.
        val tenant = fx.provisionTenant("positions-foreign-open")
        val usd = schema.insertAccount(tenant.organisationId, "1030", "ASSET", "USD")
        plantUsd(tenant, usd, "DEBIT", "100.00", "129.5")
        plantUsd(tenant, usd, "CREDIT", "50.00", "259")

        assertEquals(0, balances.signedBalanceAsOf(tenant.organisationId, usd, null, FAR).signum())
        val refusal = assertFailsWith<ConflictException> { deactivate(tenant, usd) }

        assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION, refusal.code)
        assertTrue("USD balance in 1 " in refusal.safeDetail, refusal.safeDetail)
        assertEquals(GlAccountStatus.ACTIVE, accounts.findById(tenant.organisationId, usd)?.status)
    }

    @Test
    fun `a foreign account settled in both currencies is withdrawn`() {
        val tenant = fx.provisionTenant("positions-foreign-settled")
        val usd = schema.insertAccount(tenant.organisationId, "1030", "ASSET", "USD")
        plantUsd(tenant, usd, "DEBIT", "100.00", "129.5")
        plantUsd(tenant, usd, "CREDIT", "100.00", "129.5")

        deactivate(tenant, usd)

        assertEquals(
            GlAccountStatus.INACTIVE,
            accounts.findById(tenant.organisationId, usd)?.status,
        )
    }

    // ---- helpers ------------------------------------------------------------------------------

    /** Every projection row of the account on [day], whatever it closes at. */
    private fun projectedRows(
        tenant: JournalReversalFixture.Tenant,
        day: LocalDate,
    ): Int? =
        dsl
            .fetchOne(
                "SELECT count(*) FROM gl_account_daily_balance WHERE organisation_id = ? " +
                    "AND gl_account_id = ? AND posting_date = ?",
                tenant.organisationId,
                tenant.debitAccountId,
                day,
            )?.get(0, Int::class.java)

    /** The projection rows of the account on [day] that close at exactly zero. */
    private fun zeroClosingRows(
        tenant: JournalReversalFixture.Tenant,
        day: LocalDate,
    ): Int? =
        dsl
            .fetchOne(
                "SELECT count(*) FROM gl_account_daily_balance WHERE organisation_id = ? " +
                    "AND gl_account_id = ? AND posting_date = ? AND closing_signed_functional = 0",
                tenant.organisationId,
                tenant.debitAccountId,
                day,
            )?.get(0, Int::class.java)

    private fun deactivate(
        tenant: JournalReversalFixture.Tenant,
        account: UUID = tenant.debitAccountId,
    ) {
        fx.inContext(tenant, MAKER) {
            lifecycle.deactivate(
                GlAccountTransitionCommand(
                    tenant.organisationId,
                    account,
                    MAKER,
                    "Retired",
                ),
            )
        }
    }

    private fun statusOf(tenant: JournalReversalFixture.Tenant) =
        accounts.findById(tenant.organisationId, tenant.debitAccountId)?.status

    /** The account's tenant-wide net, which is what the earlier rule compared with zero. */
    private fun tenantTotal(tenant: JournalReversalFixture.Tenant): BigDecimal =
        balances.signedBalanceAsOf(tenant.organisationId, tenant.debitAccountId, null, FAR)

    /**
     * Proves the scenario reads from the projection, so the checkpoint path is not vacuous: the
     * checkpoint is taken on [day], the day the positions were recorded on, and the projection
     * itself holds [projectedSeries] non-zero series on that day. What the checkpoint holds is
     * therefore not in the journal delta (which starts after [day]), so a reader that dropped the
     * checkpoint, or retreated it behind [day], would answer differently.
     */
    private fun assertCheckpointLeansOn(
        tenant: JournalReversalFixture.Tenant,
        day: LocalDate,
        projectedSeries: Int,
    ) {
        val reading =
            balances.readingAsOf(tenant.organisationId, tenant.debitAccountId, null, FAR)
        assertEquals(day, reading.checkpointDate, "the balance must come from a checkpoint")
        val projected =
            dsl
                .fetchOne(
                    "SELECT count(*) FROM gl_account_daily_balance WHERE organisation_id = ? " +
                        "AND gl_account_id = ? AND posting_date = ? " +
                        "AND closing_signed_functional <> 0",
                    tenant.organisationId,
                    tenant.debitAccountId,
                    day,
                )?.get(0, Int::class.java)
        assertEquals(projectedSeries, projected, "the positions must be held by the projection")
    }

    /**
     * One journal against the tenant's `1010` on [side], with the counter-leg on `2010`, in
     * [branchId] (null is head office), dated [day], in [currency] as both the transaction and the
     * functional currency of the journal, recorded on business date [recordedOn] (a later one is
     * a backdated posting).
     */
    @Suppress("LongParameterList")
    private fun plant(
        tenant: JournalReversalFixture.Tenant,
        branchId: UUID?,
        day: LocalDate,
        side: String,
        amount: String,
        currency: String = "KES",
        account: UUID = tenant.debitAccountId,
        recordedOn: LocalDate = day,
    ) {
        val money = BigDecimal(amount)
        val fixtureTenant =
            JournalSchemaFixture.Tenant(
                organisationId = tenant.organisationId,
                branchId = tenant.branchId,
                fiscalPeriodId = tenant.periodId,
                debitAccountId = account,
                creditAccountId = tenant.creditAccountId,
            )
        val counter = if (side == "DEBIT") "CREDIT" else "DEBIT"
        schema.inTransaction { journal ->
            val entryId =
                journal.insertJournalEntry(
                    fixtureTenant,
                    totalDebit = money,
                    totalCredit = money,
                    branchId = branchId,
                    businessDate = recordedOn,
                    postingDate = day,
                    currencyCode = ACCOUNT_CURRENCY,
                    functionalCurrencyCode = currency,
                )
            journal.insertJournalLine(
                fixtureTenant,
                entryId,
                lineNumber = 1,
                glAccountId = account,
                direction = side,
                amount = money,
                postingDate = day,
                branchId = branchId,
                currencyCode = ACCOUNT_CURRENCY,
                functionalCurrencyCode = currency,
            )
            journal.insertJournalLine(
                fixtureTenant,
                entryId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = counter,
                amount = money,
                postingDate = day,
                branchId = branchId,
                currencyCode = ACCOUNT_CURRENCY,
                functionalCurrencyCode = currency,
            )
        }
    }

    /**
     * One mixed journal on [DAY] under a KES header: [amount] USD on [usdAccount] on [side] at
     * [rate], against its functional value in KES on the tenant's `2010`.
     */
    private fun plantUsd(
        tenant: JournalReversalFixture.Tenant,
        usdAccount: UUID,
        side: String,
        amount: String,
        rate: String,
    ) {
        val usd = BigDecimal(amount)
        val functional = usd.multiply(BigDecimal(rate))
        val fixtureTenant =
            JournalSchemaFixture.Tenant(
                organisationId = tenant.organisationId,
                branchId = tenant.branchId,
                fiscalPeriodId = tenant.periodId,
                debitAccountId = usdAccount,
                creditAccountId = tenant.creditAccountId,
            )
        schema.inTransaction { journal ->
            val entryId =
                journal.insertJournalEntry(
                    fixtureTenant,
                    totalDebit = functional,
                    totalCredit = functional,
                    postingDate = DAY,
                    businessDate = DAY,
                )
            journal.insertJournalLine(
                fixtureTenant,
                entryId,
                lineNumber = 1,
                glAccountId = usdAccount,
                direction = side,
                amount = usd,
                functionalAmount = functional,
                exchangeRate = BigDecimal(rate),
                postingDate = DAY,
                currencyCode = "USD",
            )
            journal.insertJournalLine(
                fixtureTenant,
                entryId,
                lineNumber = 2,
                glAccountId = tenant.creditAccountId,
                direction = if (side == "DEBIT") "CREDIT" else "DEBIT",
                amount = functional,
                postingDate = DAY,
            )
        }
    }

    private fun settle(
        tenant: JournalReversalFixture.Tenant,
        day: LocalDate,
    ) = projection.settleDay(tenant.organisationId, day)

    /**
     * Records and settles an unrelated journal on [day] and another on each of the following
     * trailing days, so the projection's watermark moves past the day the scenario's positions were
     * recorded on **and** the as-of read's guard, which starts where the build's re-scan starts
     * (the watermark less the trailing days, the injected `dailyBalanceTrailingDays`, so a run
     * configured with a wider window still plants enough days), starts after it too. Without this
     * the reader would retreat its checkpoint behind the positions and read them from the journal,
     * and the checkpoint path would go unexercised. The earliest spare journal is what the reader
     * then distrusts, so the checkpoint lands on the day before [day].
     */
    private fun advanceWatermark(
        tenant: JournalReversalFixture.Tenant,
        day: LocalDate,
    ) {
        val spare = schema.insertAccount(tenant.organisationId, "1900", "ASSET")
        (0..properties.dailyBalanceTrailingDays).forEach { offset ->
            val spareDay = day.plusDays(offset.toLong())
            plant(tenant, tenant.branchId, spareDay, "DEBIT", "1.00", account = spare)
            settle(tenant, spareDay)
        }
    }

    private companion object {
        val MAKER: UUID = JournalReversalFixture.MAKER

        val DAY: LocalDate = LocalDate.of(2026, 8, 10)

        /** The fixture accounts' currency (`V48`): every planted line's transaction currency. */
        const val ACCOUNT_CURRENCY = "KES"

        /** A business date after every watermark a scenario builds: a journal recorded late. */
        val FAR_RECORDED: LocalDate = DAY.plusDays(30)

        /** Beyond any posting date: every line of the account. */
        val FAR: LocalDate = LocalDate.of(9999, 12, 31)
    }
}
