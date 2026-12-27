package com.finaxis.platform.shares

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
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport.QueryPack
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import com.finaxis.platform.shares.domain.SharePermissions
import com.finaxis.platform.shares.domain.SharePostingEvent
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * What a share-product test needs of a tenant (#553): a pack of its own whose three share keys the
 * test chooses, by-laws in force, one approved role rule per share event and an approved mapping
 * set, all driven through the real services. The market and years are reserved for tests.
 */
internal class ShareProductFixture(
    private val context: ApplicationContext,
    dsl: DSLContext,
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
    private val bylaws = bean<BylawPolicyService>()

    /** A tenant ready to propose a share product. */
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

    /** What the tenant's pack says of shares; null leaves the key out. */
    data class PackFlags(
        val refundAllowed: Boolean? = true,
        val seizable: Boolean? = true,
        val increaseNeedsApproval: Boolean? = false,
        /** The ownership cap (#554), a decimal string. */
        val maxOwnership: String? = null,
        /** Whether shares may be transferred, and after how many months (#556). */
        val transferAllowed: Boolean? = null,
        val minHoldingMonths: Int? = null,
        /** The days of notice before an offset (#558). */
        val offsetNoticeDays: Int? = null,
        /** The bases a dividend may be worked out on (#559), a JSON list. */
        val dividendBases: String? = null,
        /** The part of the minimum due from admission, and the months for the rest (#560). */
        val buildupInitial: String? = null,
        val buildupMonths: Int? = null,
        /** Whether the regulator approves a dividend, and the tax on it, a percentage (#562). */
        val dividendNeedsRegulator: Boolean? = null,
        val dividendTax: String? = null,
    )

    /**
     * A tenant with the by-law [minimum] (null: not stated) and the other by-laws [bylaws], bound
     * to a pack of [flags].
     */
    fun tenant(
        flags: PackFlags = PackFlags(),
        minimum: String? = "1000",
        bylaws: Map<String, Any> = emptyMap(),
    ): Tenant {
        val pack = packs.freshPack(MARKET)
        publish(pack, FROM, flags)
        val id = bindings.insertOrganisation(market = MARKET, status = "ACTIVE")
        bindings.insertBusinessDate(id, BUSINESS_DATE)
        bindings.insertBinding(id, pack.id, "ACTIVE", effectiveFrom = FROM)
        val people = listOf(packs.bareUser("share-maker"), packs.bareUser("share-checker"))
        people.forEach { tenants.grantTenantPermissionsWithViews(id, it, *SETUP_PERMISSIONS) }
        val (maker, checker) = people
        approveBylaws(
            id,
            maker,
            checker,
            listOfNotNull(minimum?.let { "minimum_share_capital" to money(it) }).toMap() + bylaws,
            BUSINESS_DATE,
        )
        val accounts = accounts(id)
        val ledger = ledgerTenant(id, maker, checker, accounts)
        SharePostingEvent.entries.forEach { approveRule(ledger, it) }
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
        flags: PackFlags,
    ) = publish(tenant.pack, from, flags)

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

    /** Another approved mapping set of [tenant], which owes its members in another account. */
    fun mappingSetWithOtherPayable(tenant: Tenant): UUID =
        approvedMappingSet(
            mappingSets,
            ledgerTenant(tenant.id, tenant.maker, tenant.checker, tenant.accounts),
            tenant.accounts +
                (
                    AccountRole.MEMBER_PAYABLE to
                        schema.insertAccount(tenant.id, "2011", "LIABILITY")
                ),
        ).id

    /** Stores [tenant]'s switch [key] for the second person (ADR 0064 S19). */
    fun switchSecondPerson(
        tenant: Tenant,
        on: Boolean,
        key: String = "require_maker_checker_for_share_products",
    ) {
        if (!on) {
            // As an approved request of ADR 0066 leaves it: the settings routes refuse a `false`.
            bean<OrganisationSettingsStore>().upsertSetting(
                tenant.id,
                key,
                "false",
                "BOOLEAN",
                false,
                tenant.maker,
            )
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

    /** Replaces the by-laws of [tenant] with the standing ones and [more], from tomorrow. */
    fun approveBylaws(
        tenant: Tenant,
        more: Map<String, Any>,
    ) = approveBylaws(
        tenant.id,
        tenant.maker,
        tenant.checker,
        mapOf("minimum_share_capital" to money("1000")) + more,
        BUSINESS_DATE.plusDays(1),
    )

    /** A user of the tenant's context with no grant of any kind. */
    fun outsider(): UUID = packs.bareUser("share-outsider")

    private fun publish(
        pack: QueryPack,
        from: LocalDate,
        flags: PackFlags,
    ) {
        val values =
            mapOf(
                "share_refund_allowed" to flags.refundAllowed,
                "compulsory_shares_seizable" to flags.seizable,
                "share_terms_increase_requires_approval" to flags.increaseNeedsApproval,
                "share_transfer_allowed" to flags.transferAllowed,
                "share_transfer_min_holding_months" to flags.minHoldingMonths,
                "share_offset_notice_days" to flags.offsetNoticeDays,
                "dividend_allowed_bases" to flags.dividendBases,
                "share_buildup_months" to flags.buildupMonths,
                "dividend_requires_regulator_approval" to flags.dividendNeedsRegulator,
            )
        packs.approved(
            tenants.createPlatformOperator("share-pack-maker"),
            tenants.createPlatformOperator("share-pack-checker"),
            pack,
            from,
            packs.parametersOf(pack).filterNot {
                it.parameterKey in values || it.parameterKey in PERCENTAGES
            } +
                values.mapNotNull { (key, value) ->
                    value?.let { ProposedParameter(key, null, it.toString(), CITATION) }
                } +
                listOfNotNull(
                    flags.maxOwnership?.let {
                        ProposedParameter(MAX_OWNERSHIP, null, "\"$it\"", INSTRUMENT)
                    },
                    flags.buildupInitial?.let {
                        ProposedParameter(BUILDUP_INITIAL, null, "\"$it\"", INSTRUMENT)
                    },
                    flags.dividendTax?.let {
                        ProposedParameter(DIVIDEND_TAX, null, "\"$it\"", INSTRUMENT)
                    },
                ),
        )
    }

    private fun approveBylaws(
        organisation: UUID,
        maker: UUID,
        checker: UUID,
        more: Map<String, Any>,
        from: LocalDate,
    ) {
        val version =
            withRequestContext {
                bylaws.propose(
                    ProposeBylawCommand(
                        MemberActor(maker, organisation),
                        from,
                        (
                            mapOf(
                                "entrance_fee" to money("500"),
                                "exit_notice_days" to 60,
                                "dormancy_months" to 12,
                                "allowed_member_types" to listOf("INDIVIDUAL"),
                            ) + more
                        ).map { (key, value) -> BylawParameterInput(key, value) },
                    ),
                )
            }
        withRequestContext { bylaws.approve(MemberActor(checker, organisation), version.id) }
    }

    private fun money(amount: String) = mapOf("amount" to amount, "currency" to "KES")

    private fun accounts(organisation: UUID): Map<AccountRole, UUID> =
        mapOf(
            AccountRole.CLEARING to schema.insertAccount(organisation, "1010", "ASSET"),
            AccountRole.PRINCIPAL to schema.insertAccount(organisation, "1020", "ASSET"),
            AccountRole.INTEREST_RECEIVABLE to
                schema.insertAccount(organisation, "1030", "ASSET"),
            AccountRole.FEES_RECEIVABLE to schema.insertAccount(organisation, "1040", "ASSET"),
            AccountRole.MEMBER_PAYABLE to schema.insertAccount(organisation, "2010", "LIABILITY"),
            AccountRole.TAX_PAYABLE to schema.insertAccount(organisation, "2020", "LIABILITY"),
            AccountRole.DIVIDEND_RESERVE to schema.insertAccount(organisation, "3020", "EQUITY"),
            AccountRole.SHARE_CAPITAL to
                schema.insertControlAccount(
                    organisation,
                    "3010",
                    "EQUITY",
                    ControlSubledgerKind.SHARE_CAPITAL,
                ),
        )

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
        event: SharePostingEvent,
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
        // What two accounts or two branches share is stated once for each; the rest is one amount.
        val (debit, credit) =
            when (event) {
                SharePostingEvent.SHARE_TRANSFER -> "${SHARES_FACT}_OUT" to "${SHARES_FACT}_IN"

                SharePostingEvent.SHARE_OFFSET_PRINCIPAL,
                SharePostingEvent.SHARE_OFFSET_INTEREST,
                SharePostingEvent.SHARE_OFFSET_FEES,
                -> SHARES_FACT to "LOAN_PAID"

                SharePostingEvent.DIVIDEND_DECLARATION,
                SharePostingEvent.DIVIDEND_TAX,
                SharePostingEvent.DIVIDEND_PAYOUT,
                -> "DIVIDEND" to "DIVIDEND"

                else -> SHARES_FACT to SHARES_FACT
            }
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
        private const val INSTRUMENT = "LN 82 of 2020, reg 14(3)"
        private const val MAX_OWNERSHIP = "max_share_ownership_percent"
        private const val BUILDUP_INITIAL = "share_buildup_initial_percent"
        private const val DIVIDEND_TAX = "dividend_withholding_tax_percent"
        private val PERCENTAGES = setOf(MAX_OWNERSHIP, BUILDUP_INITIAL, DIVIDEND_TAX)

        /** The fact a share event states, as `ShareLedgerPosting` names it. */
        private const val SHARES_FACT = "SHARE_CAPITAL"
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
                SharePermissions.PRODUCT_PROPOSE,
                SharePermissions.PRODUCT_APPROVE,
                "settings.update",
            )
    }
}
