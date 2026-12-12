package com.finaxis.platform.accounting.application.balances

import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.config.AccountingProperties
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.support.FakeAccountingPermissionGuard
import com.finaxis.platform.accounting.support.NoAmbientContext
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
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
 * `daily_balance.rebuild` is a CRITICAL operator repair of derived state, and its reason is kept on
 * the rebuild's evidence row (`gl_account_daily_balance_rebuild`, #387), never on the audit row.
 * The documents (`docs/architecture/audit-logging.md`) say a blank one is refused, and the
 * command's own KDoc says it is required and at most 500 characters. These pin that: the refusal
 * is a named application failure and a `DENIED` audit row, raised before the tenant's build lock
 * is taken and before any projection row is read or written, and the row carries the refusal's
 * code and no text.
 *
 * The target (#400) is checked after the reason and before the lock, the account before the
 * branch, so an unknown account and an unknown branch together answer the account's error.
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
    private val rebuilds: DailyBalanceRebuildLog = mock()
    private val accounts: GlAccountStore =
        mock { on { findById(any(), any()) } doReturn mock<GlAccount>() }

    @ParameterizedTest
    @ValueSource(strings = ["", " ", "   ", "\t", "\n", " \t\r\n "])
    fun `a blank reason is refused and recorded before anything is locked or read`(reason: String) {
        val failure =
            assertFailsWith<InvalidOperationException> { service().rebuild(command(reason)) }

        assertEquals(PostingErrorCodes.DAILY_BALANCE_REBUILD_REASON_REQUIRED, failure.code)
        assertTrue(locked.isEmpty(), "the tenant's build lock is not taken for a refused repair")
        verifyNoInteractions(store, journal, tenants, rebuilds, accounts)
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
    fun `a reason longer than its evidence row stores is refused before anything is locked`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                service().rebuild(command("r".repeat(AccountingControls.MAX_REASON_LENGTH + 1)))
            }

        assertEquals(PostingErrorCodes.DAILY_BALANCE_REBUILD_REASON_TOO_LONG, failure.code)
        assertTrue(locked.isEmpty(), "the tenant's build lock is not taken for a refused repair")
        verifyNoInteractions(store, journal, tenants, rebuilds, accounts)
        val denied = audits.saved.single()
        assertEquals(AuditOutcome.DENIED, denied.outcome)
        assertEquals(
            mapOf("refusalCode" to PostingErrorCodes.DAILY_BALANCE_REBUILD_REASON_TOO_LONG),
            denied.metadata,
        )
    }

    @Test
    fun `a refused reason is recorded without the unvalidated branch`() {
        // A made-up branch would fail fk_audit_event_branch and lose the DENIED row.
        assertFailsWith<InvalidOperationException> {
            service().rebuild(
                command("r".repeat(AccountingControls.MAX_REASON_LENGTH + 1), BRANCH_ID),
            )
        }
        assertFailsWith<InvalidOperationException> { service().rebuild(command(" ", BRANCH_ID)) }

        assertEquals(2, audits.saved.size)
        audits.saved.forEach {
            assertEquals(AuditOutcome.DENIED, it.outcome)
            assertNull(it.branchId)
        }
    }

    @Test
    fun `a reason of exactly the stored bound passes the guard and reaches the lock`() {
        val reached = IllegalStateException("stopped at the lock")

        val raised =
            assertFailsWith<IllegalStateException> {
                service { throw reached }.rebuild(
                    command("r".repeat(AccountingControls.MAX_REASON_LENGTH)),
                )
            }

        assertEquals(reached, raised)
    }

    @Test
    fun `the bound counts characters as the column does, not UTF-16 units`() {
        val reached = IllegalStateException("stopped at the lock")
        val emoji = "\uD83D\uDE00"

        val raised =
            assertFailsWith<IllegalStateException> {
                service { throw reached }.rebuild(
                    command(emoji.repeat(AccountingControls.MAX_REASON_LENGTH)),
                )
            }
        assertEquals(reached, raised, "500 code points is 1,000 UTF-16 units and still fits")

        val refused =
            assertFailsWith<InvalidOperationException> {
                service().rebuild(command(emoji.repeat(AccountingControls.MAX_REASON_LENGTH + 1)))
            }
        assertEquals(PostingErrorCodes.DAILY_BALANCE_REBUILD_REASON_TOO_LONG, refused.code)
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

    @Test
    fun `an account the tenant does not have is refused after the reason and before the lock`() {
        val unknown: GlAccountStore = mock()

        val failure =
            assertFailsWith<ResourceNotFoundException> {
                service(accounts = unknown).rebuild(command("repairing drift found by the proof"))
            }

        assertEquals(PostingErrorCodes.GL_ACCOUNT_NOT_FOUND, failure.code)
        assertTrue(locked.isEmpty(), "the tenant's build lock is not taken for an unknown target")
        verifyNoInteractions(store, journal, rebuilds)
        assertTrue(audits.saved.isEmpty(), "a malformed target is refused, not audited")
    }

    @Test
    fun `a branch the tenant does not have is refused before the lock`() {
        // A bare mock answers false: the branch is unknown, or another tenant's (both lookups are
        // tenant-filtered, so the two read alike).
        val failure =
            assertFailsWith<InvalidOperationException> {
                service().rebuild(command("repairing drift found by the proof", BRANCH_ID))
            }

        assertEquals(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION, failure.code)
        assertTrue(locked.isEmpty(), "the tenant's build lock is not taken for a foreign branch")
        verifyNoInteractions(store, journal, rebuilds)
        assertTrue(audits.saved.isEmpty(), "a malformed target is refused, not audited")
    }

    @Test
    fun `the account is checked before the branch, so both unknown answer the account error`() {
        val unknown: GlAccountStore = mock()

        val failure =
            assertFailsWith<ResourceNotFoundException> {
                service(accounts = unknown)
                    .rebuild(command("repairing drift found by the proof", BRANCH_ID))
            }

        assertEquals(PostingErrorCodes.GL_ACCOUNT_NOT_FOUND, failure.code)
        assertTrue(locked.isEmpty())
        verifyNoInteractions(tenants, store, journal, rebuilds)
    }

    @Test
    fun `a branch of the tenant passes the target check and reaches the lock`() {
        val reached = IllegalStateException("stopped at the lock")
        whenever(tenants.branchBelongsTo(ORGANISATION_ID, BRANCH_ID)) doReturn true

        val raised =
            assertFailsWith<IllegalStateException> {
                service { throw reached }
                    .rebuild(command("repairing drift found by the proof", BRANCH_ID))
            }

        assertEquals(reached, raised)
    }

    private fun service(
        accounts: GlAccountStore = this.accounts,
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
        rebuilds,
        accounts,
    )

    private fun command(
        reason: String,
        branchId: UUID? = null,
    ) = RebuildDailyBalancesCommand(
        organisationId = ORGANISATION_ID,
        accountId = ACCOUNT_ID,
        branchId = branchId,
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
        val BRANCH_ID: UUID = UUID.fromString("44444444-4444-4444-4444-444444444444")
    }
}
