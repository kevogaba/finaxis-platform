package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.PostingRuleFixture.Tenant
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetDecisionCommand
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.application.mapping.CreateAccountMappingSetCommand
import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountMappingPolicy
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The coverage a product asks of a mapping set before it posts (#518, ADR 0061 R6): for each
 * event, the rules a posting would select on the date are the rules whose roles the set must map,
 * judged by the same selection (currency pins, product class) the posting itself uses.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AccountMappingSetsIntegrationTests(
    rules: PostingRuleService,
    private val sets: AccountMappingSetService,
    private val mappingSets: AccountMappingSets,
    private val postingTransactions: PostingTransactionBoundary,
    dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fixture = PostingRuleFixture(dsl, rules, tenants, schema)

    @Test
    fun `a set that maps every role of the rule that posts an event covers it`() {
        val tenant = fixture.provisionTenant("covers")
        activate(tenant, tenant.ruleId, generalLegs(tenant))
        val set = approvedSet(tenant, cashAndDepositsMappings(tenant))

        covers(tenant, set.id, SAVINGS_DEPOSIT, null)
    }

    @Test
    fun `a role the event's rule names and the set does not map is refused, by name`() {
        val tenant = fixture.provisionTenant("covers-missing")
        activate(tenant, tenant.ruleId, generalLegs(tenant))
        val set = approvedSet(tenant, mapOf(AccountRole.CASH to tenant.cashAccountId))

        val refusal =
            assertFailsWith<InvalidOperationException> {
                covers(tenant, set.id, SAVINGS_DEPOSIT, null)
            }

        assertEquals(AccountMappingPolicy.MAPPING_ROLE_MISSING, refusal.code)
        assertTrue(refusal.safeDetail.contains("MEMBER_DEPOSITS"), refusal.safeDetail)
    }

    @Test
    fun `an event no approved rule version resolves is refused as having no rule`() {
        val tenant = fixture.provisionTenant("covers-no-rule")
        val set = approvedSet(tenant, mapOf(AccountRole.CASH to tenant.cashAccountId))

        assertEquals(
            PostingErrorCodes.POSTING_RULE_NOT_FOUND,
            assertFailsWith<InvalidOperationException> {
                covers(tenant, set.id, "LOAN_DISBURSEMENT", null)
            }.code,
        )
    }

    @Test
    fun `a set that is not approved covers nothing`() {
        val tenant = fixture.provisionTenant("covers-draft")
        activate(tenant, tenant.ruleId, generalLegs(tenant))
        val draft =
            withRequestContext {
                sets.create(createCommand(tenant, mapOf(AccountRole.CASH to tenant.cashAccountId)))
            }

        assertEquals(
            PostingErrorCodes.MAPPING_SET_NOT_APPROVED,
            assertFailsWith<ConflictException> {
                covers(tenant, draft.id, SAVINGS_DEPOSIT, null)
            }.code,
        )
    }

    @Test
    fun `a currency-pinned rule is selected for its currency, so its roles must be mapped`() {
        val tenant = fixture.provisionTenant("covers-currency")
        activate(tenant, tenant.ruleId, generalLegs(tenant))
        val usdRule = fixture.createRule(tenant, "SAVINGS-USD", currencyCode = "USD")
        activate(tenant, usdRule, principalLegs(tenant))
        val partial =
            approvedSet(
                tenant,
                cashAndDepositsMappings(tenant),
            )

        val refusal =
            assertFailsWith<InvalidOperationException> {
                covers(tenant, partial.id, SAVINGS_DEPOSIT, null)
            }
        assertTrue(refusal.safeDetail.contains("PRINCIPAL"), refusal.safeDetail)

        val full =
            approvedSet(
                tenant,
                mapOf(
                    AccountRole.CASH to tenant.cashAccountId,
                    AccountRole.MEMBER_DEPOSITS to tenant.liabilityAccountId,
                    AccountRole.PRINCIPAL to tenant.cashAccountId,
                ),
            )
        covers(tenant, full.id, SAVINGS_DEPOSIT, null)
    }

    @Test
    fun `a product-specific rule is selected only for its product class`() {
        val tenant = fixture.provisionTenant("covers-product")
        activate(tenant, tenant.ruleId, generalLegs(tenant))
        val premium = fixture.createRule(tenant, "SAVINGS-PREMIUM", productClass = PREMIUM)
        activate(tenant, premium, settlementLegs(tenant))
        val general =
            approvedSet(
                tenant,
                cashAndDepositsMappings(tenant),
            )

        assertEquals(
            AccountMappingPolicy.MAPPING_ROLE_MISSING,
            assertFailsWith<InvalidOperationException> {
                covers(tenant, general.id, SAVINGS_DEPOSIT, PREMIUM)
            }.code,
        )
        covers(tenant, general.id, SAVINGS_DEPOSIT, null)

        val withSettlement =
            approvedSet(
                tenant,
                mapOf(
                    AccountRole.CASH to tenant.cashAccountId,
                    AccountRole.MEMBER_DEPOSITS to tenant.liabilityAccountId,
                    AccountRole.SETTLEMENT to tenant.cashAccountId,
                ),
            )
        covers(tenant, withSettlement.id, SAVINGS_DEPOSIT, PREMIUM)
    }

    @Test
    fun `a set says whether it maps a role to the control account of a class`() {
        val tenant = fixture.provisionTenant("control")
        val savings =
            schema.insertControlAccount(
                tenant.organisationId,
                "2100",
                "LIABILITY",
                ControlSubledgerKind.SAVINGS_DEPOSITS,
            )
        val set =
            approvedSet(
                tenant,
                mapOf(
                    AccountRole.SAVINGS_DEPOSITS to savings,
                    AccountRole.MEMBER_DEPOSITS to tenant.liabilityAccountId,
                ),
            )
        val maps = { role: AccountRole, kind: ControlSubledgerKind ->
            withRequestContext {
                postingTransactions.execute("The control account behind a role") {
                    mappingSets.mapsControl(tenant.organisationId, set.id, role, kind)
                }
            }
        }

        assertTrue(maps(AccountRole.SAVINGS_DEPOSITS, ControlSubledgerKind.SAVINGS_DEPOSITS))
        assertFalse(maps(AccountRole.SAVINGS_DEPOSITS, ControlSubledgerKind.MEMBER_DEPOSITS))
        assertFalse(maps(AccountRole.MEMBER_DEPOSITS, ControlSubledgerKind.MEMBER_DEPOSITS))
        assertFalse(maps(AccountRole.CLEARING, ControlSubledgerKind.SAVINGS_DEPOSITS))
    }

    private fun covers(
        tenant: Tenant,
        setId: UUID,
        eventCode: String,
        productClass: String?,
    ) {
        withRequestContext {
            postingTransactions.execute("A product covered by a mapping set") {
                mappingSets.requireCovers(
                    organisationId = tenant.organisationId,
                    mappingSetId = setId,
                    eventCodes = setOf(eventCode),
                    productClass = productClass,
                    date = tenant.businessDate,
                )
            }
        }
    }

    private fun activate(
        tenant: Tenant,
        rule: UUID,
        legs: List<PostingRuleLeg>,
    ) {
        val version =
            fixture.draftVersion(tenant, tenant.businessDate, rule = rule, versionLegs = legs)
        fixture.activate(tenant, version)
    }

    private fun approvedSet(
        tenant: Tenant,
        mappings: Map<AccountRole, UUID>,
    ) = withRequestContext {
        val set = sets.create(createCommand(tenant, mappings))
        sets.submit(AccountMappingSetDecisionCommand(tenant.organisationId, tenant.maker, set.id))
        sets.approve(
            AccountMappingSetDecisionCommand(tenant.organisationId, tenant.checker, set.id),
        )
    }

    private fun createCommand(
        tenant: Tenant,
        mappings: Map<AccountRole, UUID>,
    ) = CreateAccountMappingSetCommand(
        organisationId = tenant.organisationId,
        actorId = tenant.maker,
        code = "COVER-${UUID.randomUUID().toString().take(8).uppercase()}",
        name = "Coverage",
        description = null,
        mappings = mappings.map { AccountMapping(it.key, it.value) },
    )

    /** Debit cash for the cash role, credit the member-deposits role; both for `PRINCIPAL`. */
    private fun generalLegs(tenant: Tenant) =
        roleLegs(tenant, AccountRole.CASH, AccountRole.MEMBER_DEPOSITS)

    /** A debit on the settlement role, credited to a fixed liability. */
    private fun settlementLegs(tenant: Tenant) = roleLegs(tenant, AccountRole.SETTLEMENT, null)

    /** A debit on the principal role, credited to a fixed liability. */
    private fun principalLegs(tenant: Tenant) = roleLegs(tenant, AccountRole.PRINCIPAL, null)

    private fun roleLegs(
        tenant: Tenant,
        debit: AccountRole,
        credit: AccountRole?,
    ): List<PostingRuleLeg> =
        listOf(
            leg(1, PostingSide.DEBIT, LegAccount.Role(debit)),
            leg(
                2,
                PostingSide.CREDIT,
                credit?.let { LegAccount.Role(it) } ?: LegAccount.Fixed(tenant.liabilityAccountId),
            ),
        )

    private fun leg(
        number: Int,
        side: PostingSide,
        account: LegAccount,
    ) = PostingRuleLeg(
        number,
        side,
        account,
        "PRINCIPAL",
        BigDecimal("100"),
        isResidual = false,
        narrative = null,
    )

    private companion object {
        const val SAVINGS_DEPOSIT = "SAVINGS_DEPOSIT"
        const val PREMIUM = "SAVINGS:PREMIUM"
    }
}
