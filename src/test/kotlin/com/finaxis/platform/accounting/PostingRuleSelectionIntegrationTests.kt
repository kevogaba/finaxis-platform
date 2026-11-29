package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.PostingRuleFixture.Companion.MAKER
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.LockOverlapProbe
import com.finaxis.platform.common.application.ConflictException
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
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Which rules take part in selection, and what approval refuses before two of them can tie (#365,
 * RUL-03).
 *
 * A rule carries no status; its versions do. The resolver used to select among every rule of the
 * event and only then look for a version, so a rule with none in force - one just created, one
 * retired, one starting next month - shadowed a generic rule that had one, and every posting of
 * the event failed with "no approved version" until the specific rule got a version. The tests
 * below pin the other behaviour: only a rule with an approved version covering the posting date is
 * a candidate, so retiring a rule is the whole of disabling it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingRuleSelectionIntegrationTests(
    private val rules: PostingRuleService,
    private val dsl: DSLContext,
    private val transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fx =
        PostingRuleFixture(
            dsl,
            rules,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            JournalSchemaFixture(dsl),
        )

    @Test
    fun `a specific rule with no version does not shadow the generic rule`() {
        val tenant = fx.provisionTenant("select-versionless")
        val generic =
            fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate.minusMonths(1)))
        fx.createRule(tenant, "SPECIFIC", productClass = SAVINGS_REGULAR)

        val resolved = withRequestContext { dryRun(tenant, tenant.businessDate, SAVINGS_REGULAR) }

        assertEquals(
            generic.id,
            resolved,
            "a rule nobody has given a version resolves nothing, so the generic rule answers",
        )
    }

    @Test
    fun `a rule whose version starts later is a candidate only from its first day`() {
        val tenant = fx.provisionTenant("select-future")
        val generic =
            fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate.minusMonths(1)))
        val takesEffect = tenant.businessDate.plusDays(5)
        val specific =
            fx.activate(
                tenant,
                fx.draftVersion(
                    tenant,
                    from = takesEffect,
                    rule = fx.createRule(tenant, "SPECIFIC", productClass = SAVINGS_REGULAR),
                ),
            )

        val beforeAndAfter =
            withRequestContext {
                listOf(takesEffect.minusDays(1), takesEffect).map {
                    dryRun(tenant, it, SAVINGS_REGULAR)
                }
            }

        assertEquals(listOf(generic.id, specific.id), beforeAndAfter)
    }

    /** Disabling a rule is retiring its head, which the ERD always said it was. */
    @Test
    fun `retiring a specific rule hands its postings back to the generic rule`() {
        val tenant = fx.provisionTenant("select-retire")
        val generic =
            fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate.minusMonths(1)))
        val specific =
            fx.activate(
                tenant,
                fx.draftVersion(
                    tenant,
                    from = tenant.businessDate,
                    rule = fx.createRule(tenant, "SPECIFIC", productClass = SAVINGS_REGULAR),
                ),
            )
        assertEquals(
            specific.id,
            withRequestContext { dryRun(tenant, tenant.businessDate, SAVINGS_REGULAR) },
        )

        withRequestContext {
            fx.retire(tenant, specific.id, fx.approver(tenant, "select-retire"))
        }

        assertEquals(
            listOf(specific.id, generic.id),
            withRequestContext {
                listOf(tenant.businessDate, tenant.businessDate.plusDays(1)).map {
                    dryRun(tenant, it, SAVINGS_REGULAR)
                }
            },
            "the retired rule still governs its last day and then stops shadowing the generic one",
        )
    }

    @Test
    fun `approval refuses a version that would tie another rule in force`() {
        val tenant = fx.provisionTenant("select-overlap")
        val byProduct =
            fx.activate(
                tenant,
                fx.draftVersion(
                    tenant,
                    from = tenant.businessDate,
                    rule = fx.createRule(tenant, "BY-PRODUCT", productClass = SAVINGS_REGULAR),
                ),
            )
        val byCurrency =
            fx.draftVersion(
                tenant,
                from = tenant.businessDate,
                rule = fx.createRule(tenant, "BY-CCY", currencyCode = "KES"),
            )
        fx.submit(tenant, byCurrency)

        val refused =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    rules.approve(fx.transition(tenant, byCurrency.id, tenant.checker))
                }
            }

        assertEquals(PostingErrorCodes.POSTING_RULE_SELECTOR_OVERLAP, refused.code)
        assertTrue(
            "BY-PRODUCT" in refused.safeDetail,
            "the refusal names the rule it would tie with: ${refused.safeDetail}",
        )
        assertEquals(
            PostingRuleVersionStatus.PENDING_APPROVAL,
            fx.version(tenant, byCurrency.id).status,
            "a refused approval leaves the version where the checker found it",
        )
        assertEquals(
            byProduct.id,
            withRequestContext { dryRun(tenant, tenant.businessDate, SAVINGS_REGULAR) },
            "and the configuration still resolves, as it did before the attempt",
        )
    }

    @Test
    fun `approval admits rules that cannot tie or are not in force on the same dates`() {
        val tenant = fx.provisionTenant("select-no-overlap")
        val first =
            fx.activate(
                tenant,
                fx.draftVersion(
                    tenant,
                    from = tenant.businessDate,
                    rule = fx.createRule(tenant, "BY-PRODUCT", productClass = SAVINGS_REGULAR),
                ),
            )

        // Another product class excludes the first: no intent matches both.
        val otherProduct =
            fx.activate(
                tenant,
                fx.draftVersion(
                    tenant,
                    from = tenant.businessDate,
                    rule = fx.createRule(tenant, "BY-OTHER-PRODUCT", productClass = "LOANS:TERM"),
                ),
            )
        assertEquals(PostingRuleVersionStatus.ACTIVE, otherProduct.status)

        // A currency rule ties with every product rule in force, so it needs both of them gone: it
        // starts the day after they were retired and is never in force beside either.
        val retirer = fx.approver(tenant, "select-no-overlap")
        withRequestContext {
            fx.retire(tenant, first.id, retirer)
            fx.retire(tenant, otherProduct.id, retirer)
        }
        val byCurrency =
            fx.activate(
                tenant,
                fx.draftVersion(
                    tenant,
                    from = tenant.businessDate.plusDays(1),
                    rule = fx.createRule(tenant, "BY-CCY", currencyCode = "KES"),
                ),
            )
        assertEquals(PostingRuleVersionStatus.ACTIVE, byCurrency.status)
    }

    @Test
    fun `the check is symmetric, so the product rule is refused beside a currency rule`() {
        val tenant = fx.provisionTenant("select-symmetric")
        fx.activate(
            tenant,
            fx.draftVersion(
                tenant,
                from = tenant.businessDate,
                rule = fx.createRule(tenant, "BY-CCY", currencyCode = "KES"),
            ),
        )

        val refused =
            assertFailsWith<ConflictException> {
                fx.activate(
                    tenant,
                    fx.draftVersion(
                        tenant,
                        from = tenant.businessDate,
                        rule = fx.createRule(tenant, "BY-PRODUCT", productClass = SAVINGS_REGULAR),
                    ),
                )
            }

        assertEquals(PostingErrorCodes.POSTING_RULE_SELECTOR_OVERLAP, refused.code)
    }

    /**
     * Two approvals of tied rules serialise (#365). The holder plays the first approval: it
     * approves the product rule and keeps its transaction open. The second, of the currency rule,
     * has to wait for it - which is only true while approval locks every rule of the event - and,
     * once the first commits, finds the product rule in force and is refused. Without the lock it
     * would read the product rule's version as still pending, never block, and both would pass.
     */
    @Test
    fun `two approvals of tied rules cannot both pass`() {
        val tenant = fx.provisionTenant("select-race")
        val byProduct =
            fx.draftVersion(
                tenant,
                from = tenant.businessDate,
                rule = fx.createRule(tenant, "BY-PRODUCT", productClass = SAVINGS_REGULAR),
            )
        val byCurrency =
            fx.draftVersion(
                tenant,
                from = tenant.businessDate,
                rule = fx.createRule(tenant, "BY-CCY", currencyCode = "KES"),
            )
        fx.submit(tenant, byProduct)
        fx.submit(tenant, byCurrency)
        val secondChecker = fx.approver(tenant, "select-race")
        val probe = LockOverlapProbe(dsl)
        val approved = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderPid = AtomicInteger()

        val outcome =
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                val first =
                    executor.submit {
                        TransactionTemplate(transactionManager).executeWithoutResult {
                            holderPid.set(probe.currentBackendPid())
                            withRequestContext {
                                rules.approve(fx.transition(tenant, byProduct.id, tenant.checker))
                            }
                            approved.countDown()
                            assertTrue(release.await(LATCH_TIMEOUT, TimeUnit.SECONDS))
                        }
                    }
                assertTrue(approved.await(LATCH_TIMEOUT, TimeUnit.SECONDS))
                val second =
                    executor.submit<Throwable?> {
                        runCatching {
                            withRequestContext {
                                rules.approve(fx.transition(tenant, byCurrency.id, secondChecker))
                            }
                        }.exceptionOrNull()
                    }
                probe.awaitBlockedBehind(holderPid.get())
                release.countDown()
                first.get(FUTURE_TIMEOUT, TimeUnit.SECONDS)
                second.get(FUTURE_TIMEOUT, TimeUnit.SECONDS)
            }

        val refused = assertIs<ConflictException>(outcome)
        assertEquals(PostingErrorCodes.POSTING_RULE_SELECTOR_OVERLAP, refused.code)
        assertEquals(
            listOf(PostingRuleVersionStatus.ACTIVE, PostingRuleVersionStatus.PENDING_APPROVAL),
            listOf(byProduct.id, byCurrency.id).map { fx.version(tenant, it).status },
        )
    }

    private fun dryRun(
        tenant: PostingRuleFixture.Tenant,
        postingDate: LocalDate,
        productClass: String?,
    ): UUID =
        rules
            .dryRun(
                PostingRuleDryRunCommand(
                    fx.context(tenant, MAKER),
                    fx.intent("100.00", productClass = productClass),
                    postingDate,
                ),
            ).postingRuleVersionId

    private companion object {
        const val SAVINGS_REGULAR = "SAVINGS:REGULAR"
        const val LATCH_TIMEOUT = 10L
        const val FUTURE_TIMEOUT = 60L
    }
}
