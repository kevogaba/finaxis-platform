package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.AccountingBusinessDate
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerAggregate
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.config.AccountingProperties
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.support.FakeAccountingPermissionGuard
import com.finaxis.platform.accounting.support.FakeReconciliationRunStore
import com.finaxis.platform.accounting.support.NoAmbientContext
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.AuditSeverity
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a reconciliation's tolerance is, where it comes from and what a run says about it (#362).
 *
 * A tolerance is policy and never input: the run command has no field for it, the deployment's
 * `finaxis.accounting.reconciliation-tolerance` is capped, and a run that used it to accept a
 * non-zero difference is named on its evidence row, audited and counted. The rest of the service's
 * decisions are [ControlAccountReconciliationServiceTests]'.
 */
class ControlAccountReconciliationToleranceTests {
    private val clock = Clock.fixed(NOW, ZoneOffset.UTC)
    private val accounts = FakeControlAccountStore()
    private val ledger = RecordingLedgerBalanceQuery()
    private val snapshots = RecordingProofSnapshot()
    private val runs = FakeReconciliationRunStore(clock)
    private val tenants = FakeReconciliationTenantLookup()
    private val businessDates = FakeReconciliationBusinessDateLookup()
    private val permissions = FakeAccountingPermissionGuard()
    private val audits = RecordingReconciliationAuditRepository()
    private val provider =
        RecordingProofProvider(PROVIDER_NAME, ControlSubledgerKind.SAVINGS_DEPOSITS)
    private val service = serviceWith(BigDecimal.ZERO)

    @BeforeEach
    fun seedTenantAndChart() {
        accounts.put(controlAccount())
        businessDates.current =
            AccountingBusinessDate(ORGANISATION_ID, TODAY, postingAllowed = true)
        ledger.balance = BigDecimal("-1000.000000")
        provider.answer = SubledgerAggregate(BigDecimal("-1000"), CURRENCY, POSITION_COUNT)
        snapshots.snapshotId = SNAPSHOT_ID
    }

    @Test
    fun `a break of 50 is a break, because a run has no tolerance a caller can supply`() {
        ledger.balance = BigDecimal("-950.000000")

        val run = service.run(runCommand())

        // SEC-01: the tolerance used to be a field of the command, so a maker holding only
        // reconciliation.run could pass 50 and record this 50.00 break as MATCHED evidence.
        assertEquals(ReconciliationStatus.BREAK, run.status)
        assertSameAmount("0", run.tolerance)
        assertEquals("EXACT", run.detail["toleranceSource"])
        assertTrue(
            RunReconciliationCommand::class.java.declaredFields.none {
                it.name.contains("tolerance", ignoreCase = true)
            },
            "the command must carry no tolerance: a policy value is not a request field",
        )
        assertTrue(audits.saved.isEmpty(), "an exact-equality verdict needs no tolerance audit")
    }

    @Test
    fun `a configured tolerance never forgives a break larger than the hard ceiling`() {
        val configured =
            serviceWith(tolerance = AccountingProperties.MAXIMUM_RECONCILIATION_TOLERANCE)
        ledger.balance = BigDecimal("-950.000000")

        assertEquals(ReconciliationStatus.BREAK, configured.run(runCommand()).status)
        assertEquals(
            ReconciliationStatus.BREAK,
            configured.runAsSystem(ORGANISATION_ID, ACCOUNT_ID, TODAY).status,
        )
        assertTrue(audits.saved.isEmpty())
    }

    @Test
    fun `the tolerance boundary is compared numerically, not by scale`() {
        provider.answer = SubledgerAggregate(BigDecimal("100"), CURRENCY, POSITION_COUNT)
        val configured = serviceWith(BigDecimal("0.10"))

        // The sub-ledger balance is stored at NUMERIC(23, 6), so the difference here is 0.100000
        // and the tolerance is 0.10. BigDecimal.equals would call those two different numbers.
        assertNotEquals(BigDecimal("0.10"), BigDecimal("0.100000"))
        assertEquals(ReconciliationStatus.MATCHED, verdict(configured, gl = "100.10"))
        assertEquals(ReconciliationStatus.MATCHED, verdict(configured, gl = "100.09"))
        assertEquals(ReconciliationStatus.BREAK, verdict(configured, gl = "100.11"))
        // abs(): a sub-ledger ahead of the ledger is as much of a break as one behind it.
        assertEquals(ReconciliationStatus.MATCHED, verdict(configured, gl = "99.90"))
        assertEquals(ReconciliationStatus.BREAK, verdict(configured, gl = "99.89"))
        // And with the default tolerance, a hundredth is a break.
        assertEquals(ReconciliationStatus.BREAK, verdict(service, gl = "100.01"))
    }

    @Test
    fun `a run that a configured tolerance made matched says so and is audited`() {
        provider.answer = SubledgerAggregate(BigDecimal("-1000"), CURRENCY, POSITION_COUNT)
        ledger.balance = BigDecimal("-999.400000")
        val configured = serviceWith(BigDecimal("0.60"))

        val run = configured.run(runCommand())

        assertEquals(ReconciliationStatus.MATCHED, run.status)
        assertSameAmount("0.60", run.tolerance)
        assertSameAmount("0.6", run.difference.abs())
        assertEquals("CONFIGURED", run.detail["toleranceSource"])
        val audit = audits.saved.single()
        assertEquals(AccountingAuditActions.RECONCILIATION_TOLERANCE_MATCH, audit.action)
        assertEquals(AuditSeverity.HIGH, audit.severity)
        assertEquals("USER", audit.actorType)
        assertEquals(ACTOR_ID.toString(), audit.actorId)
        assertEquals(run.id.toString(), audit.resourceId)
        assertEquals(
            setOf("accountId", "asOfDate", "toleranceSource"),
            audit.metadata.keys,
            "the row names the run, the account, the date and the source; no amount: $audit",
        )
        assertEquals("CONFIGURED", audit.metadata["toleranceSource"])
        assertNull(audit.reason)
    }

