package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunMode
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.AccountResolution
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.ExchangeRulePolicy
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An exchange rule against PostgreSQL (#447, ADR 0057 decisions 2, 3 and 8): a rule whose facts
 * are in different currencies posts through one approved version, the rounding leg the author
 * declared is derived and bounded by the engine, and a version that can never post is refused at
 * submission.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class PostingRuleExchangeIntegrationTests(
    private val rules: PostingRuleService,
    private val postingService: PostingService,
    private val postingTransactions: PostingTransactionBoundary,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fixture = PostingRuleFixture(dsl, rules, tenants, schema)

    private class Exchange(
        val tenant: PostingRuleFixture.Tenant,
        val usdCash: UUID,
        val eurCash: UUID,
        val rounding: UUID,
        val ruleId: UUID,
    )

    @Test
    fun `an exchange posts through one rule and the rounding leg carries the minor unit`() {
        val x = exchange("xr-post")
        val version =
            fixture.draftVersion(
                x.tenant,
                x.tenant.businessDate,
                rule = x.ruleId,
                versionLegs = legs(x),
            )
        fixture.submit(x.tenant, version, facts("100.01", "129.53", "100.00", "129.542948"))
        withRequestContext {
            rules.approve(fixture.transition(x.tenant, version.id, x.tenant.checker))
        }

        val receipt =
            fixture.inContext(x.tenant, PostingRuleFixture.MAKER) {
                postingTransactions.execute("An exchange") {
                    postingService.post(
                        PostFinancialFactsCommand(
                            context = fixture.context(x.tenant, PostingRuleFixture.MAKER),
                            source =
                                AccountingSourceReference("fx", "EXCHANGE", uuidV7(), "xr-1"),
                            intent =
                                PostingIntent.Facts(
                                    "SAVINGS_DEPOSIT",
                                    facts("100.01", "129.53", "100.00", "129.542948"),
                                    PRODUCT_CLASS,
                                ),
                        ),
                    )
                }
            }

        val lines =
            dsl
                .selectFrom(JOURNAL_LINE)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(receipt.journalEntryId))
                .orderBy(JOURNAL_LINE.LINE_NUMBER)
                .fetch()
        assertEquals(3, lines.size)
        val roundingLine = lines.single { it.glAccountId == x.rounding }
        assertEquals("CREDIT", roundingLine.direction)
        assertEquals(0, BigDecimal("0.01").compareTo(roundingLine.functionalAmount))
    }

    @Test
    fun `a retry of a rule posting that derived a rounding leg replays the one journal`() {
        val x = exchange("xr-replay")
        val version =
            fixture.draftVersion(
                x.tenant,
                x.tenant.businessDate,
                rule = x.ruleId,
                versionLegs = legs(x),
            )
        val facts = facts("100.01", "129.53", "100.00", "129.542948")
        fixture.submit(x.tenant, version, facts)
        withRequestContext {
            rules.approve(fixture.transition(x.tenant, version.id, x.tenant.checker))
        }
        val source = AccountingSourceReference("fx", "EXCHANGE", uuidV7(), "xr-replay-1")

        fun post(withFacts: List<FinancialFact>) =
            fixture.inContext(x.tenant, PostingRuleFixture.MAKER) {
                postingTransactions.execute("An exchange") {
                    postingService.post(
                        PostFinancialFactsCommand(
                            context = fixture.context(x.tenant, PostingRuleFixture.MAKER),
                            source = source,
                            intent =
                                PostingIntent.Facts(
                                    "SAVINGS_DEPOSIT",
                                    withFacts,
                                    PRODUCT_CLASS,
                                ),
                        ),
                    )
                }
            }

        val first = post(facts)
        // The retry carries the same asserted facts; the derived rounding line is a resolved leg
        // and is not hashed (ADR 0023, ADR 0057 decision 6), so it is the same request.
        val second = post(facts.reversed())

        assertFalse(first.replayed)
        assertTrue(second.replayed)
        assertEquals(first.journalEntryId, second.journalEntryId)
        assertEquals(1, fixture.journalCount(x.tenant))
        assertEquals(
            3,
            dsl.fetchCount(JOURNAL_LINE, JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(first.journalEntryId)),
        )
        // A different declared rate is a different request on the same source reference.
        val conflicting =
            assertFailsWith<ConflictException> {
                post(facts("100.01", "129.53", "100.00", "129.542949"))
            }
        assertEquals(PostingErrorCodes.POSTING_REQUEST_CONFLICT, conflicting.code)
        assertEquals(1, fixture.journalCount(x.tenant))
    }

    @Test
    fun `a gap that is not rounding is refused and the dry run says why`() {
        val x = exchange("xr-gap")
        val version =
            fixture.draftVersion(
                x.tenant,
                x.tenant.businessDate,
                rule = x.ruleId,
                versionLegs = legs(x),
            )

        // EUR 100.00 at 129.5 is 12950.00 against 12954.30: four shillings is a real difference.
        val refused =
            assertFailsWith<InvalidOperationException> {
                fixture.submit(x.tenant, version, facts("100.01", "129.53", "100.00", "129.5"))
            }
        assertEquals(PostingErrorCodes.FX_ROUNDING_LINE_INVALID, refused.code)
    }

    @Test
    fun `an exchange whose sides agree posts no rounding line`() {
        val x = exchange("xr-exact")
        val version =
            fixture.draftVersion(
                x.tenant,
                x.tenant.businessDate,
                rule = x.ruleId,
                versionLegs = legs(x),
            )
        fixture.submit(x.tenant, version, facts("100.00", "129.5", "100.00", "129.5"))
        withRequestContext {
            rules.approve(fixture.transition(x.tenant, version.id, x.tenant.checker))
        }

        val dry =
            withRequestContext {
                rules.dryRun(
                    PostingRuleDryRunCommand(
                        fixture.context(x.tenant, x.tenant.maker),
                        PostingIntent.Facts(
                            "SAVINGS_DEPOSIT",
                            facts("100.00", "129.5", "100.00", "129.5"),
                            PRODUCT_CLASS,
                        ),
                        x.tenant.businessDate,
                        PostingRuleDryRunMode.STRICT,
                    ),
                )
            }
        assertEquals(2, dry.legs.size)
        assertNull(dry.problem)
    }

    @Test
    fun `a fact on accounts of two currencies is refused at submission`() {
        val x = exchange("xr-conflict")
        val kesCash = x.tenant.cashAccountId
        val version =
            fixture.draftVersion(
                x.tenant,
                x.tenant.businessDate,
                rule = x.ruleId,
                versionLegs =
                    listOf(
                        leg(1, PostingSide.DEBIT, x.usdCash, "GIVEN", percentage = "50"),
                        leg(2, PostingSide.DEBIT, kesCash, "GIVEN", residual = true),
                        leg(3, PostingSide.CREDIT, x.eurCash, "RECEIVED"),
                    ),
            )

        val refused =
            assertFailsWith<InvalidOperationException> {
                fixture.submit(x.tenant, version, facts("100.00", "129.5", "100.00", "129.5"))
            }
        assertEquals(ExchangeRulePolicy.FACT_CURRENCY_CONFLICT, refused.code)
    }

    @Test
    fun `a rounding leg must name the tenant's FX-rounding account`() {
        val x = exchange("xr-account")
        val version =
            fixture.draftVersion(
                x.tenant,
                x.tenant.businessDate,
                rule = x.ruleId,
                versionLegs = legs(x, roundingAccount = x.tenant.feeAccountId),
            )

        val refused =
            assertFailsWith<InvalidOperationException> {
                fixture.submit(x.tenant, version, facts("100.00", "129.5", "100.00", "129.5"))
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_LEGS_INVALID, refused.code)
    }

    @Test
    fun `a version holds at most one rounding leg`() {
        val x = exchange("xr-two")
        val refused =
            assertFailsWith<InvalidOperationException> {
                fixture.draftVersion(
                    x.tenant,
                    x.tenant.businessDate,
                    rule = x.ruleId,
                    versionLegs = legs(x) + rounding(4, x.rounding),
                )
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_LEGS_INVALID, refused.code)
    }

    // ---- fixture -------------------------------------------------------------------------------

    private fun exchange(label: String): Exchange {
        val tenant = fixture.provisionTenant(label)
        val usdCash = schema.insertAccount(tenant.organisationId, "1020", "ASSET", "USD")
        val eurCash = schema.insertAccount(tenant.organisationId, "1030", "ASSET", "EUR")
        val rounding =
            dsl
                .insertInto(GL_ACCOUNT)
                .set(GL_ACCOUNT.IS_MONETARY, false)
                .set(GL_ACCOUNT.ORGANISATION_ID, tenant.organisationId)
                .set(GL_ACCOUNT.ACCOUNT_CODE, "5090")
                .set(GL_ACCOUNT.ACCOUNT_NAME, "FX rounding")
                .set(GL_ACCOUNT.ACCOUNT_CLASS, "EXPENSE")
                .set(GL_ACCOUNT.ACCOUNT_USAGE, "POSTABLE")
                .set(GL_ACCOUNT.MANUAL_POSTING_ALLOWED, true)
                .set(GL_ACCOUNT.CURRENCY_CODE, "KES")
                .set(GL_ACCOUNT.DESIGNATION, "FX_ROUNDING")
                .set(GL_ACCOUNT.STATUS, "ACTIVE")
                .set(GL_ACCOUNT.CREATED_AT, OffsetDateTime.now())
                .set(GL_ACCOUNT.UPDATED_AT, OffsetDateTime.now())
                .returning(GL_ACCOUNT.ID)
                .fetchOne()!!
                .id!!
        val ruleId = fixture.createRule(tenant, "FX-EXCHANGE", productClass = PRODUCT_CLASS)
        return Exchange(tenant, usdCash, eurCash, rounding, ruleId)
    }

    /** USD given (debited), EUR received (credited), and the declared rounding leg. */
    private fun legs(
        x: Exchange,
        roundingAccount: UUID = x.rounding,
    ) = listOf(
        leg(1, PostingSide.DEBIT, x.usdCash, "GIVEN"),
        leg(2, PostingSide.CREDIT, x.eurCash, "RECEIVED"),
        rounding(3, roundingAccount),
    )

    private fun leg(
        number: Int,
        side: PostingSide,
        account: UUID,
        source: String,
        percentage: String = "100",
        residual: Boolean = false,
    ) = PostingRuleLeg(
        number,
        side,
        LegAccount.Fixed(account),
        source,
        BigDecimal(percentage),
        residual,
        null,
    )

    private fun rounding(
        number: Int,
        account: UUID,
    ) = PostingRuleLeg(
        number,
        null,
        LegAccount.Fixed(account),
        null,
        BigDecimal("100"),
        isResidual = false,
        narrative = null,
        isRounding = true,
    )

    private fun facts(
        usd: String,
        usdRate: String,
        eur: String,
        eurRate: String,
    ) = listOf(
        FinancialFact(
            "GIVEN",
            MonetaryAmount(BigDecimal(usd), "USD"),
            functionalPerUnitRate = BigDecimal(usdRate),
        ),
        FinancialFact(
            "RECEIVED",
            MonetaryAmount(BigDecimal(eur), "EUR"),
            functionalPerUnitRate = BigDecimal(eurRate),
        ),
    )

    private companion object {
        const val PRODUCT_CLASS = "EXCHANGE"
    }
}
