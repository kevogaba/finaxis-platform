package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.PostingRuleFixture.Companion.MAKER
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.application.rules.SubmitPostingRuleVersionCommand
import com.finaxis.platform.accounting.domain.AccountResolution
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.ExchangeRulePolicy
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRulePolicy
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.PostingRuleSampleFacts
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION_TRANSITION_LOG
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
import kotlin.test.assertNull

/**
 * What submission and approval prove about a version's legs before it can govern a posting (#365,
 * RUL-13 and RUL-14).
 *
 * Until now a version was approvable if it had a debit and a credit and its splits had residuals;
 * a rule that could never balance, one whose sample amounts could not be split, or one moving a
 * control account with no position to name was found by the first product transaction that used it,
 * inside that transaction. Submission now runs a preview itself, and the control-account check
 * lives in the validator the engine, the dry run and the preview share.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingRuleSubmissionIntegrationTests(
    private val rules: PostingRuleService,
    private val sets: AccountMappingSetService,
    private val postingService: PostingService,
    private val postingTransactions: PostingTransactionBoundary,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val schema = JournalSchemaFixture(dsl)
    private val fx =
        PostingRuleFixture(
            dsl,
            rules,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            schema,
        )

    @Test
    fun `submission without sample facts is refused and the version stays a draft`() {
        val tenant = fx.provisionTenant("submit-no-preview")
        val version = fx.draftVersion(tenant, from = tenant.businessDate)

        val refused =
            assertFailsWith<InvalidOperationException> { fx.submit(tenant, version, emptyList()) }

        assertEquals(PostingErrorCodes.POSTING_RULE_PREVIEW_REQUIRED, refused.code)
        assertEquals(PostingRuleVersionStatus.DRAFT, fx.version(tenant, version.id).status)
        assertEquals(emptyList(), fx.transitionNames(tenant, version.id))

        assertEquals(PostingRuleVersionStatus.PENDING_APPROVAL, fx.submit(tenant, version).status)
    }

    @Test
    fun `a preview that cannot post stops the submission with the posting's own code`() {
        val tenant = fx.provisionTenant("submit-preview-fails")
        val version =
            fx.draftVersion(tenant, from = tenant.businessDate, feeShare = "50")

        fun refusedWith(facts: List<FinancialFact>) =
            assertFailsWith<InvalidOperationException> { fx.submit(tenant, version, facts) }.code

        assertEquals(
            PostingErrorCodes.LEG_CURRENCY_NOT_ACCOUNT_CURRENCY,
            refusedWith(PostingRuleSampleFacts.principal(currency = "USD")),
            "the sample is judged by the pass a posting runs, so a USD leg on a KES account is " +
                "refused",
        )
        assertEquals(
            PostingRulePolicy.FACT_UNUSED,
            refusedWith(PostingRuleSampleFacts.principal() + extraFact()),
            "a fact no leg consumes is refused as a posting would refuse it",
        )
        assertEquals(
            MoneyPolicy.AMOUNT_NOT_POSITIVE,
            refusedWith(PostingRuleSampleFacts.principal(amount = "0.01")),
            "half of one minor unit rounds to a zero leg, which no journal can hold",
        )
        fx.deactivateAccount(tenant, tenant.feeAccountId)
        assertEquals(
            PostingErrorCodes.ACCOUNT_NOT_POSTABLE,
            refusedWith(PostingRuleSampleFacts.principal()),
            "an account deactivated since the draft was written",
        )

        assertEquals(PostingRuleVersionStatus.DRAFT, fx.version(tenant, version.id).status)
        assertEquals(emptyList(), fx.transitionNames(tenant, version.id))
    }

    @Test
    fun `a version that can never balance is refused at submission and again at approval`() {
        val tenant = fx.provisionTenant("submit-never-balances")
        val shortCredit =
            fx.draftVersion(
                tenant,
                from = tenant.businessDate,
                versionLegs =
                    listOf(
                        leg(1, PostingSide.DEBIT, tenant.cashAccountId),
                        leg(2, PostingSide.CREDIT, tenant.liabilityAccountId, percentage = "60"),
                    ),
            )

        val atSubmission =
            assertFailsWith<InvalidOperationException> { fx.submit(tenant, shortCredit) }
        assertEquals(PostingRulePolicy.LEGS_NEVER_BALANCE, atSubmission.code)

        // A version that reached PENDING_APPROVAL some other way - submitted by a release that
        // predates the check - is still refused by the checker's approval. That release logged
        // its submission, which approval now requires (#364, fail-closed separation of duties).
        dsl
            .update(POSTING_RULE_VERSION)
            .set(POSTING_RULE_VERSION.STATUS, PostingRuleVersionStatus.PENDING_APPROVAL.name)
            .where(POSTING_RULE_VERSION.ID.eq(shortCredit.id))
            .execute()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(POSTING_RULE_VERSION_TRANSITION_LOG)
            .set(POSTING_RULE_VERSION_TRANSITION_LOG.ORGANISATION_ID, tenant.organisationId)
            .set(POSTING_RULE_VERSION_TRANSITION_LOG.ENTITY_ID, shortCredit.id)
            .set(POSTING_RULE_VERSION_TRANSITION_LOG.TRANSITION_NAME, "SUBMIT")
            .set(POSTING_RULE_VERSION_TRANSITION_LOG.STATUS_FROM, "DRAFT")
            .set(POSTING_RULE_VERSION_TRANSITION_LOG.STATUS_TO, "PENDING_APPROVAL")
            .set(POSTING_RULE_VERSION_TRANSITION_LOG.CREATED_AT, now)
            .set(POSTING_RULE_VERSION_TRANSITION_LOG.CREATED_BY, MAKER)
            .set(POSTING_RULE_VERSION_TRANSITION_LOG.UPDATED_AT, now)
            .execute()
        val atApproval =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    rules.approve(fx.transition(tenant, shortCredit.id, tenant.checker))
                }
            }
        assertEquals(PostingRulePolicy.LEGS_NEVER_BALANCE, atApproval.code)
        assertEquals(
            PostingRuleVersionStatus.PENDING_APPROVAL,
            fx.version(tenant, shortCredit.id).status,
        )
    }

    /**
     * RUL-14. The rule credits the savings control account from `PRINCIPAL`. A fact that names no
     * position cannot be traced by the control-account drill-down, so every route that judges the
     * legs - submission, the dry run, a posting - refuses it with one code, and one that names the
     * position passes all of them.
     */
    @Test
    fun `a control account line needs a sub-ledger reference on every route that judges it`() {
        val tenant = fx.provisionTenant("submit-control")
        val control =
            schema.insertControlAccount(
                tenant.organisationId,
                "2020",
                "LIABILITY",
                ControlSubledgerKind.SAVINGS_DEPOSITS,
            )
        val version =
            fx.draftVersion(
                tenant,
                from = tenant.businessDate,
                versionLegs =
                    listOf(
                        leg(1, PostingSide.DEBIT, tenant.cashAccountId),
                        leg(2, PostingSide.CREDIT, control),
                    ),
            )

        val atSubmission =
            assertFailsWith<InvalidOperationException> { fx.submit(tenant, version) }
        assertEquals(PostingErrorCodes.CONTROL_ACCOUNT_REFERENCE_REQUIRED, atSubmission.code)
        assertEquals(PostingRuleVersionStatus.DRAFT, fx.version(tenant, version.id).status)

        fx.submit(tenant, version, PostingRuleSampleFacts.principal(positionReference = "SAV-1"))
        withRequestContext {
            rules.approve(fx.transition(tenant, version.id, tenant.checker))
        }

        val dryRunWithout =
            assertFailsWith<InvalidOperationException> {
                withRequestContext { fx.dryRun(tenant, "100.00", tenant.businessDate) }
            }
        assertEquals(PostingErrorCodes.CONTROL_ACCOUNT_REFERENCE_REQUIRED, dryRunWithout.code)
        val dryRunWith =
            withRequestContext {
                rules.dryRun(
                    PostingRuleDryRunCommand(
                        fx.context(tenant, MAKER),
                        fx.intent("100.00", positionReference = "SAV-1"),
                        tenant.businessDate,
                    ),
                )
            }
        assertEquals(
            listOf("SAV-1", "SAV-1"),
            dryRunWith.legs.map { it.subledgerReference },
            "each leg takes the reference of the fact it draws from",
        )

        val refusedPosting =
            assertFailsWith<InvalidOperationException> { post(tenant, "dep-control-1", null) }
        assertEquals(PostingErrorCodes.CONTROL_ACCOUNT_REFERENCE_REQUIRED, refusedPosting.code)
        assertEquals(0, fx.journalCount(tenant), "a refused posting leaves no journal behind")

        post(tenant, "dep-control-2", "SAV-1")
        assertEquals(1, fx.journalCount(tenant))
    }

    private fun post(
        tenant: PostingRuleFixture.Tenant,
        key: String,
        positionReference: String?,
    ) = fx.inContext(tenant, MAKER) {
        postingTransactions.execute("A savings deposit") {
            postingService.post(
                PostFinancialFactsCommand(
                    context = fx.context(tenant, MAKER),
                    source = AccountingSourceReference("savings", "SAVINGS_DEPOSIT", uuidV7(), key),
                    intent = fx.intent("100.00", positionReference = positionReference),
                ),
            )
        }
    }

    private fun extraFact() = PostingRuleSampleFacts.principal().map { it.copy(code = "FEE") }

    private fun leg(
        number: Int,
        side: PostingSide,
        account: UUID,
        percentage: String = "100",
    ) = PostingRuleLeg(
        number,
        side,
        LegAccount.Fixed(account),
        "PRINCIPAL",
        BigDecimal(percentage),
        false,
        null,
    )

    @Test
    fun `a version with role legs submits on arithmetic alone when it names no set`() {
        val tenant = fx.provisionTenant("submit-r4-arithmetic")
        val version =
            fx.draftVersion(tenant, tenant.businessDate, versionLegs = cashAndDepositsLegs())

        assertEquals(PostingRuleVersionStatus.PENDING_APPROVAL, fx.submit(tenant, version).status)
    }

    @Test
    fun `without a set, a rounding leg cannot absorb a gap that is not rounding`() {
        val tenant = fx.provisionTenant("submit-r4-rounding")
        val legs =
            listOf(
                roleLeg(1, PostingSide.DEBIT, AccountRole.CASH),
                roleLeg(2, PostingSide.CREDIT, AccountRole.MEMBER_DEPOSITS)
                    .copy(amountSource = "PROCEEDS"),
                PostingRuleLeg(
                    3,
                    null,
                    LegAccount.Fixed(fxRoundingAccount(tenant)),
                    null,
                    BigDecimal("100"),
                    isResidual = false,
                    narrative = null,
                    isRounding = true,
                ),
            )
        val version = fx.draftVersion(tenant, tenant.businessDate, versionLegs = legs)
        val facts =
            PostingRuleSampleFacts.principal("100.00") +
                FinancialFact("PROCEEDS", MonetaryAmount(BigDecimal("90.00"), "KES"))

        val refused =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    rules.submit(
                        SubmitPostingRuleVersionCommand(
                            organisationId = tenant.organisationId,
                            actorId = tenant.maker,
                            versionId = version.id,
                            previewFacts = facts,
                        ),
                    )
                }
            }

        assertEquals(PostingErrorCodes.FX_ROUNDING_LINE_INVALID, refused.code)
    }

    private fun fxRoundingAccount(tenant: PostingRuleFixture.Tenant): UUID =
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

    @Test
    fun `a version submitted through a set is previewed through it, and a bad set is refused`() {
        val tenant = fx.provisionTenant("submit-r4-set")
        val usdCash = schema.insertAccount(tenant.organisationId, "1050", "ASSET", "USD")
        val version =
            fx.draftVersion(tenant, tenant.businessDate, versionLegs = cashAndDepositsLegs())

        val draft = draftMappingSet(sets, tenant, cashAndDepositsMappings(tenant))
        assertEquals(
            PostingErrorCodes.MAPPING_SET_NOT_APPROVED,
            assertFailsWith<ConflictException> { submitThrough(tenant, version.id, draft.id) }.code,
        )

        val crossing =
            approvedMappingSet(
                sets,
                tenant,
                mapOf(
                    AccountRole.CASH to usdCash,
                    AccountRole.MEMBER_DEPOSITS to tenant.liabilityAccountId,
                ),
            )
        assertEquals(
            ExchangeRulePolicy.FACT_CURRENCY_CONFLICT,
            assertFailsWith<InvalidOperationException> {
                submitThrough(tenant, version.id, crossing.id)
            }.code,
        )

        val sound = approvedMappingSet(sets, tenant, cashAndDepositsMappings(tenant))
        assertEquals(
            PostingRuleVersionStatus.PENDING_APPROVAL,
            submitThrough(tenant, version.id, sound.id).status,
        )
    }

    private fun submitThrough(
        tenant: PostingRuleFixture.Tenant,
        versionId: UUID,
        setId: UUID,
    ) = withRequestContext {
        rules.submit(
            SubmitPostingRuleVersionCommand(
                organisationId = tenant.organisationId,
                actorId = tenant.maker,
                versionId = versionId,
                previewFacts = PostingRuleSampleFacts.principal(),
                mappingSetId = setId,
            ),
        )
    }
}
