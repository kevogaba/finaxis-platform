package com.finaxis.platform.accounting.application.balances

import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.observability.AccountingTelemetry
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.config.AccountingProperties
import com.finaxis.platform.accounting.support.FakeAccountingPermissionGuard
import com.finaxis.platform.accounting.support.NoAmbientContext
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditEvent
import com.finaxis.platform.common.audit.AuditEventRepository
import com.finaxis.platform.common.audit.AuditOutcome
import com.finaxis.platform.common.audit.AuditService
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.micrometer.observation.ObservationRegistry
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * The projection build meters of `DailyBalanceProjectionService.settleDay` (ADR 0052, decision 1;
 * ADR 0027 names build duration as a #53 signal).
 *
 * A failed settle is recorded `failed` and its exception rethrown as the same instance, because the
 * business-date rollover decides what to do from the type it receives. A settle with nothing to
 * build returns early and counts as `succeeded`. The store and the journal are stubs for the
 * failure and for the empty tenant, so no projection row is read or written.
 */
class DailyBalanceProjectionTelemetryTests {
    private val registry = SimpleMeterRegistry()
    private val telemetry = AccountingTelemetry(registry, ObservationRegistry.NOOP)
    private val store: DailyBalanceStore = mock()
    private val journal: LedgerMovementSource = mock()
    private val tenants: AccountingTenantLookup = mock()
    private val accounts: GlAccountStore = mock()
    private val permissions = FakeAccountingPermissionGuard()
    private val audits = RecordingAudits()
    private val auditService = AuditService(audits, Clock.systemUTC())

    @Test
    fun `a failed settleDay records projection build failed and rethrows`() {
        val failure = IllegalStateException("projection watermark unreadable")
        whenever(tenants.functionalCurrencyOf(ORGANISATION_ID)) doReturn "GBP"
        whenever(store.projectionWatermark(any())) doThrow failure

        val thrown =
            assertFailsWith<IllegalStateException> {
                service().settleDay(ORGANISATION_ID, BUSINESS_DATE)
            }

        assertSame(failure, thrown)
        assertEquals(1.0, builds("settle_day", "failed"))
        assertEquals(0.0, buildsOrZero("settle_day", "succeeded"))
        assertEquals(1L, buildDurations("settle_day", "failed"))
    }

    @Test
    fun `a settleDay refused by an accounting control records failed, not refused`() {
        // No caller is there to blame for a rollover's settle, so its refusal is a failed build.
        whenever(tenants.functionalCurrencyOf(ORGANISATION_ID)) doReturn null

        val thrown =
            assertFailsWith<ConflictException> {
                service().settleDay(ORGANISATION_ID, BUSINESS_DATE)
            }

        assertEquals(PostingErrorCodes.FUNCTIONAL_CURRENCY_UNAVAILABLE, thrown.code)
        assertEquals(1.0, builds("settle_day", "failed"))
        assertEquals(0.0, buildsOrZero("settle_day", "refused"))
        assertEquals(0.0, buildsOrZero("settle_day", "succeeded"))
    }

    @Test
    fun `a settleDay with nothing to build records projection build succeeded`() {
        whenever(tenants.functionalCurrencyOf(ORGANISATION_ID)) doReturn "GBP"
        whenever(store.projectionWatermark(any())) doReturn null
        whenever(journal.earliestBusinessDate(ORGANISATION_ID)) doReturn null

        service().settleDay(ORGANISATION_ID, BUSINESS_DATE)

        assertEquals(1.0, builds("settle_day", "succeeded"))
        assertEquals(0.0, buildsOrZero("settle_day", "failed"))
    }

    @Test
    fun `a rebuild refused for a blank reason records refused and writes the denied audit row`() {
        whenever(tenants.functionalCurrencyOf(ORGANISATION_ID)) doReturn "GBP"

        assertFailsWith<InvalidOperationException> {
            service().rebuild(
                RebuildDailyBalancesCommand(
                    organisationId = ORGANISATION_ID,
                    accountId = ACCOUNT_ID,
                    branchId = null,
                    fromDate = BUSINESS_DATE,
                    actorId = ACTOR_ID,
                    reason = " ",
                ),
            )
        }

        assertEquals(1.0, builds("rebuild", "refused"))
        assertEquals(0.0, buildsOrZero("rebuild", "failed"))
        assertEquals(AuditOutcome.DENIED, audits.saved.single().outcome)
    }

    /** Collects the audit rows written, so a refusal's DENIED row can be read back. */
    private class RecordingAudits : AuditEventRepository {
        val saved = mutableListOf<AuditEvent>()

        override fun save(event: AuditEvent) {
            saved += event
        }
    }

    private fun service() =
        DailyBalanceProjectionService(
            store,
            journal,
            DailyBalanceProjectionLock { },
            tenants,
            permissions,
            AccountingProperties(),
            Clock.systemUTC(),
            auditService,
            AccountingControls(permissions, NoAmbientContext, auditService),
            mock(),
            accounts,
            telemetry,
        )

    private fun builds(
        kind: String,
        outcome: String,
    ): Double =
        registry
            .get(BUILDS)
            .tags("kind", kind, "outcome", outcome)
            .counter()
            .count()

    private fun buildsOrZero(
        kind: String,
        outcome: String,
    ): Double =
        registry
            .find(BUILDS)
            .tags("kind", kind, "outcome", outcome)
            .counter()
            ?.count() ?: 0.0

    private fun buildDurations(
        kind: String,
        outcome: String,
    ): Long =
        registry
            .get(BUILD_DURATION)
            .tags("kind", kind, "outcome", outcome)
            .timer()
            .count()

    private companion object {
        const val BUILDS = "finaxis.accounting.projection.builds"
        const val BUILD_DURATION = "finaxis.accounting.projection.build.duration"
        val ORGANISATION_ID: UUID = UUID.fromString("44444444-4444-4444-4444-444444444444")
        val ACCOUNT_ID: UUID = UUID.fromString("55555555-5555-5555-5555-555555555555")
        val ACTOR_ID: UUID = UUID.fromString("66666666-6666-6666-6666-666666666666")
        val BUSINESS_DATE: LocalDate = LocalDate.of(2026, 8, 10)
    }
}
