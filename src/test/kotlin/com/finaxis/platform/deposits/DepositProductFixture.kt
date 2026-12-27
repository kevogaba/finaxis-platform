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
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.CreateOrUpdateTenantSettingCommand
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.application.TenantSettingsService
import com.finaxis.platform.lifecycle.withRequestContext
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
    ): Tenant {
        val pack = packs.freshPack(MARKET)
        publish(pack, FROM, types)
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
    ) = publish(tenant.pack, from, types)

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

    private fun publish(
        pack: QueryPack,
        from: LocalDate,
        types: List<String>?,
    ) {
        packs.approved(
            tenants.createPlatformOperator("deposit-pack-maker"),
            tenants.createPlatformOperator("deposit-pack-checker"),
            pack,
            from,
            packs.parametersOf(pack).filterNot { it.parameterKey == TYPES_KEY } +
                listOfNotNull(
                    types?.let { allowed ->
                        val list = allowed.joinToString(",", "[", "]") { "\"$it\"" }
                        ProposedParameter(TYPES_KEY, null, list, CITATION)
                    },
                ),
        )
    }

    private fun accounts(organisation: UUID): Map<AccountRole, UUID> =
        mapOf(
            AccountRole.CLEARING to schema.insertAccount(organisation, "1010", "ASSET"),
            AccountRole.PRINCIPAL to schema.insertAccount(organisation, "1020", "ASSET"),
            AccountRole.INTEREST_RECEIVABLE to
                schema.insertAccount(organisation, "1030", "ASSET"),
            AccountRole.FEES_RECEIVABLE to schema.insertAccount(organisation, "1040", "ASSET"),
            AccountRole.MEMBER_PAYABLE to schema.insertAccount(organisation, "2010", "LIABILITY"),
            AccountRole.INTEREST_PAYABLE to
                schema.insertAccount(organisation, "2020", "LIABILITY"),
            AccountRole.PAYOUTS_CLEARING to payoutsClearing(organisation),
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

    private fun payoutsClearing(organisation: UUID): UUID {
        val account = schema.insertAccount(organisation, "2090", "LIABILITY")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, "PAYOUTS_CLEARING")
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
        val rule =
            withRequestContext {
                ruleService.createRule(
                    CreatePostingRuleCommand(
                        organisationId = tenant.organisationId,
                        actorId = tenant.maker,
                        code = event.name.replace('_', '-'),
                        name = "Rule ${event.name}",
                        selector = PostingRuleSelector(event.name, null, null),
                    ),
                )
            }
        // What moves between two deposit accounts is stated once for each; the rest is one amount.
        val (debit, credit) =
            if (event.debits == event.credits) "${FACT}_OUT" to "${FACT}_IN" else FACT to FACT
        val legs =
            listOf(
                roleLeg(1, PostingSide.DEBIT, event.debits.single()).copy(amountSource = debit),
                roleLeg(2, PostingSide.CREDIT, event.credits.single()).copy(amountSource = credit),
            )
        val version = rules.draftVersion(tenant, BUSINESS_DATE, rule = rule.id, versionLegs = legs)
        val samples =
            setOf(debit, credit).map { FinancialFact(it, MonetaryAmount(BigDecimal("100"), "KES")) }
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
        private const val TYPES_KEY = "deposit_product_types_allowed"
        private const val SWITCH = "require_maker_checker_for_deposit_products"
        private const val FACT = "DEPOSIT"

        /** Every type a product may have. */
        val ALL_TYPES = DepositProductType.entries.map { it.name }
        private val NIL = UUID(0, 0)
        private val SETUP_PERMISSIONS =
            arrayOf(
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
