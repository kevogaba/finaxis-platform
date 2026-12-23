package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunMode
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.application.rules.PreviewPostingRuleVersionCommand
import com.finaxis.platform.accounting.application.rules.SubmitPostingRuleVersionCommand
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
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
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/**
 * The branch of a fact is the tenant's own, on every route that reads facts (#519, ADR 0061 D3).
 *
 * A fact that names another tenant's branch and one that names no branch at all are refused by the
 * same code and message, so a caller cannot probe another tenant's identifiers through these
 * routes.
 * The tenant's own branch is accepted, and a refused submission leaves the version in DRAFT.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingRuleBranchIntegrationTests(
    private val rules: PostingRuleService,
    dsl: DSLContext,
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
    fun `a dry run refuses another tenant's branch as an unknown one, and takes its own`() {
        val tenant = fx.provisionTenant("branch-dry-run")
        val other = fx.provisionTenant("branch-dry-run-other")
        fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate))

        val foreign = refusal { dryRun(tenant, principal(other.branchId)) }
        val unknown = refusal { dryRun(tenant, principal(uuidV7())) }

        assertEquals(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION, foreign.first)
        assertEquals(unknown, foreign, "another tenant's branch is refused as an unknown one is")
        val own = withRequestContext { dryRun(tenant, principal(tenant.branchId)) }
        assertNotNull(own.legs.firstOrNull(), "the tenant's own branch is accepted")
    }

    @Test
    fun `a version preview refuses another tenant's branch as an unknown one, and takes its own`() {
        val tenant = fx.provisionTenant("branch-preview")
        val other = fx.provisionTenant("branch-preview-other")
        val version = fx.draftVersion(tenant, from = tenant.businessDate)

        val foreign = refusal { preview(tenant, version.id, principal(other.branchId)) }
        val unknown = refusal { preview(tenant, version.id, principal(uuidV7())) }

        assertEquals(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION, foreign.first)
        assertEquals(unknown, foreign, "another tenant's branch is refused as an unknown one is")
        val own = withRequestContext { preview(tenant, version.id, principal(tenant.branchId)) }
        assertEquals(version.id, own.version.id, "the tenant's own branch is accepted")
    }

    @Test
    fun `a submission refuses another tenant's branch exactly as an unknown one, stays in DRAFT`() {
        val tenant = fx.provisionTenant("branch-submit")
        val other = fx.provisionTenant("branch-submit-other")
        val version = fx.draftVersion(tenant, from = tenant.businessDate)

        val foreign = refusal { submit(tenant, version.id, principal(other.branchId)) }
        val unknown = refusal { submit(tenant, version.id, principal(uuidV7())) }

        assertEquals(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION, foreign.first)
        assertEquals(unknown, foreign, "another tenant's branch is refused as an unknown one is")
        assertEquals(
            PostingRuleVersionStatus.DRAFT,
            fx.version(tenant, version.id).status,
            "a refused submission leaves the version in DRAFT",
        )

        val own = withRequestContext { submit(tenant, version.id, principal(tenant.branchId)) }
        assertEquals(
            PostingRuleVersionStatus.PENDING_APPROVAL,
            own.status,
            "the tenant's own branch is accepted, and the version is submitted",
        )
    }

    @Test
    fun `a foreign branch on any fact is refused, not only the principal`() {
        val tenant = fx.provisionTenant("branch-any-fact")
        val other = fx.provisionTenant("branch-any-fact-other")
        fx.activate(tenant, fx.draftVersion(tenant, from = tenant.businessDate))
        val facts =
            listOf(
                principal(tenant.branchId),
                FinancialFact(
                    "FEE",
                    MonetaryAmount(BigDecimal("5.00"), FUNCTIONAL),
                    branchId = other.branchId,
                ),
            )

        val refused =
            refusal {
                rules.dryRun(
                    PostingRuleDryRunCommand(
                        fx.context(tenant, tenant.maker),
                        PostingIntent.Facts("SAVINGS_DEPOSIT", facts, null),
                        tenant.businessDate,
                        PostingRuleDryRunMode.STRICT,
                    ),
                )
            }

        assertEquals(PostingErrorCodes.BRANCH_NOT_IN_ORGANISATION, refused.first)
    }

    private fun principal(branchId: UUID) =
        FinancialFact(
            "PRINCIPAL",
            MonetaryAmount(BigDecimal("1000.00"), FUNCTIONAL),
            branchId = branchId,
        )

    private fun dryRun(
        tenant: PostingRuleFixture.Tenant,
        fact: FinancialFact,
    ) = rules.dryRun(
        PostingRuleDryRunCommand(
            fx.context(tenant, tenant.maker),
            PostingIntent.Facts("SAVINGS_DEPOSIT", listOf(fact), null),
            tenant.businessDate,
            PostingRuleDryRunMode.STRICT,
        ),
    )

    private fun preview(
        tenant: PostingRuleFixture.Tenant,
        versionId: UUID,
        fact: FinancialFact,
    ) = rules.previewVersion(
        PreviewPostingRuleVersionCommand(
            organisationId = tenant.organisationId,
            actorId = tenant.maker,
            versionId = versionId,
            facts = listOf(fact),
        ),
    )

    private fun submit(
        tenant: PostingRuleFixture.Tenant,
        versionId: UUID,
        fact: FinancialFact,
    ) = rules.submit(
        SubmitPostingRuleVersionCommand(
            organisationId = tenant.organisationId,
            actorId = tenant.maker,
            versionId = versionId,
            previewFacts = listOf(fact),
        ),
    )

    /** The code and message a refused call answers with, under one request context. */
    private fun refusal(call: () -> Any): Pair<String, String> {
        val failure =
            assertFailsWith<InvalidOperationException> { withRequestContext { call() } }
        return failure.code to failure.safeDetail
    }

    private companion object {
        const val FUNCTIONAL = "KES"
    }
}