    @Test
    fun `a configured tolerance that changed nothing is not audited`() {
        val configured = serviceWith(BigDecimal("0.60"))

        val run = configured.run(runCommand())

        // Equal balances match with or without a tolerance, so no tolerance did the accepting.
        assertEquals(ReconciliationStatus.MATCHED, run.status)
        assertEquals("CONFIGURED", run.detail["toleranceSource"])
        assertTrue(audits.saved.isEmpty(), "audited: $audits")
    }

    @Test
    fun `a scheduled run asks no actor, is attributed to the system and audits as the system`() {
        provider.answer = SubledgerAggregate(BigDecimal("-1000"), CURRENCY, POSITION_COUNT)
        ledger.balance = BigDecimal("-999.400000")
        val configured = serviceWith(BigDecimal("0.60"))

        val run = configured.runAsSystem(ORGANISATION_ID, ACCOUNT_ID, TODAY)

        assertTrue(permissions.checks.isEmpty(), "a scheduled proof has no actor to ask")
        assertEquals(SystemActor.ID, run.runBy)
        assertNull(run.branchId, "a scheduled proof is tenant-wide")
        assertEquals(ReconciliationStatus.MATCHED, run.status)
        val audit = audits.saved.single()
        assertEquals(AccountingAuditActions.RECONCILIATION_TOLERANCE_MATCH, audit.action)
        assertEquals("SYSTEM", audit.actorType)
        assertEquals(SystemActor.ID.toString(), audit.actorId)
        // The system's own row is resolvable by a person: it was run by nobody they could be.
        assertTrue(run.runBy != CHECKER_ID)
    }

    @Test
    fun `the evidence names the ledger checkpoint it leaned on`() {
        ledger.checkpointDate = TODAY.minusDays(3)
        ledger.watermark = TODAY.minusDays(1)

        val run = service.run(runCommand())

        assertEquals(TODAY.minusDays(3).toString(), run.detail["glCheckpointDate"])
        assertEquals(TODAY.minusDays(1).toString(), run.detail["glProjectionWatermark"])

        // With nothing projected the whole balance came from the journal: the checkpoint is named,
        // and there is no watermark to name.
        ledger.watermark = null
        val unprojected = service.run(runCommand())
        assertEquals(TODAY.minusDays(3).toString(), unprojected.detail["glCheckpointDate"])
        assertNull(unprojected.detail["glProjectionWatermark"])
    }

    private fun serviceWith(tolerance: BigDecimal) =
        ControlAccountReconciliationService(
            accounts,
            ledger,
            RecordingAccountBalanceQuery(),
            SubledgerProofProviderRegistry(listOf(provider)),
            snapshots,
            ReconciliationTolerancePolicy(
                AccountingProperties(reconciliationTolerance = tolerance),
            ),
            runs,
            tenants,
            businessDates,
            permissions,
            AuditService(audits, clock),
            PaginationProperties(defaultPageSize = 25, maxPageSize = 100),
            clock,
            AccountingControls(permissions, NoAmbientContext, AuditService(audits, clock)),
        )

    /** The verdict for one general-ledger balance, everything else unchanged. */
    private fun verdict(
        under: ControlAccountReconciliationService,
        gl: String,
    ): ReconciliationStatus {
        ledger.balance = BigDecimal(gl)
        return under.run(runCommand()).status
    }

    private fun runCommand() =
        RunReconciliationCommand(
            organisationId = ORGANISATION_ID,
            actorId = ACTOR_ID,
            accountId = ACCOUNT_ID,
            asOfDate = TODAY,
        )

    private fun controlAccount() =
        GlAccount(
            id = ACCOUNT_ID,
            organisationId = ORGANISATION_ID,
            code = AccountCode("2100"),
            name = "Member deposits",
            accountClass = AccountClass.LIABILITY,
            usage = AccountUsage.POSTABLE,
            status = GlAccountStatus.ACTIVE,
            currencyCode = "KES",
            isControlAccount = true,
            controlSubledgerKind = ControlSubledgerKind.SAVINGS_DEPOSITS,
        )

    /** Numeric comparison, so a `NUMERIC(23, 6)` read-back is not failed for its scale. */
    private fun assertSameAmount(
        expected: String,
        actual: BigDecimal,
    ) {
        assertEquals(0, BigDecimal(expected).compareTo(actual), "expected $expected, got $actual")
    }

    private companion object {
        val ORGANISATION_ID: UUID = UUID.fromString("01990000-0000-7000-8000-0000000000a1")
        val ACTOR_ID: UUID = UUID.fromString("01990000-0000-7000-8000-0000000000b1")
        val CHECKER_ID: UUID = UUID.fromString("01990000-0000-7000-8000-0000000000b3")
        val ACCOUNT_ID: UUID = UUID.fromString("01990000-0000-7000-8000-0000000000c1")
        val TODAY: LocalDate = LocalDate.of(2026, 8, 31)
        val NOW: Instant = Instant.parse("2026-08-31T09:15:00Z")
        const val CURRENCY = "KES"
        const val PROVIDER_NAME = "savings"
        const val SNAPSHOT_ID = "00000003-0000001B-1"
        const val POSITION_COUNT = 42L
    }
}
