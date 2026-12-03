package com.finaxis.platform.accounting.application.balances

import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.config.AccountingProperties
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.support.FakeAccountingPermissionGuard
import com.finaxis.platform.accounting.support.NoAmbientContext
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The reason an operator rebuild of the daily-balance projection must give.
 *
 * `daily_balance.rebuild` is a CRITICAL operator repair of derived state and keeps no operator
 * note, so its reason is recorded nowhere but the operator's own change record - the documents
 * (`docs/architecture/audit-logging.md`) say a blank one is refused, and the command's own KDoc
 * says it is required. These pin that: the refusal is a named application failure and a `DENIED`
 * audit row, raised before the tenant's build lock is taken and before any projection row is read
 * or written, and the row carries the refusal's code and no text.
 *
 * Fakes for the ports whose behaviour matters here (the permission guard, the audit repository,
 * the lock) and bare mocks, asserted untouched, for the ones that must not be reached at all.
 */
class DailyBalanceRebuildReasonTests {
    private val permissions = FakeAccountingPermissionGuard()
    private val audits = RecordingAudits()
    private val auditService = AuditService(audits, Clock.systemUTC())
    private val locked = mutableListOf<UUID>()
    private val store: DailyBalanceStore = mock()
    private val journal: LedgerMovementSource = mock()
    private val tenants: AccountingTenantLookup = mock()

    @ParameterizedTest
    @ValueSource(strings = ["", " ", "   ", "\t", "\n", " \t\r\n "])
    fun `a blank reason is refused and recorded before anything is locked or read`(reason: String) {
        val failure =
            assertFailsWith<InvalidOperationException> { service().rebuild(command(reason)) }

        assertEquals(PostingErrorCodes.DAILY_BALANCE_REBUILD_REASON_REQUIRED, failure.code)
        assertTrue(locked.isEmpty(), "the tenant's build lock is not taken for a refused repair")
        verifyNoInteractions(store, journal, tenants)
        val denied = audits.saved.single()
        assertEquals(AuditOutcome.DENIED, denied.outcome)
        assertEquals(AccountingAuditActions.DAILY_BALANCE_REBUILD, denied.action)
        assertEquals(ACTOR_ID.toString(), denied.actorId)
        assertEquals(ACCOUNT_ID.toString(), denied.resourceId)
        assertEquals(
            mapOf("refusalCode" to PostingErrorCodes.DAILY_BALANCE_REBUILD_REASON_REQUIRED),
            denied.metadata,
            "the row carries the refusal's code and no text",
        )
        assertNull(denied.reason)
    }

    @Test
    fun `the permission is checked before the reason, so a stranger learns nothing about it`() {
        permissions.refuse(AccountingPermissions.RECONCILIATION_RUN)

        assertFailsWith<MissingPermissionException> {
            service().rebuild(command(reason = " "))
        }

        assertTrue(audits.saved.isEmpty(), "an unauthorised caller leaves no reason-refusal row")
        assertTrue(locked.isEmpty())
    }

    @Test
    fun `a reason that says something passes the guard and reaches the lock`() {
        val reached = IllegalStateException("stopped at the lock, which is the point")

        val raised =
            assertFailsWith<IllegalStateException> {
                service { throw reached }.rebuild(command("repairing drift found by the proof"))
            }

        assertEquals(reached, raised, "the guard let a real reason through to the lock")
        assertTrue(audits.saved.isEmpty(), "an accepted reason writes no refusal row")
    }

    private fun service(
        lock: DailyBalanceProjectionLock = DailyBalanceProjectionLock { locked += it },
    ) = DailyBalanceProjectionService(
        store,
        journal,
        lock,
        tenants,
        permissions,
        AccountingProperties(),
        Clock.systemUTC(),
        auditService,
        AccountingControls(permissions, NoAmbientContext, auditService),
    )

    private fun command(reason: String) =
        RebuildDailyBalancesCommand(
            organisationId = ORGANISATION_ID,
            accountId = ACCOUNT_ID,
            fromDate = LocalDate.of(2026, 8, 10),
            actorId = ACTOR_ID,
            reason = reason,
        )

    /** Collects the audit rows written, the refusal's included. */
    private class RecordingAudits : AuditEventRepository {
        val saved = mutableListOf<AuditEvent>()

        override fun save(event: AuditEvent) {
            saved += event
        }
    }

    private companion object {
        val ORGANISATION_ID: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
        val ACCOUNT_ID: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
        val ACTOR_ID: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
    }
}
