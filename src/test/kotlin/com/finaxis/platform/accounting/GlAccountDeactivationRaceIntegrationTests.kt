package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.application.UpdateGlAccountCommand
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.ChartHierarchyPolicy
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.LockOverlapProbe
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.persistence.AdvisoryLockNamespace
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The interleavings deactivation has to survive (#368), each forced and then observed in the
 * database's own lock catalogue rather than hoped for.
 *
 * The deactivation's preconditions are read under the account's exclusive row lock, and everything
 * that could change their answer after that read has to be excluded until the deactivation commits:
 *
 * - **a child created under the account** takes the tenant's chart-hierarchy lock, which
 *   deactivation takes first, so the child waits and then finds a parent that is not `ACTIVE`;
 * - **a manual-journal draft created against the account** takes the account's shared lock, so the
 *   draft waits and then finds an account that is no longer postable;
 * - **a draft already in flight** holds the account's shared lock, so the deactivation waits and
 *   then finds the draft.
 *
 * Each scenario is paired with the probe that proves the second transaction was obstructed while
 * the first was still open: a scenario that passed without the obstruction would pass with the
 * production lock removed.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class GlAccountDeactivationRaceIntegrationTests(
    private val lifecycle: GlAccountLifecycleService,
    private val chart: ChartOfAccountsService,
    private val accounts: GlAccountStore,
    manual: ManualJournalService,
    private val dsl: DSLContext,
    transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val fx = ManualJournalFixture(dsl, manual, tenants, JournalSchemaFixture(dsl))
    private val probe = LockOverlapProbe(dsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `a child cannot be placed under a parent whose deactivation is in flight`() {
        val tenant = fx.provisionTenant("race-child-vs-deactivate")
        val header = activeHeader(tenant, "1000")
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)

        val (deactivation, creation) =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val deactivation =
                    executor.submit {
                        transactions.executeWithoutResult {
                            fx.inContext(tenant, MAKER) { deactivate(tenant, header) }
                            held.countDown()
                            assertTrue(release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                        }
                    }
                assertTrue(held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

                val creation =
                    executor.submit {
                        fx.inContext(tenant, MAKER) {
                            chart.create(postable(tenant, "1100", parent = header))
                        }
                    }
                // The barrier that gives this test its teeth: the child is parked on the tenant's
                // hierarchy lock, which only the deactivation can be holding. Without that lock in
                // deactivation the create reads an ACTIVE parent, inserts, and is parked on the
                // row lock instead - and this probe times out rather than the test passing.
                probe.awaitBlockedOnAdvisoryKey(
                    AdvisoryLockNamespace.ACCOUNTING_CHART_HIERARCHY,
                    AdvisoryLockNamespace.objectId(tenant.organisationId.toString()),
                )
                release.countDown()
                deactivation to creation
            }

        deactivation.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        val refusal = failureOf(creation)
        assertEquals(ChartHierarchyPolicy.PARENT_NOT_ACTIVE, refusal.code)
        assertEquals(
            GlAccountStatus.INACTIVE,
            accounts.findById(tenant.organisationId, header)?.status,
        )
        assertNull(
            accounts.findByCode(tenant.organisationId, AccountCode("1100")),
            "no child may exist under a header that was withdrawn first",
        )
    }

    @Test
    fun `a draft cannot be moved under a parent whose deactivation is in flight`() {
        // The hierarchy lock on the update path (#395). A move validates the new parent with a
        // plain read, and its foreign-key check only queues behind the deactivation's row lock:
        // without the tenant's hierarchy lock in `update`, the move reads an ACTIVE parent, waits
        // at that key check, and commits a live child under a parent that was withdrawn first.
        val tenant = fx.provisionTenant("race-move-vs-deactivate")
        val header = activeHeader(tenant, "1000")
        val draft =
            fx.inContext(tenant, MAKER) {
                chart.create(
                    CreateGlAccountCommand(
                        organisationId = tenant.organisationId,
                        actorId = MAKER,
                        code = AccountCode("1100"),
                        name = "Account 1100",
                        accountClass = AccountClass.ASSET,
                        usage = AccountUsage.POSTABLE,
                    ),
                )
            }
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)

        val (deactivation, move) =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val deactivation =
                    executor.submit {
                        transactions.executeWithoutResult {
                            fx.inContext(tenant, MAKER) { deactivate(tenant, header) }
                            held.countDown()
                            assertTrue(release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                        }
                    }
                assertTrue(held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

                val move =
                    executor.submit {
                        fx.inContext(tenant, MAKER) {
                            chart.update(
                                UpdateGlAccountCommand(
                                    organisationId = tenant.organisationId,
                                    actorId = MAKER,
                                    accountId = draft.id,
                                    parentAccountId = Patch.Set(header),
                                ),
                            )
                        }
                    }
                probe.awaitBlockedOnAdvisoryKey(
                    AdvisoryLockNamespace.ACCOUNTING_CHART_HIERARCHY,
                    AdvisoryLockNamespace.objectId(tenant.organisationId.toString()),
                )
                release.countDown()
                deactivation to move
            }

        deactivation.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        assertEquals(ChartHierarchyPolicy.PARENT_NOT_ACTIVE, failureOf(move).code)
        assertNull(
            accounts.findById(tenant.organisationId, draft.id)?.parentAccountId,
            "no account may be moved under a header that was withdrawn first",
        )
    }

    @Test
    fun `a draft cannot be created against an account whose deactivation is in flight`() {
        val tenant = fx.provisionTenant("race-draft-vs-deactivate")
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderPid = AtomicInteger()

        val (deactivation, creation) =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val deactivation =
                    executor.submit {
                        transactions.executeWithoutResult {
                            fx.inContext(tenant, MAKER) { deactivate(tenant, tenant.cashAccountId) }
                            holderPid.set(probe.currentBackendPid())
                            held.countDown()
                            assertTrue(release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                        }
                    }
                assertTrue(held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

                val creation = executor.submit { fx.create(tenant, MAKER, "10.00") }
                probe.awaitBlockedBehind(holderPid.get())
                release.countDown()
                deactivation to creation
            }

        deactivation.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        // The draft read the account under its shared lock, waited for the deactivation, and so
        // saw it withdrawn. Read without the lock it would have seen it active, inserted its
        // header, and been parked only at the line's foreign key - then committed a draft that
        // names an inactive account.
        assertEquals(PostingErrorCodes.ACCOUNT_NOT_POSTABLE, failureOf(creation).code)
        assertEquals(
            0,
            dsl.fetchCount(
                MANUAL_JOURNAL,
                MANUAL_JOURNAL.ORGANISATION_ID.eq(tenant.organisationId),
            ),
            "no draft may name an account that was withdrawn first",
        )
    }

    @Test
    fun `a deactivation that waits for a draft in flight is refused once the draft lands`() {
        val tenant = fx.provisionTenant("race-deactivate-vs-draft")
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderPid = AtomicInteger()

        val (creation, deactivation) =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val creation =
                    executor.submit {
                        transactions.executeWithoutResult {
                            fx.create(tenant, MAKER, "10.00")
                            holderPid.set(probe.currentBackendPid())
                            held.countDown()
                            assertTrue(release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                        }
                    }
                assertTrue(held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

                val deactivation =
                    executor.submit {
                        fx.inContext(tenant, MAKER) { deactivate(tenant, tenant.cashAccountId) }
                    }
                probe.awaitBlockedBehind(holderPid.get())
                release.countDown()
                creation to deactivation
            }

        creation.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        // The preconditions are read after the lock is granted, so they see the draft that was
        // uncommitted when the deactivation began waiting.
        assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_DRAFTS, failureOf(deactivation).code)
        assertEquals(
            GlAccountStatus.ACTIVE,
            accounts.findById(tenant.organisationId, tenant.cashAccountId)?.status,
        )
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun deactivate(
        tenant: ManualJournalFixture.Tenant,
        accountId: UUID,
    ) = lifecycle.deactivate(
        GlAccountTransitionCommand(tenant.organisationId, accountId, MAKER, "Retired"),
    )

    private fun activeHeader(
        tenant: ManualJournalFixture.Tenant,
        code: String,
    ): UUID {
        val header =
            fx.inContext(tenant, MAKER) {
                chart.create(
                    CreateGlAccountCommand(
                        organisationId = tenant.organisationId,
                        actorId = MAKER,
                        code = AccountCode(code),
                        name = "Header $code",
                        accountClass = AccountClass.ASSET,
                        usage = AccountUsage.HEADER,
                    ),
                )
            }
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.STATUS, GlAccountStatus.ACTIVE.name)
            .where(GL_ACCOUNT.ID.eq(header.id))
            .execute()
        return header.id
    }

    private fun postable(
        tenant: ManualJournalFixture.Tenant,
        code: String,
        parent: UUID,
    ) = CreateGlAccountCommand(
        organisationId = tenant.organisationId,
        actorId = MAKER,
        code = AccountCode(code),
        name = "Account $code",
        accountClass = AccountClass.ASSET,
        usage = AccountUsage.POSTABLE,
        parentAccountId = parent,
    )

    /** The application error a task failed with, unwrapped from the future's own wrapper. */
    private fun failureOf(task: Future<*>): ApplicationException {
        val thrown =
            runCatching { task.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }.exceptionOrNull()
        val cause = (thrown as? ExecutionException)?.cause
        return cause as? ApplicationException
            ?: throw AssertionError("expected the task to be refused by the application: $thrown")
    }

    private companion object {
        val MAKER: UUID = ManualJournalFixture.MAKER

        const val TIMEOUT_SECONDS = 20L
    }
}
