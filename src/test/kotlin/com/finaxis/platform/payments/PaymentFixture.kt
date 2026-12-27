package com.finaxis.platform.payments

import com.finaxis.platform.accounting.PostingRuleFixture
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.approvedMappingSet
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.time.LocalDate
import java.util.UUID

/** What a payments test needs of a tenant (#568), driven through the real services. */
internal class PaymentFixture(
    private val context: ApplicationContext,
    dsl: DSLContext,
) {
    private val tenants =
        TenantAdminOrganisationFixture(bean<OrganisationProvisioningService>(), dsl)
    private val schema = JournalSchemaFixture(dsl)

    /** An active society with one more active branch and two people who may do everything here. */
    data class Tenant(
        val id: UUID,
        val branch: UUID,
        val maker: UUID,
        val checker: UUID,
        /** An approved set that maps `SETTLEMENT` to [glAccount]. */
        val mappingSet: UUID,
        val glAccount: UUID,
    )

    /** A new society. */
    fun tenant(): Tenant {
        val owner = tenants.createPlatformOperator("payments-owner")
        val id = withRequestContext { tenants.createActiveOrganisation("PAYMENTS", owner) }
        val people = List(2) { tenants.createPlatformOperator("payments-$it") }
        people.forEach { tenants.grantTenantPermissionsWithViews(id, it, *PERMISSIONS) }
        val account = schema.insertAccount(id, "1010", "ASSET")
        val bare =
            Tenant(
                id = id,
                branch = schema.insertBranch(id, "PAY-1"),
                maker = people.first(),
                checker = people.last(),
                mappingSet = NIL,
                glAccount = account,
            )
        return bare.copy(mappingSet = mappingSet(bare, AccountRole.SETTLEMENT to account))
    }

    /** Another approved mapping set of [tenant] with one more settlement account behind it. */
    fun settlementSet(
        tenant: Tenant,
        code: String,
        currency: String = "KES",
    ): UUID =
        mappingSet(tenant, AccountRole.SETTLEMENT to settlementAccount(tenant, code, currency))

    /** One more GL account of [tenant] that a settlement account may stand on. */
    fun settlementAccount(
        tenant: Tenant,
        code: String,
        currency: String = "KES",
    ): UUID = schema.insertAccount(tenant.id, code, "ASSET", currencyCode = currency)

    /** An approved mapping set of [tenant] that maps [role] alone. */
    fun mappingSet(
        tenant: Tenant,
        role: Pair<AccountRole, UUID>,
    ): UUID = approvedMappingSet(bean<AccountMappingSetService>(), ledger(tenant), mapOf(role)).id

    /** Leaves [tenant]'s switch [key] off, as an approved request of ADR 0066 does. */
    fun switchOff(
        tenant: Tenant,
        key: String,
    ) {
        bean<OrganisationSettingsStore>().upsertSetting(
            tenant.id,
            key,
            "false",
            "BOOLEAN",
            false,
            tenant.maker,
        )
    }

    /** A person who holds nothing in any tenant. */
    fun outsider(): UUID = tenants.createPlatformOperator("payments-outsider")

    /** The accounting fixtures' view of the tenant; what it does not use is nil. */
    private fun ledger(tenant: Tenant) =
        PostingRuleFixture.Tenant(
            organisationId = tenant.id,
            branchId = tenant.branch,
            businessDate = LocalDate.EPOCH,
            cashAccountId = tenant.glAccount,
            liabilityAccountId = NIL,
            feeAccountId = NIL,
            ruleId = NIL,
            checker = tenant.checker,
            maker = tenant.maker,
        )

    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

    private companion object {
        val NIL = UUID(0, 0)
        val PERMISSIONS =
            arrayOf(
                "account_mapping.propose",
                "account_mapping.approve",
                PaymentPermissions.SETTLEMENT_PROPOSE,
                PaymentPermissions.SETTLEMENT_APPROVE,
                PaymentPermissions.PROFILE_MANAGE,
            )
    }
}
