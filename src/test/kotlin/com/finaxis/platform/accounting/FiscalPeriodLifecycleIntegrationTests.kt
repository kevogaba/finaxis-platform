package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.adapter.outbound.persistence.FiscalCalendarFixture
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.FiscalPeriodLifecycleService
import com.finaxis.platform.accounting.application.FiscalPeriodStateChangeCommand
import com.finaxis.platform.accounting.application.FiscalPeriodStateStore
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.accounting.support.AccountingReasonRefusals
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.foundation.ViewCoupledGrants
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.FISCAL_PERIOD_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.MEMBERSHIP_PERMISSION
import com.finaxis.platform.jooq.tables.references.PERMISSION
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import io.micrometer.core.instrument.MeterRegistry
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.test.context.TestConstructor
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Open, close, reopen and lock against PostgreSQL, including the controls that make a reopen
 * exceptional rather than routine.
 *
 * The concurrency half — that a close waits for in-flight postings and a posting never lands in a
 * period it observed as closed — is proved by `FiscalPeriodConcurrencyIntegrationTests` against the
 * same lock this service takes. What is proved here is the lifecycle on top of it.
 *
 * **Time comes from an injected clock, not the wall clock** (#394). A tenant's business date is
 * seeded from the application's [Clock] when it is provisioned, and whether a close needs the
 * before-period-end override depends on that date against the fixture's August 2026 period. Read
 * from the wall clock, the suite's outcome depended on the day it ran; [StartingClock] starts every
 * run on [CLOCK_START], after the period ends, and keeps ticking so transition rows stay ordered.
 */
@Import(
    PostgresTestConfiguration::class,
    FiscalPeriodLifecycleIntegrationTests.StartingClock::class,
)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class FiscalPeriodLifecycleIntegrationTests(
    private val lifecycle: FiscalPeriodLifecycleService,
    private val periods: FiscalPeriodStateStore,
    private val dsl: DSLContext,
    private val clock: Clock,
    private val meters: MeterRegistry,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val calendar = FiscalCalendarFixture(dsl)

    /** A clock that starts at [CLOCK_START] and then ticks, replacing the application's. */
    @TestConfiguration(proxyBeanMethods = false)
    class StartingClock {
        /** Primary over the application's `Clock.systemUTC()`, for this suite's context only. */
        @Bean
        @Primary
        fun startingClock(): Clock =
            Clock.offset(Clock.systemUTC(), Duration.between(Instant.now(), CLOCK_START))
    }

    @Test
    fun `the tenant's business date comes from the injected clock, not the wall clock`() {
        val key = provisionPeriod("clock", FiscalPeriodStatus.FUTURE)

        assertEquals(
            LocalDate.ofInstant(CLOCK_START, ZoneOffset.UTC),
            dsl
                .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                .from(BUSINESS_DATE)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(key.organisationId))
                .fetchOne(BUSINESS_DATE.CURRENT_BUSINESS_DATE),
        )
    }

    @Test
    fun `a period opens, closes and locks, and each transition leaves a log row`() {
        // The positive control, and the assertion that matters most beside it: a state change with
        // no history is the audit gap the FSM exists to close, and until this branch the shared
        // executor could not write an accounting log row at all.
        val key = provisionPeriod("open-close", FiscalPeriodStatus.FUTURE)

        withRequestContext { lifecycle.open(command(key, MAKER)) }
        withRequestContext { lifecycle.close(command(key, MAKER, reason = "Month end")) }
        withRequestContext { lifecycle.lock(checkerCommand(key, reason = "Year-end signed off")) }

        assertEquals(FiscalPeriodStatus.LOCKED, statusOf(key))
        assertEquals(
            listOf("OPEN", "CLOSE", "LOCK"),
            transitionNames(key),
            "every transition must be recorded, in order",
        )
    }

    @Test
    fun `every transition leaves an audit row, not only reopen`() {
        // An earlier revision audited reopen alone, so closing or permanently locking a period -
        // the operations that decide what can still be posted and what has been reported - left
        // `audit_event` with nothing. The audit-coverage ratchet reported them as wired because it
        // matched `AccountingPermissions.FISCAL_PERIOD_CLOSE`, which holds the same string as the
        // audit action, in a file that mentioned `auditService` for a different reason.
        val key = provisionPeriod("audit", FiscalPeriodStatus.FUTURE)

        withRequestContext { lifecycle.open(command(key, MAKER, reason = "Period begins")) }
        withRequestContext { lifecycle.close(command(key, MAKER, reason = "Month end")) }
        withRequestContext { checkerCommandFor(key, "Late accrual").let(lifecycle::reopen) }
        withRequestContext { lifecycle.close(command(key, MAKER, reason = "Re-closed")) }
        withRequestContext { checkerCommandFor(key, "Filed").let(lifecycle::lock) }

        assertEquals(
            listOf(
                "fiscal_period.close",
                "fiscal_period.close",
                "fiscal_period.lock",
                "fiscal_period.open",
                "fiscal_period.reopen",
            ),
            auditActionsFor(key).sorted(),
            "each transition audits, and lock is distinguishable from close",
        )
        // The reasons are on the period row and its transition log, which accounting permissions
        // gate. The audit rows, read by audit.view holders and kept for seven years, name the
        // transition and say only how long its reason was (#366).
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            key.organisationId,
            "Period begins",
            "Month end",
            "Late accrual",
            "Re-closed",
            "Filed",
        )
    }

    @Test
    fun `the actor who closed a period cannot also lock it permanently`() {
        // The control the reversible operation had and the irreversible one did not. Nothing
        // transitions out of LOCKED, so one actor closing and then locking would freeze a tenant's
        // books permanently with no second pair of eyes and no recovery short of hand-written SQL.
        val key = provisionPeriod("lock-self", FiscalPeriodStatus.OPEN)
        withRequestContext { lifecycle.close(command(key, MAKER, reason = "Month end")) }

        val failure =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { lifecycle.lock(command(key, MAKER, reason = "Filed")) }
            }

        assertEquals(PostingErrorCodes.PERIOD_SELF_APPROVAL, failure.code)
        assertEquals(FiscalPeriodStatus.CLOSED, statusOf(key), "the period must not be locked")
    }

    @Test
    fun `the reason is written to the period row, not only to the transition log`() {
        // status_reason is the column the ERD documents as "why the period is in its current
        // state"; an earlier revision never wrote it, so it was permanently null while the reason
        // lived only in the log.
        val key = provisionPeriod("reason-column", FiscalPeriodStatus.OPEN)

        withRequestContext { lifecycle.close(command(key, MAKER, reason = "December close")) }

        assertEquals("December close", statusReasonOf(key))
    }

    @Test
    fun `the actor who closed a period cannot reopen it`() {
        // INV-10 with the four codes V5 seeded: no fiscal_period.submit exists, so the checker is
        // established by actor identity against the CLOSE row rather than by a second permission.
        val key = provisionPeriod("self-approval", FiscalPeriodStatus.OPEN)
        withRequestContext { lifecycle.close(command(key, MAKER, reason = "Month end")) }

        val failure =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    lifecycle.reopen(command(key, MAKER, reason = "Correction needed"))
                }
            }

        assertEquals(PostingErrorCodes.PERIOD_SELF_APPROVAL, failure.code)
        assertEquals(FiscalPeriodStatus.CLOSED, statusOf(key), "the period must not have moved")
    }

    @Test
    fun `a different actor may reopen, and the exercise of that authority is audited`() {
        val key = provisionPeriod("reopen", FiscalPeriodStatus.OPEN)
        withRequestContext { lifecycle.close(command(key, MAKER, reason = "Month end")) }

        withRequestContext { lifecycle.reopen(checkerCommand(key, reason = "Late accrual")) }

        assertEquals(FiscalPeriodStatus.OPEN, statusOf(key))
        assertEquals(
            1,
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(key.organisationId)
                    .and(AUDIT_EVENT.ACTION.eq("fiscal_period.reopen")),
            ),
            "a reopen with no audit row is the finding a bank auditor leads with",
        )
    }

    @Test
    fun `a reopen without a reason is refused`() {
        val key = provisionPeriod("reason", FiscalPeriodStatus.OPEN)
        withRequestContext { lifecycle.close(command(key, MAKER, reason = "Month end")) }

        listOf(null, "", "   ").forEach { reason ->
            val failure =
                assertFailsWith<ApplicationException> {
                    withRequestContext { lifecycle.reopen(checkerCommand(key, reason)) }
                }
            assertEquals(PostingErrorCodes.PERIOD_REASON_REQUIRED, failure.code)
        }
        assertEquals(FiscalPeriodStatus.CLOSED, statusOf(key))
    }

    @Test
    fun `a locked period can never be reopened`() {
        // The distinction the whole four-value status set exists for, and the reason the Fineract
        // closure-date model was rejected: a closed period may come back, a locked one may not.
        val key = provisionPeriod("locked", FiscalPeriodStatus.OPEN)
        withRequestContext { lifecycle.close(command(key, MAKER, reason = "Month end")) }
        withRequestContext { lifecycle.lock(checkerCommand(key, reason = "Filed")) }

        // Reopened by the actor who locked rather than the one who closed, so the self-approval
        // control cannot be what refuses this and the assertion is about LOCKED alone.
        val failure =
            assertFailsWith<ApplicationException> {
                withRequestContext { lifecycle.reopen(checkerCommand(key, reason = "Please")) }
            }

        assertEquals(PostingErrorCodes.PERIOD_LOCKED, failure.code)
        assertEquals(FiscalPeriodStatus.LOCKED, statusOf(key))
    }

    @Test
    fun `an illegal transition is refused before anything is written`() {
        // Closing a period that was never opened. The graph refuses it, and the assertion that
        // nothing was logged is what distinguishes "refused" from "half-applied".
        val key = provisionPeriod("illegal", FiscalPeriodStatus.FUTURE)

        val failure =
            assertFailsWith<ApplicationException> {
                withRequestContext { lifecycle.close(command(key, MAKER, reason = "Month end")) }
            }

        assertEquals(PostingErrorCodes.PERIOD_TRANSITION_NOT_ALLOWED, failure.code)
        assertEquals(FiscalPeriodStatus.FUTURE, statusOf(key))
        assertTrue(transitionNames(key).isEmpty(), "a refused transition must leave no log row")
    }

    @Test
    fun `every operation is permission gated and tenant scoped`() {
        val key = provisionPeriod("permission", FiscalPeriodStatus.OPEN)

        assertFailsWith<ForbiddenOperationException> {
            withRequestContext { lifecycle.close(command(key, STRANGER, reason = "Month end")) }
        }
        assertFailsWith<ForbiddenOperationException> {
            withRequestContext { lifecycle.get(key, STRANGER) }
        }
        // A key naming another tenant resolves to nothing rather than to that tenant's period.
        val other = tenants.createActiveOrganisation("period-other", MAKER)
        assertFailsWith<ApplicationException> {
            withRequestContext {
                lifecycle.get(FiscalPeriodKey(other, key.fiscalPeriodId), MAKER)
            }
        }
        assertEquals(FiscalPeriodStatus.OPEN, statusOf(key))
    }

    @Test
    fun `the system actor can neither close nor permanently lock a period`() {
        // Inverted by #364 (COA-05). close() used to go through the ordinary tenant check, which
        // authorises the system-actor sentinel before consulting any grant, and this test pinned
        // that a batch close succeeded. Closing ends posting for a period, so it is a person's
        // act now, as the lock always was; both refusals are the system-actor one.
        val key = provisionPeriod("system-actor", FiscalPeriodStatus.OPEN)

        val close =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    lifecycle.close(command(key, SystemActor.ID, reason = "Batch close"))
                }
            }
        assertEquals(PostingErrorCodes.SYSTEM_ACTOR_REFUSED, close.code)
        assertEquals(FiscalPeriodStatus.OPEN, statusOf(key))

        withRequestContext { lifecycle.close(command(key, MAKER, reason = "Month end")) }
        assertFailsWith<ForbiddenOperationException> {
            withRequestContext { lifecycle.lock(command(key, SystemActor.ID, reason = "Batch")) }
        }
        assertEquals(FiscalPeriodStatus.CLOSED, statusOf(key))
    }

    @Test
    fun `a close reason over 500 characters is refused DENIED and the period stays open`() {
        val key = provisionPeriod("close-too-long", FiscalPeriodStatus.OPEN)
        val tooLong = "r".repeat(AccountingControls.MAX_REASON_LENGTH + 1)

        val refused =
            assertFailsWith<InvalidOperationException> {
                withRequestContext { lifecycle.close(command(key, MAKER, reason = tooLong)) }
            }

        assertEquals(PostingErrorCodes.REASON_TOO_LONG, refused.code)
        assertEquals(FiscalPeriodStatus.OPEN, statusOf(key))
        AccountingReasonRefusals.assertOneDeniedRow(
            dsl,
            key.organisationId,
            "fiscal_period.close",
            PostingErrorCodes.REASON_TOO_LONG,
            key.fiscalPeriodId,
            tooLong,
        )
    }

    @Test
    fun `a close is metered as succeeded, and a refused close as refused`() {
        // The shared context's registry outlives each test, so the assertions read the change.
        val key = provisionPeriod("meter", FiscalPeriodStatus.FUTURE)
        val succeeded = transitionCount("close", "succeeded")
        val refused = transitionCount("close", "refused")

        withRequestContext { lifecycle.open(command(key, MAKER, reason = "Period begins")) }
        assertFailsWith<InvalidOperationException> {
            withRequestContext { lifecycle.close(command(key, MAKER)) }
        }
        withRequestContext { lifecycle.close(command(key, MAKER, reason = "Month end")) }

        assertEquals(succeeded + 1.0, transitionCount("close", "succeeded"))
        assertEquals(refused + 1.0, transitionCount("close", "refused"))
    }

    private fun transitionCount(
        transition: String,
        outcome: String,
    ): Double =
        meters
            .find(PERIOD_TRANSITIONS)
            .tags("transition", transition, "outcome", outcome)
            .counter()
            ?.count() ?: 0.0

    private fun provisionPeriod(
        label: String,
        status: FiscalPeriodStatus,
    ): FiscalPeriodKey {
        val unique = "$label-${UUID.randomUUID()}"
        val organisationId = tenants.createActiveOrganisation("period-$label", MAKER)
        val checker = newChecker(unique)
        checkers[organisationId] = checker
        tenants.grantTenantAdmin(organisationId, checker)
        // Deliberately a direct grant rather than a role. fiscal_period.reopen is absent from
        // every default bundle on purpose - AccountingSeparationOfDutiesPolicyTests asserts that
        // no default role carries a break-glass code - so a tenant that wants it grants it to a
        // named actor. Setting it up here the way a tenant would is what keeps this suite honest
        // about how the control is actually reached.
        grantDirectly(organisationId, checker, AccountingPermissions.FISCAL_PERIOD_REOPEN)
        grantDirectly(organisationId, MAKER, AccountingPermissions.FISCAL_PERIOD_REOPEN)
        return calendar.createPeriod(organisationId, status)
    }

    /**
     * A checker user created fresh for each organisation this suite provisions.
     *
     * Two things this deliberately is not. It is **not** `V4`'s seeded `local.checker`: granting a
     * seeded actor a role in every organisation a suite creates left `FoundationSeedDataTests`
     * seeing eight role assignments where it expected one. And it is **not** one shared user
     * looked up by a fixed username, which was the first fix — that still accumulates one role
     * assignment per organisation per run, so any later count over `user_role_assignment` or
     * `user_organisation_membership` fails depending on how often this suite has run against the
     * container. A user per organisation holds exactly one of each, and nothing accumulates.
     */
    private fun newChecker(label: String): UUID {
        val username = "$CHECKER_USERNAME_PREFIX$label"
        val now = OffsetDateTime.now(clock)
        return dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.USERNAME, username)
            .set(USER_ACCOUNT.EMAIL, "$username@finaxis.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "Fiscal Period Checker")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .returning(USER_ACCOUNT.ID)
            .fetchOne()!!
            .id!!
    }

    /** Grants one permission straight to an actor's membership, as a tenant administrator would. */
    private fun grantDirectly(
        organisationId: UUID,
        actorId: UUID,
        permissionCode: String,
    ) {
        ViewCoupledGrants.grantDirectly(dsl, organisationId, actorId, permissionCode)
    }

    private fun command(
        key: FiscalPeriodKey,
        actorId: UUID,
        reason: String? = null,
    ) = FiscalPeriodStateChangeCommand(key = key, actorId = actorId, reason = reason)

    private fun checkerCommand(
        key: FiscalPeriodKey,
        reason: String? = null,
    ) = command(key, checkers.getValue(key.organisationId), reason)

    /** The checker provisioned alongside each organisation, keyed by that organisation. */
    private val checkers = mutableMapOf<UUID, UUID>()

    private fun checkerCommandFor(
        key: FiscalPeriodKey,
        reason: String,
    ) = command(key, checkers.getValue(key.organisationId), reason)

    private fun auditActionsFor(key: FiscalPeriodKey): List<String> =
        dsl
            .select(AUDIT_EVENT.ACTION)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(key.organisationId))
            .and(AUDIT_EVENT.ACTION.like("fiscal_period.%"))
            .fetch(AUDIT_EVENT.ACTION)
            .filterNotNull()

    private fun statusReasonOf(key: FiscalPeriodKey): String? =
        dsl
            .select(ACCOUNTING_FISCAL_PERIOD.STATUS_REASON)
            .from(ACCOUNTING_FISCAL_PERIOD)
            .where(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(key.organisationId))
            .and(ACCOUNTING_FISCAL_PERIOD.ID.eq(key.fiscalPeriodId))
            .fetchOne(ACCOUNTING_FISCAL_PERIOD.STATUS_REASON)

    private fun statusOf(key: FiscalPeriodKey) = requireNotNull(periods.findById(key)).status

    private fun transitionNames(key: FiscalPeriodKey): List<String> =
        dsl
            .select(FISCAL_PERIOD_TRANSITION_LOG.TRANSITION_NAME)
            .from(FISCAL_PERIOD_TRANSITION_LOG)
            .where(FISCAL_PERIOD_TRANSITION_LOG.ORGANISATION_ID.eq(key.organisationId))
            .and(FISCAL_PERIOD_TRANSITION_LOG.ENTITY_ID.eq(key.fiscalPeriodId))
            .orderBy(FISCAL_PERIOD_TRANSITION_LOG.ID.asc())
            .fetch(FISCAL_PERIOD_TRANSITION_LOG.TRANSITION_NAME)
            .filterNotNull()

    private companion object {
        const val PERIOD_TRANSITIONS = "finaxis.accounting.period.transitions"

        /**
         * Mid-September 2026 at 09:00 UTC: after the fixture's August period ends, so a close
         * needs no override, and the same local date in every zone a tenant is seeded with.
         */
        val CLOCK_START: Instant = Instant.parse("2026-09-15T09:00:00Z")

        /** The `V3` bootstrap administrator; `audit_event.actor_user_id` is a real foreign key. */
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

        /** Prefix for this suite's per-organisation checkers; see `newChecker` on why. */
        const val CHECKER_USERNAME_PREFIX = "fiscal.period.checker."

        /**
         * An actor with no membership and no role anywhere. It needs no `user_account` row,
         * because every path it is used on refuses it at the permission check before any write.
         */
        val STRANGER: UUID = UUID.fromString("33333333-3333-3333-3333-333333333333")
    }
}
