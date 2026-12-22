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
 * A posting rule cannot post to the tenant's `INTER_BRANCH` account (`V70`, ADR 0061 A1): the
 * account takes the engine's balancing line and its reversal, and a rule's journal is neither. The
 * refusal is the account's own code, at the two moments a rule meets the chart: drafting a version
 * that names it, and submitting one drafted before the account was designated (the submission
 * previews the legs through the pass a posting runs). A manual journal is refused earlier, by the
 * account's `manual_posting_allowed = false`, which the designation's shape requires.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class InterBranchRuleRestrictionIntegrationTests(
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
    fun `a version submitted after its account became the inter-branch account is refused`() {
        val tenant = fx.provisionTenant("inter-branch-rule-submit")
        val version = fx.draftVersion(tenant, from = tenant.businessDate)

        designate(tenant.organisationId, tenant.liabilityAccountId)

        val refused = assertFailsWith<InvalidOperationException> { fx.submit(tenant, version) }

        assertEquals(PostingErrorCodes.INTER_BRANCH_ACCOUNT_RESTRICTED, refused.code)
        assertEquals(PostingRuleVersionStatus.DRAFT, fx.version(tenant, version.id).status)
        assertEquals(emptyList(), fx.transitionNames(tenant, version.id))
    }

    @Test
    fun `a version naming the inter-branch account cannot even be drafted`() {
        val tenant = fx.provisionTenant("inter-branch-rule-draft")
        designate(tenant.organisationId, tenant.liabilityAccountId)

        val refused =
            assertFailsWith<InvalidOperationException> {
                fx.draftVersion(tenant, from = tenant.businessDate)
            }

        assertEquals(PostingErrorCodes.INTER_BRANCH_ACCOUNT_RESTRICTED, refused.code)
    }

    private fun designate(
        organisationId: UUID,
        accountId: UUID,
    ) {
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "INTER_BRANCH")
            .where(GL_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT.ID.eq(accountId))
            .execute()
    }
}
