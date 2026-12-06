package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.PostingRuleFixture.Companion.MAKER
import com.finaxis.platform.accounting.application.ledger.JournalReadStore
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingRulePolicy
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/**
 * Deterministic posting-rule resolution against PostgreSQL (#45), ending with the first
 * product-style posting the platform can make: a `PostingIntent.Facts` resolved by an approved
 * rule into a journal that records the exact version it used.
 *
 * That posting enters through [PostingTransactionBoundary], the way a product module does. A bare
 * `TransactionTemplate` opens at the server default, `READ COMMITTED`, which the engine now refuses
 * outright - so a suite that kept one would be asserting the refusal rather than the resolution it
 * exists to prove. Everything else here reads or configures and needs no transaction of its own.
 *
 * Split out of [PostingRuleLifecycleIntegrationTests] (#405), which keeps the lifecycle, over the
 * same fixture and application context.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingRuleResolutionIntegrationTests(
    private val rules: PostingRuleService,
    private val postingService: PostingService,
    private val journals: JournalReadStore,
    private val dsl: DSLContext,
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
    fun `the same intent always resolves the same version, and the posting records it`() {
        val tenant = fx.provisionTenant("rule-resolve")
        val version =
            fx.activate(
                tenant,
                fx.draftVersion(
                    tenant,
                    from = tenant.businessDate.minusMonths(1),
                    feeShare = "2.5",
                ),
            )

        val dryRun =
            withRequestContext {
                fx.dryRun(tenant, "1000.00", tenant.businessDate)
            }
        assertEquals(version.id, dryRun.postingRuleVersionId)
        assertEquals(
            listOf("1000.00", "25.00", "975.00"),
            dryRun.legs.map { it.amount.amount.toPlainString() },
        )
        assertEquals(0, fx.journalCount(tenant), "a dry run persists nothing")

        val receipt =
            fx.inContext(tenant, MAKER) {
                postingTransactions.execute("A savings deposit") {
                    postingService.post(
                        PostFinancialFactsCommand(
                            context = fx.context(tenant, MAKER),
                            source =
                                AccountingSourceReference(
                                    "savings",
                                    "SAVINGS_DEPOSIT",
                                    uuidV7(),
                                    "dep-rule-1",
                                ),
                            intent = fx.intent("1000.00"),
                        ),
                    )
                }
            }
        val again =
            withRequestContext {
                fx.dryRun(tenant, "1000.00", tenant.businessDate)
            }

        assertEquals(dryRun, again, "same inputs, same version, same legs")
        assertEquals(
            version.id,
            dsl
                .select(POSTING_REQUEST.POSTING_RULE_VERSION_ID)
                .from(POSTING_REQUEST)
                .where(POSTING_REQUEST.ID.eq(receipt.postingRequestId))
                .fetchOne(POSTING_REQUEST.POSTING_RULE_VERSION_ID),
            "the exact rule version is durable on the request",
        )
        val lines = journals.findJournalLines(tenant.organisationId, receipt.journalEntryId)
        assertEquals(3, lines.size)
        assertEquals(
            BigDecimal("1000.000000"),
            lines.filter { it.side == PostingSide.CREDIT }.sumOf { it.functionalAmount },
        )
    }

    @Test
    fun `a posting date selects the version in force on that date, not today's`() {
        val tenant = fx.provisionTenant("rule-effective")
        val old =
            fx.activate(
                tenant,
                fx.draftVersion(tenant, from = tenant.businessDate.minusMonths(3)),
            )
        // A successor starts after the business date (#365), so today is still the old version's.
        val tomorrow = tenant.businessDate.plusDays(1)
        val new = fx.activate(tenant, fx.draftVersion(tenant, from = tomorrow, feeShare = "10"))

        val onTomorrow = withRequestContext { fx.dryRun(tenant, "100.00", tomorrow) }
        val today = withRequestContext { fx.dryRun(tenant, "100.00", tenant.businessDate) }
        val lastMonth =
            withRequestContext {
                fx.dryRun(tenant, "100.00", tenant.businessDate.minusMonths(1))
            }

        assertEquals(new.id, onTomorrow.postingRuleVersionId)
        assertEquals(old.id, today.postingRuleVersionId)
        assertEquals(old.id, lastMonth.postingRuleVersionId)
        assertEquals(3, onTomorrow.legs.size)
        assertEquals(2, lastMonth.legs.size)
    }

    @Test
    fun `no-match and ambiguous configurations are explicit failures`() {
        val tenant = fx.provisionTenant("rule-ambiguous")
        val none =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    fx.dryRun(tenant, "1.00", tenant.businessDate)
                }
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_NOT_FOUND, none.code)

        // One rule pinned to the product class, another to the currency: both match a KES posting
        // for that product at the same specificity. Approval refuses the second (#365), so the tie
        // cannot be configured through the service ...
        fx.activate(
            tenant,
            fx.draftVersion(
                tenant,
                from = tenant.businessDate,
                rule = fx.createRule(tenant, "BY-PRODUCT", productClass = "SAVINGS:REGULAR"),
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

        // ... and a tie that arrives some other way - a version activated by hand, or approved by
        // a release that predates the check - still fails loudly when a posting resolves.
        dsl
            .update(POSTING_RULE_VERSION)
            .set(POSTING_RULE_VERSION.STATUS, PostingRuleVersionStatus.ACTIVE.name)
            .where(POSTING_RULE_VERSION.ID.eq(byCurrency.id))
            .execute()
        val ambiguous =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    rules.dryRun(
                        PostingRuleDryRunCommand(
                            fx.context(tenant, MAKER),
                            fx.intent("1.00", productClass = "SAVINGS:REGULAR"),
                            tenant.businessDate,
                        ),
                    )
                }
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_AMBIGUOUS, ambiguous.code)

        // Without the product class only the currency rule matches, deterministically.
        val resolved =
            withRequestContext {
                fx.dryRun(tenant, "1.00", tenant.businessDate)
            }
        assertNotNull(resolved.postingRuleVersionId)
    }

    @Test
    fun `a fact supplied twice is refused rather than silently losing an amount`() {
        val tenant = fx.provisionTenant("rule-duplicate-fact")
        fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate))

        val duplicated =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    rules.dryRun(
                        PostingRuleDryRunCommand(
                            fx.context(tenant, MAKER),
                            PostingIntent.Facts(
                                "SAVINGS_DEPOSIT",
                                listOf(
                                    FinancialFact(
                                        "PRINCIPAL",
                                        MonetaryAmount(BigDecimal("100.00"), "KES"),
                                    ),
                                    FinancialFact(
                                        "PRINCIPAL",
                                        MonetaryAmount(BigDecimal("250.00"), "KES"),
                                    ),
                                ),
                            ),
                            tenant.businessDate,
                        ),
                    )
                }
            }
        assertEquals(PostingRulePolicy.FACT_DUPLICATED, duplicated.code)
    }
}
