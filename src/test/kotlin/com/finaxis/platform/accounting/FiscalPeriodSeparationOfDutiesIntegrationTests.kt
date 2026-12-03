package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.adapter.outbound.persistence.FiscalCalendarFixture
import com.finaxis.platform.accounting.application.FiscalPeriodLifecycleService
import com.finaxis.platform.accounting.application.FiscalPeriodStateChangeCommand
import com.finaxis.platform.accounting.application.FiscalPeriodStateStore
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.support.LockOverlapProbe
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.foundation.ViewCoupledGrants
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The fiscal period's separation of duties after #364 (SEC-03, SEC-04, COA-04, COA-05, COA-11).
 *
 * Every close takes a reason and a person; a lock takes its own break-glass code,
 * `fiscal_period.lock`, which the default non-admin checker does not hold even though it may close;
 * the closer neither reopens nor locks, decided against the closer as read under the period's row
 * lock; and each refusal of those controls is audited `DENIED`.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class FiscalPeriodSeparationOfDutiesIntegrationTests(
    private val lifecycle: FiscalPeriodLifecycleService,
    private val periods: FiscalPeriodStateStore,
    private val dsl: DSLContext,
    transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val calendar = FiscalCalendarFixture(dsl)
    private val transactions = TransactionTemplate(transactionManager)
    private val probe = LockOverlapProbe(dsl)

    @Test
    fun `every close needs a reason, and a close without one is audited DENIED`() {
        // SEC-04: a close ends posting for a period, and an earlier revision accepted one with no
        // stated cause unless it was early.
        val key = period("reason", FiscalPeriodStatus.OPEN)

        listOf(null, "  ").forEach { reason ->
            val failure =
                assertFailsWith<ApplicationException> {
                    withRequestContext { lifecycle.close(command(key, MAKER, reason)) }
                }
            assertEquals(REASON_REQUIRED, failure.code)
        }
        assertEquals(FiscalPeriodStatus.OPEN, statusOf(key))
        assertEquals(2, denied(key, "fiscal_period.close", REASON_REQUIRED))

        withRequestContext { lifecycle.close(command(key, MAKER, "Month end")) }
        assertEquals(FiscalPeriodStatus.CLOSED, statusOf(key))
    }

    @Test
    fun `the system actor cannot close a period`() {
        // COA-05: close went through the ordinary check, which authorises the sentinel before it
        // reads any grant, so a batch path could end posting for a period nobody chose to close.
        val key = period("sentinel", FiscalPeriodStatus.OPEN)

        val failure =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { lifecycle.close(command(key, SystemActor.ID, "Batch close")) }
            }

        assertEquals(SYSTEM_ACTOR_REFUSED, failure.code)
        assertEquals(FiscalPeriodStatus.OPEN, statusOf(key))
        assertEquals(1, denied(key, "fiscal_period.close", SYSTEM_ACTOR_REFUSED))

        // The second sentinel is refused the same way. Neither sentinel has a user_account row,
        // and neither needs one: a SYSTEM row stores no actor_user_id, so the DENIED write does
        // not trip fk_audit_event_actor and is not silently lost.
        val bootstrap = UUID(0L, 0L)
        val second =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { lifecycle.close(command(key, bootstrap, "Batch close")) }
            }
        assertEquals(SYSTEM_ACTOR_REFUSED, second.code)
        assertEquals(2, denied(key, "fiscal_period.close", SYSTEM_ACTOR_REFUSED))
        assertEquals(
            0,
            dsl.fetchCount(USER_ACCOUNT, USER_ACCOUNT.ID.`in`(SystemActor.ID, bootstrap)),
            "the sentinels are not users",
        )
        val rows =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ENTITY_ID.eq(key.fiscalPeriodId))
                .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                .fetch()
        assertEquals(listOf("SYSTEM", "SYSTEM"), rows.map { it.actorType })
        assertTrue(rows.all { it.actorUserId == null })
    }

    @Test
    fun `the default checker may close but not lock, because lock is its own break-glass code`() {
        // SEC-03: lock was authorised by fiscal_period.close, which the seeded ACCOUNTING_APPROVER
        // holds, so the ordinary checker could freeze a tenant's books for good.
        val key = period("lock-code", FiscalPeriodStatus.OPEN)
        val approver = newUser("lock-code")
        tenants.grantSeededTenantRole(key.organisationId, approver, "ACCOUNTING_APPROVER")

        withRequestContext { lifecycle.close(command(key, approver, "Month end")) }
        val failure =
            assertFailsWith<MissingPermissionException> {
                withRequestContext { lifecycle.lock(command(key, approver, "Filed")) }
            }

        assertEquals("fiscal_period.lock", failure.permissionCode)
        assertEquals(FiscalPeriodStatus.CLOSED, statusOf(key))
        assertEquals(1, denied(key, "fiscal_period.lock", "forbidden"))
        assertTrue(
            deniedMetadata(key).any { it.contains("\"permissionCode\": \"fiscal_period.lock\"") },
            "the refused break-glass row names the code the attempt lacked",
        )

        // The administrator holds the code, and is not the closer.
        withRequestContext { lifecycle.lock(command(key, MAKER, "Filed")) }
        assertEquals(FiscalPeriodStatus.LOCKED, statusOf(key))
    }

    @Test
    fun `lock is granted deliberately, and the closer still cannot lock`() {
        val key = period("lock-grant", FiscalPeriodStatus.OPEN)
        val closer = newUser("lock-grant")
        tenants.grantSeededTenantRole(key.organisationId, closer, "ACCOUNTING_APPROVER")
        ViewCoupledGrants.grantDirectly(dsl, key.organisationId, closer, "fiscal_period.lock")
        withRequestContext { lifecycle.close(command(key, closer, "Month end")) }

        val failure =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext { lifecycle.lock(command(key, closer, "Filed")) }
            }

        assertEquals(SELF_APPROVAL, failure.code)
        assertEquals(1, denied(key, "fiscal_period.lock", SELF_APPROVAL))
        withRequestContext { lifecycle.lock(command(key, MAKER, "Filed")) }
        assertEquals(FiscalPeriodStatus.LOCKED, statusOf(key))
    }

    @Test
    fun `a lock decides its maker check under the period lock, against a re-close it waited for`() {
        // The concurrency half of the different-actor rule. The period was closed by MAKER; while
        // a transaction holding the period's lock reopens it (REOPENER) and re-closes it as
        // LOCKER, LOCKER asks to lock it. Resolved before the lock, the closer would read as MAKER
        // and LOCKER would lock the period they had just closed. Resolved under it, the lock
        // waits for the re-close to commit and refuses LOCKER as the closer.
        val key = period("race", FiscalPeriodStatus.OPEN)
        val reopener = newUser("race-reopener")
        val locker = newUser("race-locker")
        tenants.grantTenantAdmin(key.organisationId, reopener)
        tenants.grantTenantAdmin(key.organisationId, locker)
        withRequestContext { lifecycle.close(command(key, MAKER, "Month end")) }
        val reclosed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderPid = AtomicInteger()

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            val reclose =
                executor.submit {
                    transactions.execute {
                        withRequestContext {
                            lifecycle.reopen(command(key, reopener, "Late accrual"))
                            lifecycle.close(command(key, locker, "Month end again"))
                        }
                        holderPid.set(probe.currentBackendPid())
                        reclosed.countDown()
                        assertTrue(release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                    }
                }
            assertTrue(reclosed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

            val lock =
                executor.submit<String> {
                    runCatching {
                        withRequestContext { lifecycle.lock(command(key, locker, "Filed")) }
                    }.fold({ "locked" }, { (it as? ApplicationException)?.code ?: it.toString() })
                }
            probe.awaitBlockedBehind(holderPid.get())
            assertTrue(!lock.isDone, "the lock decided before the re-close committed")
            release.countDown()
            reclose.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

            assertEquals(SELF_APPROVAL, lock.get(TIMEOUT_SECONDS, TimeUnit.SECONDS))
        }
        assertEquals(FiscalPeriodStatus.CLOSED, statusOf(key))
    }

    private fun period(
        label: String,
        status: FiscalPeriodStatus,
    ): FiscalPeriodKey {
        val organisationId = tenants.createActiveOrganisation("period-sod-$label", MAKER)
        return calendar.createPeriod(organisationId, status)
    }

    private fun command(
        key: FiscalPeriodKey,
        actorId: UUID,
        reason: String?,
    ) = FiscalPeriodStateChangeCommand(key = key, actorId = actorId, reason = reason)

    private fun statusOf(key: FiscalPeriodKey) = requireNotNull(periods.findById(key)).status

    private fun deniedMetadata(key: FiscalPeriodKey): List<String> =
        dsl
            .select(AUDIT_EVENT.METADATA_JSONB)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(key.organisationId))
            .and(AUDIT_EVENT.ENTITY_ID.eq(key.fiscalPeriodId))
            .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
            .fetch(AUDIT_EVENT.METADATA_JSONB)
            .mapNotNull { it?.data() }

    private fun denied(
        key: FiscalPeriodKey,
        action: String,
        refusalCode: String,
    ): Int =
        dsl
            .select(AUDIT_EVENT.METADATA_JSONB)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(key.organisationId))
            .and(AUDIT_EVENT.ENTITY_ID.eq(key.fiscalPeriodId))
            .and(AUDIT_EVENT.ACTION.eq(action))
            .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
            .fetch(AUDIT_EVENT.METADATA_JSONB)
            .count { it?.data()?.contains("\"refusalCode\": \"$refusalCode\"") == true }

    /** A user per scenario, so nothing accumulates roles another suite counts. */
    private fun newUser(label: String): UUID {
        val username = "period.sod.$label.${UUID.randomUUID()}"
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.USERNAME, username)
            .set(USER_ACCOUNT.EMAIL, "$username@finaxis.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "Fiscal Period Separation")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .returning(USER_ACCOUNT.ID)
            .fetchOne()!!
            .id!!
    }

    private companion object {
        /** The `V3` bootstrap administrator; `audit_event.actor_user_id` is a real foreign key. */
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

        const val REASON_REQUIRED = "accounting.fiscal_period_reason_required"
        const val SELF_APPROVAL = "accounting.fiscal_period_self_approval"
        const val SYSTEM_ACTOR_REFUSED = "accounting.system_actor_refused"
        const val TIMEOUT_SECONDS = 30L
    }
}
