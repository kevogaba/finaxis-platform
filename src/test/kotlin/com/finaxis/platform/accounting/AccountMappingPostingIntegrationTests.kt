package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.PostingRuleFixture.Tenant
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetDecisionCommand
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.application.mapping.CreateAccountMappingSetCommand
import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleDryRunMode
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountMappingPolicy
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.accounting.support.FoundationAtomicityProbes
import com.finaxis.platform.accounting.support.PostingRuleSampleFacts
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A posting that resolves its rule's roles through an account mapping set (#518, ADR 0061 A6, R3,
 * R7): the mapped accounts carry the journal, the claim names the set, a retry replays, and a
 * posting that names no set, or an unknown one, is refused before it claims anything.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class AccountMappingPostingIntegrationTests(
    private val rules: PostingRuleService,
    private val sets: AccountMappingSetService,
    private val postingService: PostingService,
    private val postingTransactions: PostingTransactionBoundary,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    @Autowired
    private lateinit var mappingSets: AccountMappingSets
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val fixture = PostingRuleFixture(dsl, rules, tenants, schema)

    @Test
    fun `a role rule posts through an approved set and the claim names the set`() {
        val tenant = fixture.provisionTenant("map-post")
        roleRule(tenant)
        val set = approvedSet(tenant)
        val receipt = post(tenant, set.id, "map-1")

        val lines =
            dsl
                .selectFrom(JOURNAL_LINE)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(receipt.journalEntryId))
                .fetch()
        assertEquals(
            setOf(tenant.cashAccountId, tenant.liabilityAccountId),
            lines.map { it.glAccountId }.toSet(),
        )
        val claim =
            assertNotNull(
                dsl
                    .selectFrom(POSTING_REQUEST)
                    .where(POSTING_REQUEST.ID.eq(receipt.postingRequestId))
                    .fetchOne(),
            )
        assertEquals(set.id, claim.glAccountMappingSetId)
    }

    @Test
    fun `a retry replays under the same set, and a posting with no set is refused`() {
        val tenant = fixture.provisionTenant("map-replay")
        roleRule(tenant)
        val set = approvedSet(tenant)
        val first = post(tenant, set.id, "map-2")

        val replay = post(tenant, set.id, "map-2")
        assertEquals(first.journalEntryId, replay.journalEntryId)
        assertEquals(true, replay.replayed)

        assertEquals(
            PostingErrorCodes.MAPPING_SET_REQUIRED,
            assertFailsWith<ApplicationException> { post(tenant, null, "map-3") }.code,
        )
        assertEquals(
            PostingErrorCodes.MAPPING_SET_NOT_FOUND,
            assertFailsWith<ApplicationException> { post(tenant, UUID.randomUUID(), "map-4") }.code,
        )
    }

    @Test
    fun `a dry run that names no set reports the problem without legs`() {
        val tenant = fixture.provisionTenant("map-dry")
        val version = roleRule(tenant)

        val result =
            withRequestContext {
                rules.dryRun(
                    PostingRuleDryRunCommand(
                        context = fixture.context(tenant, tenant.maker),
                        intent = PostingIntent.Facts(EVENT, principal()),
                        postingDate = tenant.businessDate,
                        mode = PostingRuleDryRunMode.REPORT_PROBLEM,
                    ),
                )
            }

        assertEquals(version, result.postingRuleVersionId)
        assertEquals(emptyList(), result.legs)
        assertEquals(PostingErrorCodes.MAPPING_SET_REQUIRED, result.problem?.code)
    }

    @Test
    fun `a retry naming another set or no set is a posting conflict, not a replay`() {
        val tenant = fixture.provisionTenant("map-conflict")
        roleRule(tenant)
        val set = approvedSet(tenant)
        val other = approvedSet(tenant)
        post(tenant, set.id, "map-5")

        assertEquals(
            PostingErrorCodes.POSTING_REQUEST_CONFLICT,
            assertFailsWith<ApplicationException> { post(tenant, other.id, "map-5") }.code,
        )
        assertEquals(
            PostingErrorCodes.POSTING_REQUEST_CONFLICT,
            assertFailsWith<ApplicationException> { post(tenant, null, "map-5") }.code,
        )
    }

    @Test
    fun `a retired set refuses a new posting and still replays one made under it`() {
        val tenant = fixture.provisionTenant("map-retired")
        roleRule(tenant)
        val set = approvedSet(tenant)
        val first = post(tenant, set.id, "map-6")

        withRequestContext {
            sets.retire(
                AccountMappingSetDecisionCommand(
                    tenant.organisationId,
                    tenant.maker,
                    set.id,
                    "Superseded",
                ),
            )
        }

        assertEquals(
            PostingErrorCodes.MAPPING_SET_NOT_APPROVED,
            assertFailsWith<ConflictException> { post(tenant, set.id, "map-7") }.code,
        )
        assertEquals(first.journalEntryId, post(tenant, set.id, "map-6").journalEntryId)

        fun posted(
            organisation: UUID,
            role: AccountRole,
        ) = postingTransactions
            .execute("What a posting used") {
                listOf(mappingSets.accountPosted(organisation, first.journalEntryId, role))
            }.single()

        assertEquals(tenant.cashAccountId, posted(tenant.organisationId, AccountRole.CASH))
        assertNull(posted(tenant.organisationId, AccountRole.MEMBER_PAYABLE))
        assertNull(posted(UUID.randomUUID(), AccountRole.CASH))
    }

    @Test
    fun `a set another tenant holds is not found here`() {
        val owner = fixture.provisionTenant("map-owner")
        roleRule(owner)
        val foreign = approvedSet(owner)
        val tenant = fixture.provisionTenant("map-intruder")
        roleRule(tenant)

        assertEquals(
            PostingErrorCodes.MAPPING_SET_NOT_FOUND,
            assertFailsWith<ApplicationException> { post(tenant, foreign.id, "map-8") }.code,
        )
    }

    @Test
    fun `a role mapped to a set that lacks one of the rule's roles is refused at posting`() {
        val tenant = fixture.provisionTenant("map-missing")
        roleRule(tenant)
        val partial = approvedSet(tenant, mapOf(AccountRole.CASH to tenant.cashAccountId))

        assertEquals(
            AccountMappingPolicy.MAPPING_ROLE_MISSING,
            assertFailsWith<InvalidOperationException> { post(tenant, partial.id, "map-9") }.code,
        )
    }

    @Test
    fun `a rule that mixes a role leg with a fixed leg posts both through one set`() {
        val tenant = fixture.provisionTenant("map-mixed")
        val version =
            fixture.draftVersion(
                tenant,
                tenant.businessDate,
                versionLegs =
                    listOf(
                        leg(1, PostingSide.DEBIT, LegAccount.Role(AccountRole.CASH)),
                        leg(2, PostingSide.CREDIT, LegAccount.Fixed(tenant.liabilityAccountId)),
                    ),
            )
        fixture.activate(tenant, version)
        val set = approvedSet(tenant, mapOf(AccountRole.CASH to tenant.cashAccountId))

        val receipt = post(tenant, set.id, "map-10")

        val accounts =
            dsl
                .selectFrom(JOURNAL_LINE)
                .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(receipt.journalEntryId))
                .fetch()
                .map { it.glAccountId }
                .toSet()
        assertEquals(setOf(tenant.cashAccountId, tenant.liabilityAccountId), accounts)
    }

    @Test
    fun `a control-account role needs a sub-ledger reference on the posting`() {
        val tenant = fixture.provisionTenant("map-control")
        roleRule(tenant)
        val control =
            schema.insertControlAccount(
                tenant.organisationId,
                "2900",
                "LIABILITY",
                ControlSubledgerKind.SAVINGS_DEPOSITS,
            )
        val set =
            approvedSet(
                tenant,
                mapOf(
                    AccountRole.CASH to tenant.cashAccountId,
                    AccountRole.MEMBER_DEPOSITS to control,
                ),
            )

        assertEquals(
            PostingErrorCodes.CONTROL_ACCOUNT_REFERENCE_REQUIRED,
            assertFailsWith<ApplicationException> { post(tenant, set.id, "map-11") }.code,
        )
        assertEquals(false, post(tenant, set.id, "map-12", positionReference = "SAV-1").replayed)
    }

    @Test
    fun `a duplicate role posting applies once, and the set itself never moves`() {
        val tenant = fixture.provisionTenant("map-atomic-duplicate")
        roleRule(tenant)
        val set = approvedSet(tenant)

        harness(tenant).assertDuplicateAppliesOnce(
            mapOf(
                "posting_request" to 1L,
                "journal_entry" to 1L,
                "journal_line" to 2L,
                "reference_sequence[JOURNAL]" to 1L,
            ),
        ) { post(tenant, set.id, "map-atomic-duplicate") }
    }

    @Test
    fun `a role posting refused after its claim leaves no trace`() {
        val tenant = fixture.provisionTenant("map-atomic-refused")
        roleRule(tenant)
        val partial = approvedSet(tenant, mapOf(AccountRole.CASH to tenant.cashAccountId))

        harness(tenant).assertLeavesNoTrace(emptyMap()) {
            assertFailsWith<InvalidOperationException> { post(tenant, partial.id, "map-atomic-no") }
        }
    }

    private fun harness(tenant: Tenant) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                FoundationAtomicityProbes.postingRequestRows(tenant.organisationId),
                FoundationAtomicityProbes.journalEntryRows(tenant.organisationId),
                FoundationAtomicityProbes.journalLineRows(tenant.organisationId),
                FoundationAtomicityProbes.journalSequenceValue(tenant.organisationId),
                FoundationAtomicityProbes.accountMappingSetRows(tenant.organisationId),
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private fun approvedSet(
        tenant: Tenant,
        mappings: Map<AccountRole, UUID> =
            mapOf(
                AccountRole.CASH to tenant.cashAccountId,
                AccountRole.MEMBER_DEPOSITS to tenant.liabilityAccountId,
            ),
    ) = withRequestContext {
        val set =
            sets.create(
                CreateAccountMappingSetCommand(
                    organisationId = tenant.organisationId,
                    actorId = tenant.maker,
                    code = "MAP-${UUID.randomUUID().toString().take(8).uppercase()}",
                    name = "Mapping",
                    description = null,
                    mappings = mappings.map { AccountMapping(it.key, it.value) },
                ),
            )
        sets.submit(
            AccountMappingSetDecisionCommand(tenant.organisationId, tenant.maker, set.id),
        )
        sets.approve(
            AccountMappingSetDecisionCommand(tenant.organisationId, tenant.checker, set.id),
        )
    }

    /** A rule whose two legs name roles, submitted without a set (arithmetic only), approved. */
    private fun roleRule(tenant: Tenant): UUID {
        val version = fixture.draftVersion(tenant, tenant.businessDate, versionLegs = roleLegs())
        fixture.activate(tenant, version)
        return version.id
    }

    private fun post(
        tenant: Tenant,
        setId: UUID?,
        reference: String,
        positionReference: String? = null,
    ): PostingReceipt =
        fixture.inContext(tenant, tenant.maker) {
            postingTransactions.execute("A role posting") {
                postingService.post(
                    PostFinancialFactsCommand(
                        context = fixture.context(tenant, tenant.maker),
                        // A retry carries the same entity, so the id derives from the reference.
                        source =
                            AccountingSourceReference(
                                "map",
                                "DEPOSIT",
                                UUID.nameUUIDFromBytes(reference.toByteArray()),
                                reference,
                            ),
                        intent =
                            PostingIntent.Facts(
                                EVENT,
                                PostingRuleSampleFacts.principal(
                                    positionReference = positionReference,
                                ),
                                mappingSetId = setId,
                            ),
                    ),
                )
            }
        }

    private fun principal() = PostingRuleSampleFacts.principal()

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
        const val EVENT = "SAVINGS_DEPOSIT"
    }
}
