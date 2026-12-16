package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A posting rule cannot post to the tenant's `FX_REVALUATION` account (`V54`, ADR 0055 decision
 * 4): the account takes a revaluation journal and its reversal, and a rule's journal is neither.
 * The refusal is the account's own code, at the three moments a rule meets the chart: drafting a
 * version, submitting one drafted before the account was designated (the submission previews the
 * legs through the pass a posting runs), and so before approval can ever make it govern a posting.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class FxRevaluationRuleRestrictionIntegrationTests(
    rules: PostingRuleService,
    private val dsl: DSLContext,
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
    fun `a version submitted after its account became the revaluation account is refused`() {
        val tenant = fx.provisionTenant("fx-rule-submit")
        val version = fx.draftVersion(tenant, from = tenant.businessDate, feeShare = "50")

        designate(tenant.organisationId, tenant.feeAccountId)

        val refused = assertFailsWith<InvalidOperationException> { fx.submit(tenant, version) }

        assertEquals(PostingErrorCodes.FX_REVALUATION_ACCOUNT_RESTRICTED, refused.code)
        assertEquals(PostingRuleVersionStatus.DRAFT, fx.version(tenant, version.id).status)
        assertEquals(emptyList(), fx.transitionNames(tenant, version.id))
    }

    @Test
    fun `a version naming the revaluation account cannot even be drafted`() {
        val tenant = fx.provisionTenant("fx-rule-draft")
        designate(tenant.organisationId, tenant.feeAccountId)

        val refused =
            assertFailsWith<InvalidOperationException> {
                fx.draftVersion(tenant, from = tenant.businessDate, feeShare = "50")
            }

        assertEquals(PostingErrorCodes.FX_REVALUATION_ACCOUNT_RESTRICTED, refused.code)
        // The same rule, with legs that avoid the account, is drafted and submitted as ever.
        val clean = fx.draftVersion(tenant, from = tenant.businessDate)
        assertEquals(PostingRuleVersionStatus.PENDING_APPROVAL, fx.submit(tenant, clean).status)
    }

    private fun designate(
        organisationId: UUID,
        accountId: UUID,
    ) {
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "FX_REVALUATION")
            .where(GL_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT.ID.eq(accountId))
            .execute()
    }
}
