package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountLifecycleService
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.GlAccountTransitionCommand
import com.finaxis.platform.accounting.application.GlAccountWriteStore
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.support.LockOverlapProbe
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_TRANSITION_LOG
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
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What stops two transitions of one account from both succeeding, proved where it can fail
 * (COA-06).
 *
 * `GlAccountLifecycleIntegrationTests` used to carry a test named "a concurrent transition on the
 * same account loses instead of overwriting" that made two **sequential** calls. The second one
 * failed at the legality check, before any write, so it stayed green with the status
 * compare-and-set deleted. Two things protect an account from a double approval, and each gets a
 * test that fails without it:
 *
 * - **the row lock**: the second approval is parked behind the first's `FOR UPDATE` until it
 *   commits, and then reads the committed status. [two approvals racing commit exactly one] holds
 *   the first transaction open, proves out of `pg_locks` that the second is blocked behind it, and
 *   asserts the second is refused as an illegal transition (it saw `ACTIVE`), not as a lost race;
 * - **the compare-and-set**, the last line of defence for a writer that did not hold the lock:
 *   [the status write refuses a stale observed status] calls the store with a premise the row no
 *   longer satisfies, which no service-level interleaving can reach while the lock holds.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of collaborators; splitting the class is a separate design change.
@Suppress("LongParameterList")
class GlAccountTransitionRaceIntegrationTests(
    private val lifecycle: GlAccountLifecycleService,
    private val chart: ChartOfAccountsService,
    private val accounts: GlAccountStore,
    private val writes: GlAccountWriteStore,
    private val dsl: DSLContext,
    transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val probe = LockOverlapProbe(dsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `two approvals racing commit exactly one`() {
        val organisationId = organisation("race-approve")
        val first = administrator(organisationId, "coa.race.first")
        val second = administrator(organisationId, "coa.race.second")
        val account = submittedDraft(organisationId, "1010")
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderPid = AtomicInteger()
        val secondReturned = AtomicBoolean()

        val (winner, loser) =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val winner =
                    executor.submit<GlAccount> {
                        requireNotNull(
                            transactions.execute {
                                val approved =
                                    withRequestContext { approve(organisationId, account, first) }
                                holderPid.set(probe.currentBackendPid())
                                held.countDown()
                                assertTrue(release.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
                                approved
                            },
                        )
                    }
                assertTrue(held.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

                val loser =
                    executor.submit<GlAccount> {
                        withRequestContext { approve(organisationId, account, second) }
                            .also { secondReturned.set(true) }
                    }
                // The barrier that gives the test its teeth: the second approval is observably
                // parked behind the first, so the two genuinely overlapped. Without it the
                // scheduler may run the first to completion before the second starts, which is
                // the sequential scenario this test replaces.
                probe.awaitBlockedBehind(holderPid.get())
                assertFalse(
                    secondReturned.get(),
                    "the second approval returned while the first was still open",
                )
                release.countDown()
                winner to loser
            }

        assertEquals(GlAccountStatus.ACTIVE, winner.get(TIMEOUT_SECONDS, TimeUnit.SECONDS).status)
        // Refused as an illegal transition: after the first commit the lock released, the second
        // read ACTIVE and the graph refused APPROVE. Were the lock not taken at that read, the
        // second would have passed the legality check on a stale PENDING_APPROVAL premise and
        // been stopped only by the compare-and-set, as `concurrent_change` - the weaker defence.
        assertEquals(
            "accounting.gl_account_transition_not_allowed",
            failureOf(loser).code,
            "the loser must have read the committed status under the row lock",
        )
        assertEquals(1, transitionCount(organisationId, account.id, "APPROVE"))
        assertEquals(
            1,
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(organisationId)
                    .and(AUDIT_EVENT.ACTION.eq("gl_account.approve"))
                    .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS")),
            ),
            "one approval, one audit row: a double approval would have written two",
        )
        assertEquals(GlAccountStatus.ACTIVE, accounts.findById(organisationId, account.id)?.status)
    }

    @Test
    fun `the status write refuses a stale observed status`() {
        val organisationId = organisation("cas")
        val approver = administrator(organisationId, "coa.cas.approver")
        val account = submittedDraft(organisationId, "1010")
        withRequestContext { approve(organisationId, account, approver) }
        val before = rowVersion(account.id)
        val reasonBefore = accounts.findById(organisationId, account.id)?.statusReason

        // The premise a second approver would carry: the row is still PENDING_APPROVAL. It is not
        // - it is ACTIVE - so the write must change nothing and say so. With the `status = from`
        // condition gone this returns true, bumps the version and rewrites the reason.
        val stale =
            transactions.execute {
                writes.updateStatus(
                    organisationId = organisationId,
                    accountId = account.id,
                    from = GlAccountStatus.PENDING_APPROVAL,
                    to = GlAccountStatus.ACTIVE,
                    reason = "Second approval",
                    actorId = approver,
                )
            }

        assertEquals(false, stale, "a write whose observed status is stale must lose")
        assertEquals(before, rowVersion(account.id), "a refused write must not touch the row")
        assertEquals(
            reasonBefore,
            accounts.findById(organisationId, account.id)?.statusReason,
            "a refused write must not rewrite the reason either",
        )

        // The control: the same call with the status the row actually has succeeds, so the refusal
        // above is the premise and not something else about the call.
        val current =
            transactions.execute {
                writes.updateStatus(
                    organisationId = organisationId,
                    accountId = account.id,
                    from = GlAccountStatus.ACTIVE,
                    to = GlAccountStatus.INACTIVE,
                    reason = "Retired",
                    actorId = approver,
                )
            }
        assertEquals(true, current)
        assertEquals(before + 1, rowVersion(account.id))
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun organisation(label: String): UUID = tenants.createActiveOrganisation(label, MAKER)

    /** A user holding `TENANT_ADMIN` in the tenant, who therefore holds both approval codes. */
    private fun administrator(
        organisationId: UUID,
        username: String,
    ): UUID {
        val now = OffsetDateTime.now()
        val id =
            dsl
                .insertInto(USER_ACCOUNT)
                .set(USER_ACCOUNT.USERNAME, username)
                .set(USER_ACCOUNT.EMAIL, "$username@finaxis.test")
                .set(USER_ACCOUNT.DISPLAY_NAME, username)
                .set(USER_ACCOUNT.STATUS, "ACTIVE")
                .set(USER_ACCOUNT.CREATED_AT, now)
                .set(USER_ACCOUNT.UPDATED_AT, now)
                .returning(USER_ACCOUNT.ID)
                .fetchOne()!!
                .id!!
        tenants.grantTenantAdmin(organisationId, id)
        return id
    }

    /** A `PENDING_APPROVAL` account submitted by [MAKER], who wrote it. */
    private fun submittedDraft(
        organisationId: UUID,
        code: String,
    ): GlAccount {
        val draft =
            withRequestContext {
                chart.create(
                    CreateGlAccountCommand(
                        organisationId = organisationId,
                        actorId = MAKER,
                        code = AccountCode(code),
                        name = "Account $code",
                        accountClass = AccountClass.ASSET,
                        usage = AccountUsage.POSTABLE,
                    ),
                )
            }
        withRequestContext {
            lifecycle.submit(GlAccountTransitionCommand(organisationId, draft.id, MAKER, "Ready"))
        }
        return draft
    }

    private fun approve(
        organisationId: UUID,
        account: GlAccount,
        actorId: UUID,
    ) = lifecycle.approve(GlAccountTransitionCommand(organisationId, account.id, actorId, "Ok"))

    private fun transitionCount(
        organisationId: UUID,
        accountId: UUID,
        name: String,
    ) = dsl.fetchCount(
        GL_ACCOUNT_TRANSITION_LOG,
        GL_ACCOUNT_TRANSITION_LOG.ORGANISATION_ID
            .eq(organisationId)
            .and(GL_ACCOUNT_TRANSITION_LOG.ENTITY_ID.eq(accountId))
            .and(GL_ACCOUNT_TRANSITION_LOG.TRANSITION_NAME.eq(name)),
    )

    private fun rowVersion(accountId: UUID): Long =
        requireNotNull(
            dsl
                .select(GL_ACCOUNT.ROW_VERSION)
                .from(GL_ACCOUNT)
                .where(GL_ACCOUNT.ID.eq(accountId))
                .fetchOne(GL_ACCOUNT.ROW_VERSION),
        )

    /** The application error a task failed with, unwrapped from the future's own wrapper. */
    private fun failureOf(task: Future<*>): ApplicationException {
        val thrown = runCatching { task.get(TIMEOUT_SECONDS, TimeUnit.SECONDS) }.exceptionOrNull()
        val cause = (thrown as? ExecutionException)?.cause
        return cause as? ApplicationException
            ?: throw AssertionError("expected the task to be refused by the application: $thrown")
    }

    private companion object {
        /** The `V3` bootstrap administrator; `audit_event.actor_user_id` is a real foreign key. */
        val MAKER: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

        const val TIMEOUT_SECONDS = 20L
    }
}
