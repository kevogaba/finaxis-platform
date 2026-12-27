package com.finaxis.platform.payments

import com.finaxis.platform.accounting.PostingRuleFixture
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.approvedMappingSet
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.iam.application.authorization.PermissionCacheInvalidator
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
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
    private val dsl: DSLContext,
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
        val branch = schema.insertBranch(id, "PAY-1")
        return adopt(id, branch, people.first() to people.last())
    }

    /**
     * Makes [organisation], which another fixture set up with [branch] and two [people], a society
     * those two may do everything of payments in; its settlement money is on account [code].
     */
    fun adopt(
        organisation: UUID,
        branch: UUID,
        people: Pair<UUID, UUID>,
        code: String = "1010",
    ): Tenant {
        val account = schema.insertAccount(organisation, code, "ASSET")
        val bare =
            Tenant(
                id = organisation,
                branch = branch,
                maker = people.first,
                checker = people.second,
                mappingSet = NIL,
                glAccount = account,
            )
        people.toList().forEach { grant(bare, it, *PERMISSIONS) }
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
    ) = store(tenant, key, "false", "BOOLEAN")

    /** Stores the setting [key] of [tenant]. */
    fun store(
        tenant: Tenant,
        key: String,
        value: String,
        type: String = "STRING",
    ) {
        bean<OrganisationSettingsStore>()
            .upsertSetting(tenant.id, key, value, type, false, tenant.maker)
    }

    /** A person who holds nothing in any tenant. */
    fun outsider(): UUID = tenants.createPlatformOperator("payments-outsider")

    /**
     * Grants [person] [codes] and the views they imply, tenant-wide or at [branch] only. What the
     * application remembers of their permissions is dropped, as a real grant does.
     */
    fun grant(
        tenant: Tenant,
        person: UUID,
        vararg codes: String,
        branch: UUID? = null,
    ) {
        if (branch == null) {
            tenants.grantTenantPermissionsWithViews(tenant.id, person, *codes)
        } else {
            tenants.grantBranchPermissionsWithViews(tenant.id, branch, person, *codes)
        }
        dsl
            .selectFrom(USER_ORGANISATION_MEMBERSHIP)
            .where(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID.eq(tenant.id))
            .and(USER_ORGANISATION_MEMBERSHIP.USER_ID.eq(person))
            .forEach { bean<PermissionCacheInvalidator>().evictMembership(checkNotNull(it.id)) }
    }

    /** The accounting fixtures' view of the tenant; what it does not use is nil. */
    fun ledger(tenant: Tenant) =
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
                PaymentPermissions.TILL_MANAGE,
                PaymentPermissions.SESSION_OPERATE,
                PaymentPermissions.SESSION_SUPERVISE,
                PaymentPermissions.TRANSFER_REQUEST,
                PaymentPermissions.TRANSFER_APPROVE,
                PaymentPermissions.STATEMENT_IMPORT,
                PaymentPermissions.PAYOUT_PREPARE,
                PaymentPermissions.PAYOUT_APPROVE,
                PaymentPermissions.PAYOUT_ACCOUNT_PROPOSE,
                PaymentPermissions.PAYOUT_ACCOUNT_APPROVE,
                PaymentPermissions.RECEIPT_RECORD,
                PaymentPermissions.RECEIPT_REVERSAL_REQUEST,
                PaymentPermissions.RECEIPT_REVERSAL_APPROVE,
                PaymentPermissions.CHECKOFF_PREPARE,
                PaymentPermissions.CHECKOFF_APPROVE,
                PaymentPermissions.SUSPENSE_RESOLVE,
                PaymentPermissions.SUSPENSE_APPROVE,
                PaymentPermissions.TELLER_APPROVE,
                PaymentPermissions.RECONCILIATION_RESOLVE,
                PaymentPermissions.DAY_END_CARRY_FORWARD,
                "business_date.advance",
                "business_date.override",
                "cob.start",
                "posting_rule.create",
                "posting_rule.update",
                "posting_rule.submit",
                "posting_rule.approve",
            )
    }
}
