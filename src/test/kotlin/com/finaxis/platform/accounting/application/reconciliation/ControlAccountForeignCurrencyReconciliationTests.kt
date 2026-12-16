package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.AccountingBusinessDate
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerAggregate
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.config.AccountingProperties
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.support.FakeAccountingPermissionGuard
import com.finaxis.platform.accounting.support.FakeReconciliationRunStore
import com.finaxis.platform.accounting.support.NoAmbientContext
import com.finaxis.platform.common.audit.AuditService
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
import kotlin.test.assertTrue

/**
 * A control account in a foreign currency is proven in that currency (#446, ADR 0056): the
 * general-ledger side is the account's own-currency balance and the provider is asked for the
 * aggregate in the same currency, so the functional figure, which moves with the rate, is not what
 * is compared. The functional case is [ControlAccountReconciliationServiceTests]'.
 */
class ControlAccountForeignCurrencyReconciliationTests {
    private val clock = Clock.fixed(NOW, ZoneOffset.UTC)
    private val accounts = FakeControlAccountStore()
    private val ledger = RecordingLedgerBalanceQuery()
    private val balances = RecordingAccountBalanceQuery()
    private val snapshots = RecordingProofSnapshot()
    private val tenants = FakeReconciliationTenantLookup()
    private val businessDates = FakeReconciliationBusinessDateLookup()
    private val permissions = FakeAccountingPermissionGuard()
    private val audits = RecordingReconciliationAuditRepository()
    private val provider =
        RecordingProofProvider("savings", ControlSubledgerKind.SAVINGS_DEPOSITS)
    private val service =
        ControlAccountReconciliationService(
            accounts,
            ledger,
            balances,
            SubledgerProofProviderRegistry(listOf(provider)),
            snapshots,
            ReconciliationTolerancePolicy(AccountingProperties()),
            FakeReconciliationRunStore(clock),
            tenants,
            businessDates,
            permissions,
            AuditService(audits, clock),
            PaginationProperties(defaultPageSize = 25, maxPageSize = 100),
            clock,
            AccountingControls(permissions, NoAmbientContext, AuditService(audits, clock)),
        )

    @BeforeEach
    fun seedTenantAndForeignControlAccount() {
        accounts.put(foreignControlAccount())
        businessDates.current =
            AccountingBusinessDate(ORGANISATION_ID, TODAY, postingAllowed = true)
        snapshots.snapshotId = "00000003-0000001B-1"
    }

    @Test
    fun `a foreign control account is proven in its own currency`() {
        balances.accountCurrency = BigDecimal("-250.00")
        provider.answer = SubledgerAggregate(BigDecimal("-250"), "USD", POSITION_COUNT)

        val run = service.run(command())

        assertEquals(ReconciliationStatus.MATCHED, run.status)
        assertEquals("USD", run.currencyCode)
        assertEquals(0, BigDecimal("-250").compareTo(run.glBalance))
        assertEquals("USD", provider.queries.single().currencyCode)
        assertTrue(ledger.calls.isEmpty(), "the functional figure is not the one compared")
        assertEquals(1, balances.calls)
    }

    @Test
    fun `a foreign control account is a break when its own-currency balance differs`() {
        ledger.balance = BigDecimal("-32500.000000")
        balances.accountCurrency = BigDecimal("-250.00")
        provider.answer = SubledgerAggregate(BigDecimal("-240"), "USD", POSITION_COUNT)

        val run = service.run(command())

        assertEquals(ReconciliationStatus.BREAK, run.status)
        assertEquals(0, BigDecimal("-10").compareTo(run.difference))
    }

    private fun command() =
        RunReconciliationCommand(
            organisationId = ORGANISATION_ID,
            actorId = ACTOR_ID,
            accountId = ACCOUNT_ID,
            asOfDate = TODAY,
        )

    private fun foreignControlAccount() =
        GlAccount(
            id = ACCOUNT_ID,
            organisationId = ORGANISATION_ID,
            code = AccountCode("2110"),
            name = "Member deposits USD",
            accountClass = AccountClass.LIABILITY,
            usage = AccountUsage.POSTABLE,
            status = GlAccountStatus.ACTIVE,
            currencyCode = "USD",
            isControlAccount = true,
            controlSubledgerKind = ControlSubledgerKind.SAVINGS_DEPOSITS,
        )

    private companion object {
        val ORGANISATION_ID: UUID = UUID.fromString("01990000-0000-7000-8000-0000000000a1")
        val ACTOR_ID: UUID = UUID.fromString("01990000-0000-7000-8000-0000000000b1")
        val ACCOUNT_ID: UUID = UUID.fromString("01990000-0000-7000-8000-0000000000c1")
        val TODAY: LocalDate = LocalDate.of(2026, 8, 31)
        val NOW: Instant = Instant.parse("2026-08-31T09:15:00Z")
        const val POSITION_COUNT = 42L
    }
}
