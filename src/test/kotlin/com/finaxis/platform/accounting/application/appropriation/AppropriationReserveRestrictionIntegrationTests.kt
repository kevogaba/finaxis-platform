package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.ManualJournalFixture
import com.finaxis.platform.accounting.PostingRuleFixture
import com.finaxis.platform.accounting.application.manual.CreateManualJournalCommand
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.rules.PostingRuleService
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
 * R14: the surplus cannot be taken out of retained earnings, or the statutory reserve moved, by a
 * manual journal or a posting rule, which would bypass the statutory minimum.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AppropriationReserveRestrictionIntegrationTests(
    private val manual: ManualJournalService,
    rules: PostingRuleService,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val manualFx =
        ManualJournalFixture(dsl, manual, tenants, JournalSchemaFixture(dsl))
    private val ruleFx = PostingRuleFixture(dsl, rules, tenants, JournalSchemaFixture(dsl))

    // The statutory reserve never allows manual posting (V74's CHECK), so only retained
    // earnings, which may, needs its own refusal here.
    @Test
    fun `a manual journal on retained earnings is refused at creation`() {
        val tenant = manualFx.provisionTenant("appr-manual-create", manualFx.newUser("maker"))
        val account = retainedAccount(tenant)
        designate(tenant.organisationId, account, RETAINED)

        val refused =
            assertFailsWith<InvalidOperationException> { createManual(tenant, account) }

        assertEquals(PostingErrorCodes.RETAINED_EARNINGS_ACCOUNT_RESTRICTED, refused.code)
    }

    @Test
    fun `a draft whose account is designated afterwards is refused at submission`() {
        val tenant = manualFx.provisionTenant("appr-manual-submit", manualFx.newUser("maker"))
        val account = retainedAccount(tenant)
        val draft = createManual(tenant, account)
        designate(tenant.organisationId, account, RETAINED)

        val refused =
            assertFailsWith<InvalidOperationException> {
                manualFx.submit(tenant, tenant.maker, draft)
            }

        assertEquals(PostingErrorCodes.RETAINED_EARNINGS_ACCOUNT_RESTRICTED, refused.code)
    }

    @Test
    fun `a posting rule naming either account is refused at creation and submission`() {
        DESIGNATIONS.forEachIndexed { index, (designation, refusal) ->
            val tenant = ruleFx.provisionTenant("appr-rule-$index")
            val version =
                ruleFx.draftVersion(tenant, from = tenant.businessDate, feeShare = "50")
            designate(tenant.organisationId, tenant.feeAccountId, designation)

            val atSubmission =
                assertFailsWith<InvalidOperationException> { ruleFx.submit(tenant, version) }
            val other = ruleFx.provisionTenant("appr-rule-draft-$index")
            designate(other.organisationId, other.feeAccountId, designation)
            val atCreation =
                assertFailsWith<InvalidOperationException> {
                    ruleFx.draftVersion(other, from = other.businessDate, feeShare = "50")
                }

            assertEquals(refusal, atSubmission.code)
            assertEquals(refusal, atCreation.code)
        }
    }

    private fun retainedAccount(tenant: ManualJournalFixture.Tenant): UUID =
        manualFx.manualAccount(tenant.organisationId, "3100", "EQUITY", "KES")

    private fun createManual(
        tenant: ManualJournalFixture.Tenant,
        account: UUID,
    ): UUID =
        manualFx
            .inContext(tenant, tenant.maker) {
                manual.create(
                    CreateManualJournalCommand(
                        manualFx.context(tenant, tenant.maker),
                        manualFx.content(tenant, "10.00", creditAccount = account),
                    ),
                )
            }.id

    private fun designate(
        organisationId: UUID,
        accountId: UUID,
        designation: String,
    ) {
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.ACCOUNT_CLASS, "EQUITY")
            .set(GL_ACCOUNT.DESIGNATION, designation)
            .where(GL_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(GL_ACCOUNT.ID.eq(accountId))
            .execute()
    }

    private companion object {
        const val RETAINED = "RETAINED_EARNINGS"
        val DESIGNATIONS =
            listOf(
                RETAINED to PostingErrorCodes.RETAINED_EARNINGS_ACCOUNT_RESTRICTED,
                "STATUTORY_RESERVE" to
                    PostingErrorCodes.STATUTORY_RESERVE_ACCOUNT_RESTRICTED,
            )
    }
}
