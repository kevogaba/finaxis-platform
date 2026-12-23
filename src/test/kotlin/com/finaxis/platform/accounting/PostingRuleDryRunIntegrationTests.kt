package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.PostingRuleFixture.Companion.MAKER
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunMode
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.ExchangeRulePolicy
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.PostingRuleSampleFacts
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * What `PostingRuleService.dryRun` now answers, and that it answers it the way a posting would
 * (issue #95).
 *
 * The defect these suites exist for: the dry run resolved legs and stopped there, so the two cases
 * the issue names - facts denominated in a currency the tenant does not post in, and a rule naming
 * an account deactivated since its version was approved - **dry-ran clean and posted red**. Both
 * tests below therefore assert the same thing twice: the code the dry run raises, and the code a
 * real posting of the same intent raises. Before the change the first assertion failed, because
 * the dry run returned legs; after it, the pair is what stops the two paths diverging again.
 *
 * What the dry run still does not judge is deliberate and stated in `dryRun`'s own documentation:
 * tenant postability, fiscal-period status and posting-date admissibility belong to the engine,
 * because each of them would refuse a preview an administrator is entitled to take.
 *
 * The posting half of each pair enters through [PostingTransactionBoundary], because the engine
 * refuses a transaction below `SERIALIZABLE` and a bare `TransactionTemplate` opens at the server
 * default. That refusal is an `accounting.snapshot_isolation_unavailable` `ConflictException`, so
 * it could never be mistaken for the `InvalidOperationException` these tests expect - but it would
 * have turned every pair red for a reason that has nothing to do with currencies or withdrawn
 * accounts. The assertions that matter are still the shared *code* and the shared detail: the pair
 * only means anything while both halves refuse for the same reason.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingRuleDryRunIntegrationTests(
    private val rules: PostingRuleService,
    private val sets: AccountMappingSetService,
    private val postingService: PostingService,
    dsl: DSLContext,
    private val postingTransactions: PostingTransactionBoundary,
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
    fun `facts in a currency the tenant does not post in are refused, not resolved`() {
        val tenant = fx.provisionTenant("dry-run-currency")
        fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate))

        // The selector's currency dimension is the facts' currency (ADR 0050 decision 7), USD here,
        // and the fixture's rule names no currency, so it still resolves; that its accounts hold
        // KES is only discovered when the legs are judged (decision 2).
        val refused =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    fx.dryRun(tenant, "100.00", tenant.businessDate, currency = "USD")
                }
            }
        assertEquals(
            PostingErrorCodes.LEG_CURRENCY_NOT_ACCOUNT_CURRENCY,
            refused.code,
            "a dry run in a foreign currency must refuse exactly as the posting would",
        )

        val posted =
            assertFailsWith<InvalidOperationException> { post(tenant, "100.00", currency = "USD") }
        assertEquals(
            refused.code,
            posted.code,
            "the dry run and the posting share one validator, so they share one code",
        )
        assertEquals(
            refused.safeDetail,
            posted.safeDetail,
            "and one message: a caller that reads the dry run reads what the posting would say",
        )
        assertEquals(0, fx.journalCount(tenant), "neither attempt left a journal behind")
    }

    @Test
    fun `an account deactivated after the version was approved is refused, not resolved`() {
        val tenant = fx.provisionTenant("dry-run-deactivated")
        fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate))

        // Approval validated the accounts under a lock; nothing stops an administrator withdrawing
        // one afterwards, and the approved version keeps naming it.
        fx.deactivateAccount(tenant, tenant.cashAccountId)

        val refused =
            assertFailsWith<InvalidOperationException> {
                withRequestContext { fx.dryRun(tenant, "100.00", tenant.businessDate) }
            }
        assertEquals(
            PostingErrorCodes.ACCOUNT_NOT_POSTABLE,
            refused.code,
            "a rule naming a withdrawn account is a broken configuration the dry run must report",
        )

        val posted = assertFailsWith<InvalidOperationException> { post(tenant, "100.00") }
        assertEquals(
            refused.code,
            posted.code,
            "the posting refuses the same account under the same code",
        )
        assertEquals(
            refused.safeDetail,
            posted.safeDetail,
            "and names the same account, because the unlocked read and the locked one agree",
        )
        assertEquals(0, fx.journalCount(tenant), "neither attempt left a journal behind")
    }

    @Test
    fun `the lenient mode returns the first problem as data instead of throwing`() {
        val tenant = fx.provisionTenant("dry-run-lenient")
        fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate))
        fx.deactivateAccount(tenant, tenant.cashAccountId)

        val reported =
            withRequestContext {
                fx.dryRun(
                    tenant,
                    "100.00",
                    tenant.businessDate,
                    mode = PostingRuleDryRunMode.REPORT_PROBLEM,
                )
            }

        val problem = assertNotNull(reported.problem, "the lenient mode reports rather than throws")
        assertEquals(
            PostingErrorCodes.ACCOUNT_NOT_POSTABLE,
            problem.code,
            "the code is the one the strict mode would have thrown",
        )
        val thrown =
            assertFailsWith<InvalidOperationException> {
                withRequestContext { fx.dryRun(tenant, "100.00", tenant.businessDate) }
            }
        assertEquals(
            thrown.safeDetail,
            problem.detail,
            "same validator, same detail; only the delivery differs",
        )
        assertEquals(
            2,
            reported.legs.size,
            "the legs under judgement are still returned, so the caller can see what failed",
        )
    }

    @Test
    fun `the lenient mode reports only the first problem, and says so by finding the currency`() {
        val tenant = fx.provisionTenant("dry-run-lenient-first")
        fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate))
        fx.deactivateAccount(tenant, tenant.liabilityAccountId)

        // Two defects at once: every leg in a currency its account does not hold, and a withdrawn
        // account on the second. Legs are judged in order, each wholly before the next, and one
        // validator stops at the first failure, so the first leg's currency is what comes back.
        val reported =
            withRequestContext {
                fx.dryRun(
                    tenant,
                    "100.00",
                    tenant.businessDate,
                    currency = "USD",
                    mode = PostingRuleDryRunMode.REPORT_PROBLEM,
                )
            }

        assertEquals(
            PostingErrorCodes.LEG_CURRENCY_NOT_ACCOUNT_CURRENCY,
            assertNotNull(reported.problem).code,
            "the lenient mode is one pass that stops early, not a diagnostic that collects all",
        )
    }

    @Test
    fun `a clean dry run still returns the resolver's legs, at the resolver's scale`() {
        val tenant = fx.provisionTenant("dry-run-clean")
        val version =
            fx.activate(
                tenant,
                fx.draftVersion(tenant, from = tenant.businessDate, feeShare = "2.5"),
            )

        val dryRun =
            withRequestContext { fx.dryRun(tenant, "1000.00", tenant.businessDate) }

        assertEquals(version.id, dryRun.postingRuleVersionId, "the version is unchanged")
        assertEquals(
            listOf("1000.00", "25.00", "975.00"),
            dryRun.legs.map { it.amount.amount.toPlainString() },
            "validation settles copies to storage scale; what comes back is what resolved",
        )
        assertNull(dryRun.problem, "a configuration that would post reports no problem")
        assertEquals(0, fx.journalCount(tenant), "a dry run persists nothing")
    }

    /**
     * Posts the same intent the dry run was asked about, so the two answers can be compared.
     *
     * Owns its transaction rather than joining one, which is what the boundary requires and what a
     * product module does; the refusal under test is raised inside it and rolls it back.
     */
    private fun post(
        tenant: PostingRuleFixture.Tenant,
        principal: String,
        currency: String = PostingRuleFixture.FUNCTIONAL_CURRENCY,
    ) = fx.inContext(tenant, MAKER) {
        postingTransactions.execute("A savings deposit under comparison") {
            postingService.post(
                PostFinancialFactsCommand(
                    context = fx.context(tenant, MAKER),
                    source =
                        AccountingSourceReference(
                            "savings",
                            "SAVINGS_DEPOSIT",
                            uuidV7(),
                            "dry-run-compare-${uuidV7()}",
                        ),
                    intent = fx.intent(principal, currency = currency),
                ),
            )
        }
    }

    @Test
    fun `a dry run of a role rule with no set is refused in strict mode, and resolves with one`() {
        val tenant = fx.provisionTenant("dry-r4")
        fx.activate(
            tenant,
            fx.draftVersion(tenant, tenant.businessDate, versionLegs = cashAndDepositsLegs()),
        )

        assertEquals(
            PostingErrorCodes.MAPPING_SET_REQUIRED,
            assertFailsWith<ApplicationException> {
                withRequestContext { fx.dryRun(tenant, "100.00", tenant.businessDate) }
            }.code,
        )

        val set =
            approvedMappingSet(
                sets,
                tenant,
                cashAndDepositsMappings(tenant),
            )
        val result =
            withRequestContext {
                rules.dryRun(
                    PostingRuleDryRunCommand(
                        fx.context(tenant, tenant.maker),
                        PostingIntent.Facts(
                            eventCode = "SAVINGS_DEPOSIT",
                            facts = PostingRuleSampleFacts.principal(),
                            mappingSetId = set.id,
                        ),
                        tenant.businessDate,
                        PostingRuleDryRunMode.STRICT,
                    ),
                )
            }

        assertEquals(
            listOf(
                tenant.cashAccountId to PostingSide.DEBIT,
                tenant.liabilityAccountId to PostingSide.CREDIT,
            ),
            result.legs.map { it.accountId to it.side },
        )
        assertNull(result.problem)
    }

    @Test
    fun `a dry run names a set the tenant does not hold before it looks for a rule (R7)`() {
        val tenant = fx.provisionTenant("dry-r7-own")
        val other = fx.provisionTenant("dry-r7-other")
        val foreignSet = approvedMappingSet(sets, other, cashAndDepositsMappings(other))

        // No rule governs this event, so only the set check can answer the foreign id. The engine
        // makes the same check first; a dry run that resolved the rule would say something else.
        val foreign = dryRunAgainstSet(tenant, foreignSet.id, eventCode = "NO_RULE_FOR_THIS_EVENT")
        val unknown = dryRunAgainstSet(tenant, uuidV7(), eventCode = "NO_RULE_FOR_THIS_EVENT")

        assertEquals(PostingErrorCodes.MAPPING_SET_NOT_FOUND, foreign.code)
        assertEquals(PostingErrorCodes.MAPPING_SET_NOT_FOUND, unknown.code)
        assertEquals(unknown.safeDetail, foreign.safeDetail)
    }

    private fun dryRunAgainstSet(
        tenant: PostingRuleFixture.Tenant,
        mappingSetId: UUID,
        eventCode: String,
    ): ApplicationException =
        assertFailsWith<ApplicationException> {
            withRequestContext {
                rules.dryRun(
                    PostingRuleDryRunCommand(
                        fx.context(tenant, tenant.maker),
                        PostingIntent.Facts(
                            eventCode = eventCode,
                            facts = PostingRuleSampleFacts.principal(),
                            mappingSetId = mappingSetId,
                        ),
                        tenant.businessDate,
                        PostingRuleDryRunMode.STRICT,
                    ),
                )
            }
        }
}
