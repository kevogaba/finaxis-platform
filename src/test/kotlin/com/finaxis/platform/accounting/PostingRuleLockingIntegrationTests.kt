package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.application.rules.PostingRuleStore
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.LockOverlapProbe
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The posting-rule locks against PostgreSQL (#146, #393): a retirement and an approval each wait
 * for a concurrent business-date advance and are judged after it, and the rules of an event are
 * locked against writers but not against a foreign-key check.
 *
 * Split out of [PostingRuleLifecycleIntegrationTests] (#405), which keeps the rest of the
 * lifecycle, over the same fixture and application context.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingRuleLockingIntegrationTests(
    private val rules: PostingRuleService,
    private val dsl: DSLContext,
    private val transactionManager: PlatformTransactionManager,
    private val ruleStore: PostingRuleStore,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fx =
        PostingRuleFixture(
            dsl,
            rules,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            JournalSchemaFixture(dsl),
        )

    /**
     * A retirement and a business-date advance cannot interleave (Codex review on #146).
     *
     * The holder plays the advance: it moves the business date to tomorrow and keeps its
     * transaction open. A retirement cutting off *today* then has to wait for it - which is only
     * true if the check reads the date under a lock - and, once the advance commits, is judged
     * against tomorrow and refused. A plain read would answer from the committed row, today, never
     * block, and persist a cutoff that is already in the past by the time it commits.
     */
    @Test
    fun `a retirement waits for a concurrent business-date advance and is judged after it`() {
        val tenant = fx.provisionTenant("rule-retire-race")
        val version =
            fx.activate(
                tenant,
                fx.draftVersion(tenant, from = tenant.businessDate.minusMonths(1)),
            )
        val retirer = fx.approver(tenant, "rule-retire-race")
        val probe = LockOverlapProbe(dsl)
        val advanced = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderPid = AtomicInteger()

        val retirement =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val advance =
                    executor.submit {
                        TransactionTemplate(transactionManager).executeWithoutResult {
                            holderPid.set(probe.currentBackendPid())
                            dsl
                                .update(BUSINESS_DATE)
                                .set(
                                    BUSINESS_DATE.CURRENT_BUSINESS_DATE,
                                    tenant.businessDate.plusDays(1),
                                ).where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.organisationId))
                                .execute()
                            advanced.countDown()
                            assertTrue(release.await(LATCH_TIMEOUT, TimeUnit.SECONDS))
                        }
                    }
                assertTrue(advanced.await(LATCH_TIMEOUT, TimeUnit.SECONDS))
                val retire =
                    executor.submit<Throwable?> {
                        runCatching {
                            withRequestContext { fx.retire(tenant, version.id, retirer) }
                        }.exceptionOrNull()
                    }
                probe.awaitBlockedBehind(holderPid.get())
                release.countDown()
                advance.get(FUTURE_TIMEOUT, TimeUnit.SECONDS)
                retire.get(FUTURE_TIMEOUT, TimeUnit.SECONDS)
            }

        val refused = assertIs<InvalidOperationException>(retirement)
        assertEquals(PostingErrorCodes.POSTING_RULE_WINDOW_INVALID, refused.code)
        assertEquals(PostingRuleVersionStatus.ACTIVE, fx.version(tenant, version.id).status)
    }

    /**
     * An approval of a successor and a business-date advance cannot interleave either (#393), the
     * other way a window is closed (#365, RUL-01).
     *
     * The successor starts tomorrow, which is admissible today. The holder advances the business
     * date to tomorrow and keeps its transaction open; the approval must wait for it - true only
     * if `requireSuccessionNotRetroactive` reads the date under a lock - and, once the advance
     * commits,
     * is judged against tomorrow, on which the head still governs, and refused. A plain read would
     * answer from the committed row, today, never block, and close the head the day before a date
     * that has already become the business date.
     */
    @Test
    fun `an approval waits for a concurrent business-date advance and is judged after it`() {
        val tenant = fx.provisionTenant("rule-approve-race")
        val head =
            fx.activate(
                tenant,
                fx.draftVersion(tenant, from = tenant.businessDate.minusMonths(1)),
            )
        val successor = fx.draftVersion(tenant, from = tenant.businessDate.plusDays(1))
        fx.submit(tenant, successor)
        val probe = LockOverlapProbe(dsl)
        val advanced = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderPid = AtomicInteger()

        val approval =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val advance =
                    executor.submit {
                        TransactionTemplate(transactionManager).executeWithoutResult {
                            holderPid.set(probe.currentBackendPid())
                            dsl
                                .update(BUSINESS_DATE)
                                .set(
                                    BUSINESS_DATE.CURRENT_BUSINESS_DATE,
                                    tenant.businessDate.plusDays(1),
                                ).where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant.organisationId))
                                .execute()
                            advanced.countDown()
                            assertTrue(release.await(LATCH_TIMEOUT, TimeUnit.SECONDS))
                        }
                    }
                assertTrue(advanced.await(LATCH_TIMEOUT, TimeUnit.SECONDS))
                val approve =
                    executor.submit<Throwable?> {
                        runCatching {
                            withRequestContext {
                                rules.approve(fx.transition(tenant, successor.id, tenant.checker))
                            }
                        }.exceptionOrNull()
                    }
                probe.awaitBlockedBehind(holderPid.get())
                release.countDown()
                advance.get(FUTURE_TIMEOUT, TimeUnit.SECONDS)
                approve.get(FUTURE_TIMEOUT, TimeUnit.SECONDS)
            }

        val refused = assertIs<InvalidOperationException>(approval)
        assertEquals(PostingErrorCodes.POSTING_RULE_WINDOW_INVALID, refused.code)
        assertTrue(
            refused.message.orEmpty().contains("after the current business date"),
            "refused as retroactive succession: ${refused.message}",
        )
        assertEquals(
            PostingRuleVersionStatus.PENDING_APPROVAL,
            fx.version(tenant, successor.id).status,
        )
        val untouchedHead = fx.version(tenant, head.id)
        assertEquals(PostingRuleVersionStatus.ACTIVE, untouchedHead.status)
        assertNull(untouchedHead.effectiveTo)
    }

    /**
     * The approval's lock on the rules of an event is `FOR NO KEY UPDATE` (#393): it still excludes
     * every other approval, version transition and rule lock, and it no longer excludes the
     * `FOR KEY SHARE` a foreign-key check takes on a referenced `posting_rule` row (ADR 0026).
     */
    @Test
    fun `the rules of an event are locked against writers, not against a foreign-key check`() {
        val tenant = fx.provisionTenant("rule-event-lock")
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)

        val (keyShare, exclusive) =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val holder =
                    executor.submit {
                        TransactionTemplate(transactionManager).executeWithoutResult {
                            ruleStore.lockRulesForEvent(tenant.organisationId, "SAVINGS_DEPOSIT")
                            locked.countDown()
                            assertTrue(release.await(LATCH_TIMEOUT, TimeUnit.SECONDS))
                        }
                    }
                assertTrue(locked.await(LATCH_TIMEOUT, TimeUnit.SECONDS))
                val keyShare =
                    executor
                        .submit<Throwable?> { tryLock(tenant, "for key share") }
                        .get(FUTURE_TIMEOUT, TimeUnit.SECONDS)
                val exclusive =
                    executor
                        .submit<Throwable?> { tryLock(tenant, "for no key update") }
                        .get(FUTURE_TIMEOUT, TimeUnit.SECONDS)
                release.countDown()
                holder.get(FUTURE_TIMEOUT, TimeUnit.SECONDS)
                keyShare to exclusive
            }

        assertNull(keyShare, "a foreign-key check does not wait for an approval: $keyShare")
        assertTrue(
            exclusive?.let { generateSequence(it) { t -> t.cause } }.orEmpty().any {
                it.message.orEmpty().contains("lock timeout")
            },
            "a second writer still waits for the approval: $exclusive",
        )
    }

    /** Tries one row lock on the tenant's rule with a short `lock_timeout`; null on success. */
    private fun tryLock(
        tenant: PostingRuleFixture.Tenant,
        mode: String,
    ): Throwable? =
        runCatching {
            TransactionTemplate(transactionManager).executeWithoutResult {
                dsl.execute("set local lock_timeout = '500ms'")
                dsl.fetch("select id from public.posting_rule where id = ? $mode", tenant.ruleId)
            }
        }.exceptionOrNull()

    private companion object {
        const val LATCH_TIMEOUT = 10L
        const val FUTURE_TIMEOUT = 60L
    }
}
