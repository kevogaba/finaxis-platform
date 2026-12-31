package com.finaxis.platform.lending

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.PostingRuleFixture
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.rules.CreatePostingRuleCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.approvedMappingSet
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleSelector
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.roleLeg
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.lending.LendingFixture.Tenant
import com.finaxis.platform.lending.application.policy.LoanApprovalPolicyService
import com.finaxis.platform.lending.application.policy.LoanPolicyTerms
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.AmountBand
import com.finaxis.platform.lending.domain.LoanPostingEvent
import com.finaxis.platform.lending.domain.LoanStageType
import com.finaxis.platform.lending.domain.PolicyStage
import com.finaxis.platform.lending.domain.StageRejectionRule
import com.finaxis.platform.lending.domain.StageScope
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.application.bylaw.BylawParameterInput
import com.finaxis.platform.member.application.bylaw.BylawPolicyService
import com.finaxis.platform.member.application.bylaw.ProposeBylawCommand
import com.finaxis.platform.member.application.query.MemberActor
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * A society ready to state the terms of a loan product (#605): what [LendingFixture] gives it,
 * receipts switched on, an approval policy in force, one approved rule for each loan event, the
 * control accounts and an approved mapping set.
 */
internal class LoanProductFixture(
    private val context: ApplicationContext,
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    val lending = LendingFixture(context, dsl, database)
    private val schema = JournalSchemaFixture(dsl)
    private val ruleService = bean<PostingRuleService>()
    private val rules =
        PostingRuleFixture(
            dsl,
            ruleService,
            TenantAdminOrganisationFixture(bean<OrganisationProvisioningService>(), dsl),
            schema,
        )
    private val mappingSets = bean<AccountMappingSetService>()

    /** A society and what the terms of its products refer to. */
    data class Society(
        val tenant: Tenant,
        val accounts: Map<AccountRole, UUID>,
        val mappingSet: UUID,
        val policy: UUID,
    )

    /** A society whose pack says [law] beside or instead of [LendingFixture.LAW]. */
    fun society(
        law: Map<String, String> = emptyMap(),
        receiptsOnly: Boolean = true,
    ): Society {
        val tenant = lending.tenant(law = LendingFixture.LAW + law, more = LEDGER)
        if (receiptsOnly) {
            bean<OrganisationSettingsStore>().upsertSetting(
                tenant.id,
                "payments_through_receipts",
                "true",
                "BOOLEAN",
                false,
                tenant.maker,
            )
        }
        val accounts = accounts(tenant.id)
        val ledger = ledger(tenant, accounts)
        LoanPostingEvent.entries.forEach { approveRule(ledger, it.name, legsOf(it)) }
        return Society(
            tenant = tenant,
            accounts = accounts,
            mappingSet = approvedMappingSet(mappingSets, ledger, accounts).id,
            policy = approvedPolicy(tenant, tenant.today),
        )
    }

    /** Another approved mapping set, of [accounts]. */
    fun mappingSet(
        society: Society,
        accounts: Map<AccountRole, UUID>,
    ): UUID = approvedMappingSet(mappingSets, ledger(society.tenant, accounts), accounts).id

    /** A plain account of the society. */
    fun account(
        society: Society,
        code: String,
        accountClass: String,
    ): UUID = schema.insertAccount(society.tenant.id, code, accountClass)

    /** The society's control account of savings, which only a loan paid into them needs. */
    fun savingsAccount(society: Society): UUID =
        schema.insertControlAccount(
            society.tenant.id,
            "2200",
            "LIABILITY",
            ControlSubledgerKind.SAVINGS_DEPOSITS,
        )

    /** An approved policy [code], in force from [from]; one person of the board decides. */
    fun approvedPolicy(
        tenant: Tenant,
        from: LocalDate,
        code: String = "STANDARD",
        stages: List<PolicyStage> = listOf(BOARD),
    ): UUID {
        val policies = bean<LoanApprovalPolicyService>()
        return withRequestContext {
            val terms = LoanPolicyTerms(code, "Standard", from, stages)
            val id = policies.propose(LendingActor(tenant.maker, tenant.id), terms).id
            policies.approve(LendingActor(tenant.checker, tenant.id), id).id
        }
    }

    /** Approves by-laws of [tenant], in force from today, that also say [more]. */
    fun approveBylaws(
        tenant: Tenant,
        more: Map<String, Any>,
    ) {
        val values =
            mapOf(
                "entrance_fee" to money("500"),
                "minimum_share_capital" to money("1000"),
                "exit_notice_days" to 60,
                "dormancy_months" to 12,
                "allowed_member_types" to listOf("INDIVIDUAL"),
            ) + more
        val bylaws = bean<BylawPolicyService>()
        withRequestContext {
            val version =
                bylaws.propose(
                    ProposeBylawCommand(
                        MemberActor(tenant.maker, tenant.id),
                        tenant.today,
                        values.map { (key, value) -> BylawParameterInput(key, value) },
                    ),
                )
            bylaws.approve(MemberActor(tenant.checker, tenant.id), version.id)
        }
    }

    /** An amount as the by-laws hold it. */
    fun money(amount: String) = mapOf("amount" to amount, "currency" to "KES")

    private fun accounts(organisation: UUID): Map<AccountRole, UUID> =
        mapOf(
            AccountRole.CLEARING to
                clearing(organisation, "1010", "ASSET", "RECEIPTS_CLEARING"),
            AccountRole.PRINCIPAL to
                control(organisation, "1100", ControlSubledgerKind.LOAN_PRINCIPAL),
            AccountRole.INTEREST_RECEIVABLE to
                control(organisation, "1110", ControlSubledgerKind.ACCRUED_INTEREST_RECEIVABLE),
            AccountRole.FEES_RECEIVABLE to schema.insertAccount(organisation, "1120", "ASSET"),
            AccountRole.MEMBER_PAYABLE to schema.insertAccount(organisation, "2010", "LIABILITY"),
            AccountRole.INSURANCE_PAYABLE to
                schema.insertAccount(organisation, "2020", "LIABILITY"),
            AccountRole.PAYOUTS_CLEARING to
                clearing(organisation, "2090", "LIABILITY", "PAYOUTS_CLEARING"),
            AccountRole.INTEREST_INCOME to schema.insertAccount(organisation, "4010", "INCOME"),
            AccountRole.FEES to schema.insertAccount(organisation, "4020", "INCOME"),
            AccountRole.PENALTY_INCOME to schema.insertAccount(organisation, "4030", "INCOME"),
        )

    private fun control(
        organisation: UUID,
        code: String,
        kind: ControlSubledgerKind,
    ): UUID = schema.insertControlAccount(organisation, code, "ASSET", kind)

    private fun clearing(
        organisation: UUID,
        code: String,
        accountClass: String,
        designation: String,
    ): UUID {
        val account = schema.insertAccount(organisation, code, accountClass)
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, designation)
            .set(GL_ACCOUNT.BALANCE_WATCH, "CLEARING")
            .where(GL_ACCOUNT.ID.eq(account))
            .execute()
        return account
    }

    /** The accounting fixtures' view of the tenant; the ids it does not use are nil. */
    private fun ledger(
        tenant: Tenant,
        accounts: Map<AccountRole, UUID>,
    ) = PostingRuleFixture.Tenant(
        organisationId = tenant.id,
        branchId = NIL,
        businessDate = tenant.today,
        cashAccountId = accounts.getValue(AccountRole.CLEARING),
        liabilityAccountId = accounts.getValue(AccountRole.MEMBER_PAYABLE),
        feeAccountId = NIL,
        ruleId = NIL,
        checker = tenant.checker,
        maker = tenant.maker,
    )

    /** Approves the rule of [event], another module's event included, that posts [legs]. */
    fun approveRule(
        society: Society,
        event: String,
        legs: List<PostingRuleLeg>,
    ) = approveRule(ledger(society.tenant, society.accounts), event, legs)

    private fun approveRule(
        tenant: PostingRuleFixture.Tenant,
        event: String,
        legs: List<PostingRuleLeg>,
    ) {
        val rule =
            withRequestContext {
                ruleService.createRule(
                    CreatePostingRuleCommand(
                        organisationId = tenant.organisationId,
                        actorId = tenant.maker,
                        code = event.replace('_', '-'),
                        name = "Rule $event",
                        selector = PostingRuleSelector(event, null, null),
                    ),
                )
            }
        val version =
            rules.draftVersion(
                tenant,
                tenant.businessDate,
                rule = rule.id,
                versionLegs = legs,
            )
        val sample = MonetaryAmount(BigDecimal("100"), "KES")
        rules.submit(
            tenant,
            version,
            legs.mapNotNull { it.amountSource }.distinct().map { FinancialFact(it, sample) },
        )
        withRequestContext {
            ruleService.approve(rules.transition(tenant, version.id, tenant.checker))
        }
    }

    private fun legsOf(event: LoanPostingEvent): List<PostingRuleLeg> =
        event.legs
            .flatMap { leg ->
                listOf(
                    Triple(PostingSide.DEBIT, leg.debit, leg.fact.name),
                    Triple(PostingSide.CREDIT, leg.credit, leg.fact.name),
                )
            }.mapIndexed { index, (side, role, fact) ->
                roleLeg(index + 1, side, role).copy(amountSource = fact)
            }

    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

    companion object {
        /** The stage of the board, for every loan. */
        val BOARD =
            PolicyStage(
                sequence = 1,
                type = LoanStageType.BOARD,
                band = AmountBand(BigDecimal.ZERO, null),
                flags = emptySet(),
                scope = StageScope.TENANT,
                quorum = 1,
                rejectionRule = StageRejectionRule.ANY_REJECTS,
                mayOverrideAppraisal = false,
            )
        private val NIL = UUID(0, 0)
        private val LEDGER =
            listOf(
                "bylaw.propose",
                "bylaw.approve",
                "account_mapping.propose",
                "account_mapping.approve",
                "posting_rule.create",
                "posting_rule.update",
                "posting_rule.submit",
                "posting_rule.approve",
            )
    }
}
