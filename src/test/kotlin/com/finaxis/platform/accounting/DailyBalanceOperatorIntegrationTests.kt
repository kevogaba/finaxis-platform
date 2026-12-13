package com.finaxis.platform.accounting

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.TestMemberNumbers
import com.finaxis.platform.accounting.application.balances.BalanceKey
import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.balances.DailyBalanceRebuildHistoryService
import com.finaxis.platform.accounting.application.balances.DailyBalanceStore
import com.finaxis.platform.accounting.application.balances.DriftKind
import com.finaxis.platform.accounting.application.balances.ListDailyBalanceRebuildsQuery
import com.finaxis.platform.accounting.application.balances.ProveDailyBalancesQuery
import com.finaxis.platform.accounting.application.balances.RebuildDailyBalancesCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.foundation.ViewCoupledGrants
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_DAILY_BALANCE_REBUILD
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The operator's repair-and-prove surface over the daily-balance projection.
 *
 * Split from `DailyBalanceProjectionIntegrationTests`, which proves what the *build* does. These
 * prove what a person with `reconciliation.run` or `reconciliation.view` can do to it by hand, and
 * the two read differently: nothing here is about a rollover, and everything here is about an
 * authority being exercised, bounded and recorded.
 *
 * The journals are inserted directly rather than posted through the engine, for the same reason the
 * sibling class does it: these tests need business and posting dates the engine would refuse to let
 * them choose.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DailyBalanceOperatorIntegrationTests(
    private val dsl: DSLContext,
    private val projection: DailyBalanceProjectionService,
    private val store: DailyBalanceStore,
    private val history: DailyBalanceRebuildHistoryService,
    private val transactionManager: PlatformTransactionManager,
) {
    private val fixture = JournalSchemaFixture(dsl)

    @Test
    fun `a rebuild's reason is read back by a viewer and never reaches audit_event`() {
        val tenant = fixture.createTenant("projection-rebuild-evidence")
        val day = LocalDate.of(2026, 8, 10)
        val operator =
            actorWith(tenant.organisationId, "evidence", AccountingPermissions.RECONCILIATION_RUN)
        val viewer =
            actorWith(tenant.organisationId, "viewer", AccountingPermissions.RECONCILIATION_VIEW)
        postJournal(tenant, businessDate = day, postingDate = day, amount = "100.000000")
        projection.settleDay(tenant.organisationId, day)
        val first = "Drift proof DP-77 flagged Wanjiru Kamau's teller till, repairing"
        val second = "Second pass after the branch confirmed the till count"

        projection.rebuild(rebuildOf(tenant, day, operator, first))
        projection.rebuild(rebuildOf(tenant, day, operator, second))

        val page =
            history.list(
                ListDailyBalanceRebuildsQuery(
                    organisationId = tenant.organisationId,
                    accountId = tenant.debitAccountId,
                    actorId = viewer,
                    pageSize = 1,
                ),
            )
        assertEquals(2, page.totalItems, "one evidence row per accepted rebuild")
        val latest = page.items.single()
        assertEquals(second, latest.reason, "newest first, and the reason is the operator's text")
        assertEquals(operator, latest.actorId)
        assertEquals(day, latest.fromDate)
        assertEquals(1, latest.seriesRebuilt)
        assertEquals(null, latest.branchId, "the rebuild covered every series of the account")
        assertEquals(
            listOf(first),
            history
                .list(
                    ListDailyBalanceRebuildsQuery(
                        tenant.organisationId,
                        tenant.debitAccountId,
                        viewer,
                        page = 1,
                        pageSize = 1,
                    ),
                ).items
                .map { it.reason },
        )
        assertEquals(
            2,
            rebuildAuditMetadata(tenant.organisationId, "SUCCESS").size,
            "each rebuild is still audited, by its length",
        )
        assertEquals(
            listOf("\"1\"", "\"1\""),
            storedSeriesRebuilt(tenant.organisationId),
            "seriesRebuilt keeps the stored form it had before #386: a JSON string of digits",
        )
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId, first, second)
    }

    @Test
    fun `rebuild evidence is refused without reconciliation view and read only in bounded pages`() {
        val tenant = fixture.createTenant("projection-rebuild-evidence-gate")
        val viewer =
            actorWith(
                tenant.organisationId,
                "gate-viewer",
                AccountingPermissions.RECONCILIATION_VIEW,
            )
        val stranger = actorWith(tenant.organisationId, "evidence-stranger", permissionCode = null)

        assertFailsWith<ForbiddenOperationException> {
            history.list(
                ListDailyBalanceRebuildsQuery(
                    tenant.organisationId,
                    tenant.debitAccountId,
                    stranger,
                ),
            )
        }
        assertFailsWith<InvalidOperationException> {
            history.list(
                ListDailyBalanceRebuildsQuery(
                    tenant.organisationId,
                    tenant.debitAccountId,
                    viewer,
                    page = -1,
                ),
            )
        }
    }

    @Test
    fun `a rebuild's evidence, projection rows and audit row commit or roll back together`() {
        val tenant = fixture.createTenant("projection-rebuild-atomic")
        val day = LocalDate.of(2026, 8, 10)
        val operator =
            actorWith(tenant.organisationId, "atomic", AccountingPermissions.RECONCILIATION_RUN)
        postJournal(tenant, businessDate = day, postingDate = day, amount = "100.000000")
        projection.settleDay(tenant.organisationId, day)
        corrupt(tenant.organisationId, tenant.debitAccountId)
        val harness =
            FinancialTransactionAtomicityFixture(
                dsl,
                transactionManager,
                listOf(
                    FoundationAtomicityProbes.glAccountDailyBalanceRebuildRows(
                        tenant.organisationId,
                    ),
                    FoundationAtomicityProbes.glAccountDailyBalanceRows(tenant.organisationId),
                    FoundationAtomicityProbes.auditEventRows(
                        tenant.organisationId,
                        AccountingAuditActions.DAILY_BALANCE_REBUILD,
                        "SUCCESS",
                    ),
                ),
            )

        harness.assertRollsBackAtomically(IllegalStateException::class) {
            projection.rebuild(rebuildOf(tenant, day, operator, "repair that fails afterwards"))
            check(
                dsl.fetchCount(
                    GL_ACCOUNT_DAILY_BALANCE_REBUILD,
                    GL_ACCOUNT_DAILY_BALANCE_REBUILD.ORGANISATION_ID.eq(tenant.organisationId),
                ) == 1,
            ) { "the evidence row is written inside the rebuild's transaction" }
            error("a failure after the rebuild has written everything")
        }
        assertEquals(
            1,
            store.drift(tenant.organisationId, tenant.debitAccountId, day, day).size,
            "the projection rows rolled back with the evidence: the series is still corrupt",
        )

        harness.assertVisibleOnlyAfterCommit(
            mapOf(
                "gl_account_daily_balance_rebuild" to 1L,
                "audit_event[daily_balance.rebuild, SUCCESS]" to 1L,
            ),
        ) {
            // The fixture commits on a thread of its own, which needs the request scope the
            // permission cache lives in.
            withRequestContext {
                projection.rebuild(rebuildOf(tenant, day, operator, "repair that commits"))
            }
        }
    }

    @Test
    fun `an operator rebuild repairs a corrupted series through the same code path`() {
        val tenant = fixture.createTenant("projection-operator-rebuild")
        val day = LocalDate.of(2026, 8, 10)
        val actor =
            actorWith(tenant.organisationId, "rebuild", AccountingPermissions.RECONCILIATION_RUN)
        postJournal(tenant, businessDate = day, postingDate = day, amount = "100.000000")
        projection.settleDay(tenant.organisationId, day)
        corrupt(tenant.organisationId, tenant.debitAccountId)

        val series =
            projection.rebuild(
                RebuildDailyBalancesCommand(
                    organisationId = tenant.organisationId,
                    accountId = tenant.debitAccountId,
                    fromDate = day,
                    actorId = actor,
                    reason = "operator repair under test",
                ),
            )

        assertEquals(1, series, "one series was projected for this account")
        assertTrue(
            store.drift(tenant.organisationId, tenant.debitAccountId, day, day).isEmpty(),
            "the operator rebuild is the same recompute the routine build runs",
        )
    }

    @Test
    fun `a rebuild with an empty reason is refused, audited as denied and repairs nothing`() {
        assertBlankReasonRefused("empty", "")
    }

    @Test
    fun `a rebuild with a whitespace-only reason is refused the same way`() {
        assertBlankReasonRefused("whitespace", " \t\n ")
    }

    /**
     * The reason is mandatory (`docs/architecture/audit-logging.md`): a blank one is refused with a
     * named failure and recorded `DENIED` in its own transaction, so it outlives the rebuild's
     * rollback, and nothing is rebuilt. A real reason still works afterwards, on the same series,
     * and neither row holds its text.
     */
    private fun assertBlankReasonRefused(
        label: String,
        blankReason: String,
    ) {
        val tenant = fixture.createTenant("projection-rebuild-reason-$label")
        val day = LocalDate.of(2026, 8, 10)
        val actor =
            actorWith(tenant.organisationId, label, AccountingPermissions.RECONCILIATION_RUN)
        postJournal(tenant, businessDate = day, postingDate = day, amount = "100.000000")
        projection.settleDay(tenant.organisationId, day)
        corrupt(tenant.organisationId, tenant.debitAccountId)

        val failure =
            assertFailsWith<InvalidOperationException> {
                projection.rebuild(rebuildOf(tenant, day, actor, blankReason))
            }

        assertEquals(PostingErrorCodes.DAILY_BALANCE_REBUILD_REASON_REQUIRED, failure.code)
        assertEquals(
            1,
            store.drift(tenant.organisationId, tenant.debitAccountId, day, day).size,
            "the series is still corrupt: a refused repair rebuilt nothing",
        )
        assertEquals(
            listOf(mapOf("refusalCode" to PostingErrorCodes.DAILY_BALANCE_REBUILD_REASON_REQUIRED)),
            rebuildAuditMetadata(tenant.organisationId, "DENIED"),
            "one DENIED row, written through the independent path, carrying only the code",
        )
        assertTrue(rebuildAuditMetadata(tenant.organisationId, "SUCCESS").isEmpty())
        assertEquals(
            0,
            dsl.fetchCount(
                GL_ACCOUNT_DAILY_BALANCE_REBUILD,
                GL_ACCOUNT_DAILY_BALANCE_REBUILD.ORGANISATION_ID.eq(tenant.organisationId),
            ),
            "a refused rebuild leaves no evidence of a rebuild",
        )

        val reason = "Operator repair after drift proof $label"
        assertEquals(1, projection.rebuild(rebuildOf(tenant, day, actor, reason)))
        assertTrue(store.drift(tenant.organisationId, tenant.debitAccountId, day, day).isEmpty())
        assertEquals(1, rebuildAuditMetadata(tenant.organisationId, "SUCCESS").size)
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId, reason)
    }

    private fun rebuildOf(
        tenant: JournalSchemaFixture.Tenant,
        fromDate: LocalDate,
        actorId: UUID,
        reason: String,
    ) = RebuildDailyBalancesCommand(
        organisationId = tenant.organisationId,
        accountId = tenant.debitAccountId,
        fromDate = fromDate,
        actorId = actorId,
        reason = reason,
    )

    /** Each successful rebuild row's `seriesRebuilt` exactly as stored, as JSON text. */
    private fun storedSeriesRebuilt(organisationId: UUID): List<String> =
        dsl
            .select(AUDIT_EVENT.METADATA_JSONB)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisationId))
            .and(AUDIT_EVENT.ACTION.eq(AccountingAuditActions.DAILY_BALANCE_REBUILD))
            .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS"))
            .fetch(AUDIT_EVENT.METADATA_JSONB)
            .map { ObjectMapper().readTree(it!!.data()).get("seriesRebuilt").toString() }

    /** The metadata of the tenant's `daily_balance.rebuild` rows with [outcome]. */
    private fun rebuildAuditMetadata(
        organisationId: UUID,
        outcome: String,
    ): List<Map<String, String>> =
        dsl
            .select(AUDIT_EVENT.METADATA_JSONB)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisationId))
            .and(AUDIT_EVENT.ACTION.eq(AccountingAuditActions.DAILY_BALANCE_REBUILD))
            .and(AUDIT_EVENT.OUTCOME.eq(outcome))
            .fetch(AUDIT_EVENT.METADATA_JSONB)
            .mapNotNull { it?.data() }
            .map { json ->
                ObjectMapper().readTree(json).fields().asSequence().associate { (key, value) ->
                    key to value.asText()
                }
            }

    @Test
    fun `a rebuild and a proof each refuse an actor without the reconciliation permission`() {
        val tenant = fixture.createTenant("projection-permissions")
        val day = LocalDate.of(2026, 8, 10)
        val stranger = actorWith(tenant.organisationId, "stranger", permissionCode = null)

        assertFailsWith<ForbiddenOperationException> {
            projection.rebuild(
                RebuildDailyBalancesCommand(
                    organisationId = tenant.organisationId,
                    accountId = tenant.debitAccountId,
                    fromDate = day,
                    actorId = stranger,
                    reason = "operator repair under test",
                ),
            )
        }
        assertFailsWith<ForbiddenOperationException> {
            projection.proveAccount(
                ProveDailyBalancesQuery(
                    organisationId = tenant.organisationId,
                    accountId = tenant.debitAccountId,
                    fromDate = day,
                    toDate = day,
                    actorId = stranger,
                ),
            )
        }
    }

    @Test
    fun `the operator proof reports drift, and refuses a range that ends before it starts`() {
        val tenant = fixture.createTenant("projection-operator-proof")
        val day = LocalDate.of(2026, 8, 10)
        val actor =
            actorWith(tenant.organisationId, "prover", AccountingPermissions.RECONCILIATION_VIEW)
        postJournal(tenant, businessDate = day, postingDate = day, amount = "100.000000")
        projection.settleDay(tenant.organisationId, day)

        assertTrue(
            projection
                .proveAccount(query(tenant.organisationId, tenant.debitAccountId, day, day, actor))
                .isEmpty(),
            "a sound projection proves clean",
        )

        corrupt(tenant.organisationId, tenant.debitAccountId)

        assertEquals(
            1,
            projection
                .proveAccount(query(tenant.organisationId, tenant.debitAccountId, day, day, actor))
                .size,
        )
        assertFailsWith<ConflictException> {
            projection.proveAccount(
                query(tenant.organisationId, tenant.debitAccountId, day, day.minusDays(1), actor),
            )
        }
    }

    @Test
    fun `the proof clamps a range past the build frontier instead of reporting false drift`() {
        val tenant = fixture.createTenant("projection-proof-frontier")
        val built = LocalDate.of(2026, 8, 10)
        val unbuilt = built.plusDays(1)
        val requestedToDate = built.plusDays(5)
        val actor =
            actorWith(tenant.organisationId, "frontier", AccountingPermissions.RECONCILIATION_VIEW)
        postJournal(tenant, businessDate = built, postingDate = built, amount = "100.000000")
        projection.settleDay(tenant.organisationId, built)
        // Recorded on a business date the last build never saw - the projection legitimately has
        // no row for it yet. Without the clamp, the FULL OUTER JOIN behind the proof reports every
        // one of these unbuilt days as MISSING_FROM_PROJECTION: drift that is not drift, just a
        // question the build has not answered yet.
        postJournal(tenant, businessDate = unbuilt, postingDate = unbuilt, amount = "25.000000")
        // Corrupt the day that WAS built, so a clamp that (wrongly) empties the whole range - by
        // inverting `toDate` below `fromDate` instead of narrowing it - cannot pass this test for
        // the wrong reason.
        corrupt(tenant.organisationId, tenant.debitAccountId)

        val drift =
            projection.proveAccount(
                query(tenant.organisationId, tenant.debitAccountId, built, requestedToDate, actor),
            )

        assertEquals(1, drift.size, "the built day is still checked, its corruption still caught")
        assertEquals(built, drift.single().postingDate, "only the built day is in range")
        assertEquals(DriftKind.AMOUNTS_DISAGREE, drift.single().kind)
    }

    @Test
    fun `the proof reports nothing when the whole requested range lies past the frontier`() {
        val tenant = fixture.createTenant("projection-proof-frontier-empty")
        val built = LocalDate.of(2026, 8, 10)
        val unbuilt = built.plusDays(1)
        val actor =
            actorWith(
                tenant.organisationId,
                "frontier-empty",
                AccountingPermissions.RECONCILIATION_VIEW,
            )
        postJournal(tenant, businessDate = built, postingDate = built, amount = "100.000000")
        projection.settleDay(tenant.organisationId, built)
        postJournal(tenant, businessDate = unbuilt, postingDate = unbuilt, amount = "25.000000")

        // fromDate itself is past the frontier - no day in this range has been built yet, so there
        // is nothing here the proof can safely check. It reports nothing rather than treat the
        // journal's own line for `unbuilt` as a MISSING_FROM_PROJECTION defect.
        val drift =
            projection.proveAccount(
                query(
                    tenant.organisationId,
                    tenant.debitAccountId,
                    unbuilt,
                    unbuilt.plusDays(4),
                    actor,
                ),
            )

        assertTrue(drift.isEmpty(), "nothing in an entirely-unbuilt range can be proven either way")
    }

    @Test
    fun `an operator repair never raises the tenant watermark`() {
        val tenant = fixture.createTenant("projection-repair-watermark")
        val built = LocalDate.of(2026, 8, 10)
        val later = LocalDate.of(2026, 8, 20)
        postJournal(tenant, businessDate = built, postingDate = built, amount = "100.000000")
        projection.settleDay(tenant.organisationId, built)
        postJournal(tenant, businessDate = later, postingDate = later, amount = "40.000000")
        val actor =
            actorWith(tenant.organisationId, "repair", AccountingPermissions.RECONCILIATION_RUN)

        projection.rebuild(
            RebuildDailyBalancesCommand(
                organisationId = tenant.organisationId,
                accountId = tenant.debitAccountId,
                fromDate = later,
                actorId = actor,
                reason = "operator repair under test",
            ),
        )

        // fromDate is a posting date an operator chose. Stamping it would assert tenant-wide that
        // journals recorded up to the 20th are projected, which no build has established - and
        // every other account's as-of balance would then silently drop what that claim covers.
        assertEquals(
            built,
            store.projectionWatermark(tenant.organisationId),
            "repairing one account tells the reader nothing new about the rest",
        )
    }

    @Test
    fun `repairing an account with nothing projected rebuilds every branch it moved in`() {
        val tenant = fixture.createTenant("projection-repair-branches")
        val day = LocalDate.of(2026, 8, 10)
        postJournal(tenant, businessDate = day, postingDate = day, amount = "100.000000")
        postJournal(
            tenant,
            businessDate = day,
            postingDate = day,
            amount = "40.000000",
            branchId = null,
        )
        val actor =
            actorWith(tenant.organisationId, "branches", AccountingPermissions.RECONCILIATION_RUN)

        // A null branch is a wildcard to the repair and head office to a projection key. Turning
        // one into the other rebuilds head office alone and reports success.
        val rebuilt =
            projection.rebuild(
                RebuildDailyBalancesCommand(
                    organisationId = tenant.organisationId,
                    accountId = tenant.debitAccountId,
                    fromDate = day,
                    actorId = actor,
                    reason = "operator repair under test",
                ),
            )

        assertEquals(2, rebuilt, "both the branch series and the head-office series are repaired")
        assertEquals(
            BigDecimal("100.000000"),
            closingOf(tenant.organisationId, tenant.debitAccountId, tenant.branchId, day),
        )
        assertEquals(
            BigDecimal("40.000000"),
            closingOf(tenant.organisationId, tenant.debitAccountId, null, day),
        )
    }

    @Test
    fun `the opening chain proof catches an offset the journal comparison cannot see`() {
        val tenant = fixture.createTenant("projection-chain")
        val day = LocalDate.of(2026, 8, 10)
        postJournal(tenant, businessDate = day, postingDate = day, amount = "100.000000")
        projection.settleDay(tenant.organisationId, day)
        val actor =
            actorWith(tenant.organisationId, "chain", AccountingPermissions.RECONCILIATION_VIEW)

        // Displace the opening balance only. Debit, credit and line count still match the journal
        // exactly, so the day-at-a-time proof has nothing to report - while every closing balance
        // this series will ever answer is now out by five.
        dsl
            .update(GL_ACCOUNT_DAILY_BALANCE)
            .set(
                GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_FUNCTIONAL,
                BigDecimal("5.000000"),
            ).set(
                GL_ACCOUNT_DAILY_BALANCE.OPENING_SIGNED_ACCOUNT_CURRENCY,
                BigDecimal("5.000000"),
            ).where(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID.eq(tenant.organisationId))
            .and(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID.eq(tenant.debitAccountId))
            .execute()

        assertTrue(
            projection
                .proveAccount(query(tenant.organisationId, tenant.debitAccountId, day, day, actor))
                .isEmpty(),
            "the journal comparison sees nothing wrong, which is why this proof exists",
        )
        val breaks =
            projection.proveOpeningChain(
                query(tenant.organisationId, tenant.debitAccountId, day, day, actor),
            )
        assertEquals(1, breaks.size, "the first row of a series must open at zero")
        assertEquals(BigDecimal("5.000000"), breaks.single().recordedOpening)
        assertEquals(BigDecimal("0.000000"), breaks.single().expectedOpening)
    }

    private fun query(
        organisationId: UUID,
        accountId: UUID,
        fromDate: LocalDate,
        toDate: LocalDate,
        actorId: UUID,
    ) = ProveDailyBalancesQuery(organisationId, accountId, fromDate, toDate, actorId)

    /** Makes a row disagree with the journal lines it aggregates, the way a defect would. */

    private fun corrupt(
        organisationId: UUID,
        accountId: UUID,
    ) {
        dsl
            .update(GL_ACCOUNT_DAILY_BALANCE)
            .set(GL_ACCOUNT_DAILY_BALANCE.DEBIT_FUNCTIONAL, BigDecimal("999.000000"))
            .set(GL_ACCOUNT_DAILY_BALANCE.DEBIT_ACCOUNT_CURRENCY, BigDecimal("999.000000"))
            .where(GL_ACCOUNT_DAILY_BALANCE.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT_DAILY_BALANCE.GL_ACCOUNT_ID.eq(accountId))
            .execute()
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

    @Suppress("LongParameterList")
    private fun postJournal(
        tenant: JournalSchemaFixture.Tenant,
        businessDate: LocalDate,
        postingDate: LocalDate,
        amount: String,
        debitAccountId: UUID = tenant.debitAccountId,
        creditAccountId: UUID = tenant.creditAccountId,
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
                    businessDate = businessDate,
                    postingDate = postingDate,
                )
            journal.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 1,
                glAccountId = debitAccountId,
                direction = "DEBIT",
                amount = money,
                postingDate = postingDate,
                branchId = branchId,
            )
            journal.insertJournalLine(
                tenant,
                entryId,
                lineNumber = 2,
                glAccountId = creditAccountId,
                direction = "CREDIT",
                amount = money,
                postingDate = postingDate,
                branchId = branchId,
            )
        }
    }

    private fun closingOf(
        organisationId: UUID,
        accountId: UUID,
        branchId: UUID?,
        asOfDate: LocalDate,
    ): BigDecimal =
        store
            .latestRowAsOf(BalanceKey(organisationId, accountId, branchId, "KES"), asOfDate)
            ?.closingSignedFunctional ?: BigDecimal.ZERO
}
