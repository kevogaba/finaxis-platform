package com.finaxis.platform.deposits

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
import com.finaxis.platform.accounting.domain.PostingRuleSelector
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.roleLeg
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.deposits.domain.DepositPostingEvent
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.CreateOrUpdateTenantSettingCommand
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.application.TenantSettingsService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.application.bylaw.BylawParameterInput
import com.finaxis.platform.member.application.bylaw.BylawPolicyService
import com.finaxis.platform.member.application.bylaw.ProposeBylawCommand
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.payments.LedgerObligationProvider
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport.QueryPack
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * What a deposit-product test needs of a tenant (#587): a pack of its own that says which product
 * types are allowed, receipts switched on, one approved role rule per deposit event, both control
 * accounts and an approved mapping set, all but the receipts driven through the real services. The
 * market and years are reserved for tests.
 */
internal class DepositProductFixture(
    private val context: ApplicationContext,
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    private val tenants =
        TenantAdminOrganisationFixture(bean<OrganisationProvisioningService>(), dsl)
    private val packs =
        RegulatoryQueryTestSupport(
            database.ownerDsl,
            bean<PackVersionProposalService>(),
            bean<PackVersionDecisionService>(),
        )
    private val bindings = RegulatoryBindingTestSupport(dsl, database.ownerDsl)
    private val schema = JournalSchemaFixture(dsl)
    private val ruleService = bean<PostingRuleService>()
    private val rules = PostingRuleFixture(dsl, ruleService, tenants, schema)
    private val mappingSets = bean<AccountMappingSetService>()

    /** A tenant ready to propose a deposit or savings product. */
    data class Tenant(
        val id: UUID,
        val maker: UUID,
        val checker: UUID,
        val pack: QueryPack,
        val accounts: Map<AccountRole, UUID>,
        val mappingSetId: UUID,
    ) {
        val today: LocalDate = BUSINESS_DATE
    }

    /** A tenant bound to a pack that allows [types] (null: the key is left out). */
    fun tenant(
        types: List<String>? = ALL_TYPES,
        receiptsOnly: Boolean = true,
        memberTransfers: Boolean? = null,
        interestTax: String? = null,
        unclaimed: Map<String, String> = emptyMap(),
    ): Tenant {
        val pack = packs.freshPack(MARKET)
        publish(pack, FROM, types, PackExtras(memberTransfers, interestTax, unclaimed))
        val id = bindings.insertOrganisation(market = MARKET, status = "ACTIVE")
        bindings.insertBusinessDate(id, BUSINESS_DATE)
        bindings.insertBinding(id, pack.id, "ACTIVE", effectiveFrom = FROM)
        val people = listOf(packs.bareUser("deposit-maker"), packs.bareUser("deposit-checker"))
        people.forEach { tenants.grantTenantPermissionsWithViews(id, it, *SETUP_PERMISSIONS) }
        val (maker, checker) = people
        if (receiptsOnly) store(id, "payments_through_receipts", "true", maker)
        val accounts = accounts(id)
        val ledger = ledgerTenant(id, maker, checker, accounts)
        DepositPostingEvent.entries.forEach { approveRule(ledger, it) }
        return Tenant(
            id = id,
            maker = maker,
            checker = checker,
            pack = pack,
            accounts = accounts,
            mappingSetId = approvedMappingSet(mappingSets, ledger, accounts).id,
        )
    }

    /** Publishes the next version of [tenant]'s pack, in force from [from]. */
    fun publish(
        tenant: Tenant,
        from: LocalDate,
        types: List<String>?,
        interestTax: String? = null,
    ) = publish(tenant.pack, from, types, PackExtras(interestTax = interestTax))

    /**
     * Lets the test's own products (`LedgerObligationProvider`) take what a member of [tenant]
     * pays them out of the clearing account, in any branch.
     */
    fun approveObligationRules(tenant: Tenant) {
        val ledger = ledgerTenant(tenant.id, tenant.maker, tenant.checker, tenant.accounts)
        val clearing = AccountRole.CLEARING
        approveRule(
            ledger,
            LedgerObligationProvider.EVENT,
            clearing to LedgerObligationProvider.PAID,
            AccountRole.FEES to LedgerObligationProvider.PAID,
        )
        approveRule(
            ledger,
            "CLEARING_MOVED",
            clearing to "CLEARING_OUT",
            clearing to "CLEARING_IN",
        )
        bean<OrganisationSettingsStore>().upsertSetting(
            tenant.id,
            "payments_mapping_set_id",
            "${tenant.mappingSetId}",
            "STRING",
            false,
            tenant.maker,
        )
    }

    /** Another approved mapping set of [tenant], with [changes] to the accounts of its own. */
    fun mappingSetWith(
        tenant: Tenant,
        changes: Map<AccountRole, UUID>,
    ): UUID =
        approvedMappingSet(
            mappingSets,
            ledgerTenant(tenant.id, tenant.maker, tenant.checker, tenant.accounts),
            tenant.accounts + changes,
        ).id

    /** Another approved mapping set of [tenant] that maps every role but [without]. */
    fun mappingSetWithout(
        tenant: Tenant,
        without: AccountRole,
    ): UUID =
        approvedMappingSet(
            mappingSets,
            ledgerTenant(tenant.id, tenant.maker, tenant.checker, tenant.accounts),
            tenant.accounts - without,
        ).id

    /** Stores [tenant]'s switch [key] for a second person, on product terms by default (N13). */
    fun switchSecondPerson(
        tenant: Tenant,
        on: Boolean,
        key: String = SWITCH,
    ) {
        if (!on) {
            // As an approved request of ADR 0066 leaves it: the settings routes refuse a `false`.
            store(tenant.id, key, "false", tenant.maker)
            return
        }
        withRequestContext {
            bean<TenantSettingsService>().createOrUpdate(
                CreateOrUpdateTenantSettingCommand(
                    organisationId = tenant.id,
                    key = key,
                    value = "true",
                    actorId = tenant.maker,
                ),
            )
        }
    }

    /** Approves by-laws of [tenant] from [from] that ask at least [monthly] a month, if any. */
    fun approveBylaws(
        tenant: Tenant,
        monthly: String?,
        from: LocalDate = BUSINESS_DATE,
        more: Map<String, Any> = emptyMap(),
    ) {
        val values =
            mapOf(
                "entrance_fee" to money("500"),
                "minimum_share_capital" to money("1000"),
                "exit_notice_days" to 60,
                "dormancy_months" to 12,
                "allowed_member_types" to listOf("INDIVIDUAL"),
            ) + listOfNotNull(monthly?.let { "minimum_monthly_deposit" to money(it) }) + more
        val bylaws = bean<BylawPolicyService>()
        val version =
            withRequestContext {
                bylaws.propose(
                    ProposeBylawCommand(
                        MemberActor(tenant.maker, tenant.id),
                        from,
                        values.map { (key, value) -> BylawParameterInput(key, value) },
                    ),
                )
            }
        withRequestContext { bylaws.approve(MemberActor(tenant.checker, tenant.id), version.id) }
    }

    private fun money(amount: String) = mapOf("amount" to amount, "currency" to "KES")

    /** Another account of [tenant], which is no control account. */
    fun plainLiability(tenant: Tenant): UUID = schema.insertAccount(tenant.id, "2999", "LIABILITY")

    /** A user of the tenant's context with no grant of any kind. */
    fun outsider(): UUID = packs.bareUser("deposit-outsider")

    private fun store(
        organisation: UUID,
        key: String,
        value: String,
        actor: UUID,
    ) {
        bean<OrganisationSettingsStore>()
            .upsertSetting(organisation, key, value, "BOOLEAN", false, actor)
    }

    /** What a pack may say about deposits beside the product types. */
    private data class PackExtras(
        val memberTransfers: Boolean? = null,
        val interestTax: String? = null,
        val unclaimed: Map<String, String> = emptyMap(),
    )

    private fun publish(
        pack: QueryPack,
        from: LocalDate,
        types: List<String>?,
        extras: PackExtras,
    ) {
        packs.approved(
            tenants.createPlatformOperator("deposit-pack-maker"),
            tenants.createPlatformOperator("deposit-pack-checker"),
            pack,
            from,
            packs.parametersOf(pack).filterNot {
                it.parameterKey in DEPOSIT_KEYS
            } +
                listOfNotNull(
                    types?.let { allowed ->
                        val list = allowed.joinToString(",", "[", "]") { "\"$it\"" }
                        ProposedParameter(TYPES_KEY, null, list, CITATION)
                    },
                    extras.memberTransfers?.let {
                        ProposedParameter(TRANSFERS_KEY, null, "$it", CITATION)
                    },
                    extras.interestTax?.let {
                        ProposedParameter(TAX_KEY, null, "\"$it\"", LAW)
                    },
                ) +
                extras.unclaimed.map { (key, value) ->
                    ProposedParameter(key, null, value, LAW)
                },
        )
    }

    private fun accounts(organisation: UUID): Map<AccountRole, UUID> =
        mapOf(
            AccountRole.CLEARING to
                clearing(organisation, "1010", "ASSET", "RECEIPTS_CLEARING"),
            AccountRole.SETTLEMENT to schema.insertAccount(organisation, "1015", "ASSET"),
            AccountRole.PRINCIPAL to schema.insertAccount(organisation, "1020", "ASSET"),
            AccountRole.INTEREST_RECEIVABLE to
                schema.insertAccount(organisation, "1030", "ASSET"),
            AccountRole.FEES_RECEIVABLE to schema.insertAccount(organisation, "1040", "ASSET"),
            AccountRole.MEMBER_PAYABLE to schema.insertAccount(organisation, "2010", "LIABILITY"),
            AccountRole.INTEREST_PAYABLE to
                control(organisation, "2020", ControlSubledgerKind.ACCRUED_INTEREST_PAYABLE),
            AccountRole.TAX_PAYABLE to schema.insertAccount(organisation, "2030", "LIABILITY"),
            AccountRole.PAYOUTS_CLEARING to
                clearing(organisation, "2090", "LIABILITY", "PAYOUTS_CLEARING"),
            AccountRole.DEPOSIT_INTEREST_RESERVE to
                schema.insertAccount(organisation, "3010", "EQUITY"),
            AccountRole.UNCLAIMED_RESERVE to
                schema.insertAccount(organisation, "3020", "EQUITY"),
            AccountRole.FEES to schema.insertAccount(organisation, "4010", "INCOME"),
            AccountRole.INTEREST_EXPENSE to schema.insertAccount(organisation, "5010", "EXPENSE"),
            AccountRole.MEMBER_DEPOSITS to
                control(organisation, "2100", ControlSubledgerKind.MEMBER_DEPOSITS),
            AccountRole.SAVINGS_DEPOSITS to
                control(organisation, "2200", ControlSubledgerKind.SAVINGS_DEPOSITS),
        )

    private fun control(
        organisation: UUID,
        code: String,
        kind: ControlSubledgerKind,
    ): UUID = schema.insertControlAccount(organisation, code, "LIABILITY", kind)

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
    private fun ledgerTenant(
        organisation: UUID,
        maker: UUID,
        checker: UUID,
        accounts: Map<AccountRole, UUID>,
    ) = PostingRuleFixture.Tenant(
        organisationId = organisation,
        branchId = NIL,
        businessDate = BUSINESS_DATE,
        cashAccountId = accounts.getValue(AccountRole.CLEARING),
        liabilityAccountId = accounts.getValue(AccountRole.MEMBER_PAYABLE),
        feeAccountId = NIL,
        ruleId = NIL,
        checker = checker,
        maker = maker,
    )

    private fun approveRule(
        tenant: PostingRuleFixture.Tenant,
        event: DepositPostingEvent,
    ) {
        // What may arrive in another branch is stated once for each side; the rest is one amount.
        val (debit, credit) =
            if (event in BETWEEN_ACCOUNTS) "${FACT}_OUT" to "${FACT}_IN" else FACT to FACT
        approveRule(
            tenant,
            event.name,
            event.debits.single() to debit,
            event.credits.single() to credit,
        )
    }

    /** Approves the rule of [event], which moves the fact of each side on its role's account. */
    private fun approveRule(
        tenant: PostingRuleFixture.Tenant,
        event: String,
        debit: Pair<AccountRole, String>,
        credit: Pair<AccountRole, String>,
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
        val legs =
            listOf(
                roleLeg(1, PostingSide.DEBIT, debit.first).copy(amountSource = debit.second),
                roleLeg(2, PostingSide.CREDIT, credit.first).copy(amountSource = credit.second),
            )
        val version = rules.draftVersion(tenant, BUSINESS_DATE, rule = rule.id, versionLegs = legs)
        val sample = MonetaryAmount(BigDecimal("100"), "KES")
        val samples = setOf(debit.second, credit.second).map { FinancialFact(it, sample) }
        rules.submit(tenant, version, samples)
        withRequestContext {
            ruleService.approve(rules.transition(tenant, version.id, tenant.checker))
        }
    }

    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

    companion object {
        /** The market of every pack and tenant of this fixture (never deployed). */
        const val MARKET = "XA"

        /** The start of each tenant's first pack version and binding. */
        val FROM: LocalDate = LocalDate.of(2093, 1, 1)

        /** Every tenant's business date. */
        val BUSINESS_DATE: LocalDate = LocalDate.of(2093, 6, 1)

        private const val CITATION = "owner decision 23-12-2026"

        /** What only a law may say is cited to one. */
        private const val LAW = "Act 1 of 2093, s 1"
        private const val TYPES_KEY = "deposit_product_types_allowed"
        private const val TRANSFERS_KEY = "member_to_member_transfer_allowed"
        private const val TAX_KEY = "interest_withholding_tax_percent"
        private val DEPOSIT_KEYS = setOf(TYPES_KEY, TRANSFERS_KEY, TAX_KEY)
        private const val SWITCH = "require_maker_checker_for_deposit_products"
        private val BETWEEN_ACCOUNTS =
            setOf(
                DepositPostingEvent.SAVINGS_TRANSFER,
                DepositPostingEvent.SAVINGS_TO_BOSA,
                DepositPostingEvent.BOSA_INTEREST_TO_SAVINGS,
                DepositPostingEvent.DIVIDEND_TO_SAVINGS,
                DepositPostingEvent.LOAN_TO_SAVINGS,
            ) + FamilyPolicy.all.flatMap { it.offsetEvents.values }
        private const val FACT = "DEPOSIT"

        /** Every type a product may have. */
        val ALL_TYPES = DepositProductType.entries.map { it.name }
        private val NIL = UUID(0, 0)
        private val SETUP_PERMISSIONS =
            arrayOf(
                "bylaw.propose",
                "bylaw.approve",
                "account_mapping.propose",
                "account_mapping.approve",
                "posting_rule.create",
                "posting_rule.update",
                "posting_rule.submit",
                "posting_rule.approve",
                DepositPermissions.BOSA_PRODUCT_PROPOSE,
                DepositPermissions.BOSA_PRODUCT_APPROVE,
                DepositPermissions.SAVINGS_PRODUCT_PROPOSE,
                DepositPermissions.SAVINGS_PRODUCT_APPROVE,
                "settings.update",
            )
    }
}
