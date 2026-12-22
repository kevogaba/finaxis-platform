package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.PostingRuleFixture.Tenant
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetDecisionCommand
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.application.mapping.CreateAccountMappingSetCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountMappingSet
import com.finaxis.platform.accounting.domain.AccountMappingSetStatus
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING_SET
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
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Mapping sets against posting-rule versions (#518, ADR 0061 A6, rulings R2 and the compatibility
 * checks): a set whose resolved legs a rule's own shape refuses is refused at the act that would
 * pair them, from either side, and a set or version the other cannot touch is left alone.
 *
 * The pair under test is a `PRINCIPAL` fact whose two legs sit on a KES asset and a USD liability,
 * which no posting can carry: the exchange shape refuses it whichever of the two acts comes second.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AccountMappingCompatibilityIntegrationTests(
    private val rules: PostingRuleService,
    private val sets: AccountMappingSetService,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fixture = PostingRuleFixture(dsl, rules, tenants, schema)

    @Test
    fun `a set whose roles would span two currencies is refused by a rule that names them`() {
        val tenant = fixture.provisionTenant("compat-rule-first")
        val usdLiability = schema.insertAccount(tenant.organisationId, "2050", "LIABILITY", "USD")
        val version =
            fixture.draftVersion(tenant, tenant.businessDate, versionLegs = roleLegs())
        fixture.activate(tenant, version)

        val set = createSet(tenant, usdLiability)
        val refusal =
            assertFailsWith<ConflictException> {
                withRequestContext { sets.submit(decision(tenant.maker, set)) }
            }

        assertEquals(PostingErrorCodes.MAPPING_SET_SHAPE_CONFLICT, refusal.code)
        assertTrue(refusal.safeDetail.contains(RULE_CODE), refusal.safeDetail)
        assertTrue(refusal.safeDetail.contains(FACT_CONFLICT), refusal.safeDetail)
        assertFalse(refusal.safeDetail.contains("Exception"), refusal.safeDetail)
    }

    @Test
    fun `a rule refused by an approved set that maps its roles across two currencies names it`() {
        val tenant = fixture.provisionTenant("compat-set-first")
        val usdLiability = schema.insertAccount(tenant.organisationId, "2050", "LIABILITY", "USD")
        val set = createSet(tenant, usdLiability)
        withRequestContext { sets.submit(decision(tenant.maker, set)) }
        withRequestContext { sets.approve(decision(tenant.checker, set)) }

        val version = fixture.draftVersion(tenant, tenant.businessDate, versionLegs = roleLegs())
        fixture.submit(tenant, version)
        val refusal =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    rules.approve(fixture.transition(tenant, version.id, tenant.checker))
                }
            }

        assertEquals(PostingErrorCodes.MAPPING_SET_SHAPE_CONFLICT, refusal.code)
        assertTrue(refusal.safeDetail.contains(set.code), refusal.safeDetail)
        assertTrue(refusal.safeDetail.contains(FACT_CONFLICT), refusal.safeDetail)
        assertFalse(refusal.safeDetail.contains("Exception"), refusal.safeDetail)
        val status = fixture.version(tenant, version.id).status
        assertEquals(PostingRuleVersionStatus.PENDING_APPROVAL, status)
    }

    @Test
    fun `a set that maps only some of a rule's roles is not checked against that rule`() {
        val tenant = fixture.provisionTenant("compat-partial")
        val set = createSet(tenant, tenant.cashAccountId, roles = listOf(AccountRole.CASH))
        withRequestContext { sets.submit(decision(tenant.maker, set)) }
        withRequestContext { sets.approve(decision(tenant.checker, set)) }

        val version =
            fixture.activate(
                tenant,
                fixture.draftVersion(tenant, tenant.businessDate, versionLegs = roleLegs()),
            )

        assertEquals(PostingRuleVersionStatus.ACTIVE, version.status)
    }

    @Test
    fun `a version governing today blocks a set, and one whose window ended does not`() {
        val tenant = fixture.provisionTenant("compat-retired")
        val usdLiability = schema.insertAccount(tenant.organisationId, "2050", "LIABILITY", "USD")
        val version =
            fixture.activate(
                tenant,
                fixture.draftVersion(
                    tenant,
                    tenant.businessDate.minusDays(5),
                    versionLegs = roleLegs(),
                ),
            )
        val set = createSet(tenant, usdLiability)

        assertFailsWith<ConflictException> {
            withRequestContext { sets.submit(decision(tenant.maker, set)) }
        }

        // The window a successor's supersession leaves behind once the day has moved on: it ended
        // yesterday, so it governs no date from today. Retirement itself cannot reach this state.
        dsl
            .update(POSTING_RULE_VERSION)
            .set(POSTING_RULE_VERSION.EFFECTIVE_TO, tenant.businessDate.minusDays(1))
            .where(POSTING_RULE_VERSION.ID.eq(version.id))
            .execute()
        withRequestContext { sets.submit(decision(tenant.maker, set)) }
        withRequestContext { sets.approve(decision(tenant.checker, set)) }

        assertEquals(
            AccountMappingSetStatus.APPROVED.name,
            dsl.fetchValue(GL_ACCOUNT_MAPPING_SET.STATUS, GL_ACCOUNT_MAPPING_SET.ID.eq(set.id)),
        )
    }

    private fun createSet(
        tenant: Tenant,
        usdLiability: UUID,
        roles: List<AccountRole> = listOf(AccountRole.CASH, AccountRole.MEMBER_DEPOSITS),
    ) = withRequestContext {
        sets.create(
            CreateAccountMappingSetCommand(
                organisationId = tenant.organisationId,
                actorId = tenant.maker,
                code = "COMPAT-${UUID.randomUUID().toString().take(8).uppercase()}",
                name = "Compatibility",
                description = null,
                mappings =
                    roles.map { role ->
                        AccountMapping(
                            role,
                            if (role == AccountRole.CASH) tenant.cashAccountId else usdLiability,
                        )
                    },
            ),
        )
    }

    private fun decision(
        actor: UUID,
        set: AccountMappingSet,
    ) = AccountMappingSetDecisionCommand(set.organisationId, actor, set.id)

    /** A debit on the cash role and a credit on the member-deposits role, both for `PRINCIPAL`. */
    private fun roleLegs() =
        listOf(
            PostingRuleLeg(
                1,
                PostingSide.DEBIT,
                LegAccount.Role(AccountRole.CASH),
                "PRINCIPAL",
                BigDecimal("100"),
                isResidual = false,
                narrative = null,
            ),
            PostingRuleLeg(
                2,
                PostingSide.CREDIT,
                LegAccount.Role(AccountRole.MEMBER_DEPOSITS),
                "PRINCIPAL",
                BigDecimal("100"),
                isResidual = false,
                narrative = null,
            ),
        )

    private companion object {
        const val RULE_CODE = "SAVINGS-DEPOSIT"
        const val FACT_CONFLICT = "more than one currency"
    }
}
