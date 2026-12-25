package com.finaxis.platform.shares

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.context.ActorContext
import com.finaxis.platform.common.context.BranchContext
import com.finaxis.platform.common.context.RequestContext
import com.finaxis.platform.common.context.RequestContexts
import com.finaxis.platform.common.context.TenantContext
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.MemberSchemaFixture
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import com.finaxis.platform.shares.ShareProductFixture.Tenant
import com.finaxis.platform.shares.application.account.ContributeSharesCommand
import com.finaxis.platform.shares.application.account.ShareMovementService
import com.finaxis.platform.shares.application.product.CreateShareProductCommand
import com.finaxis.platform.shares.application.product.ShareProductService
import com.finaxis.platform.shares.application.product.ShareProductVersionService
import com.finaxis.platform.shares.application.product.ShareTerms
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.SharePermissions
import com.finaxis.platform.shares.domain.ShareRefundRule
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A society that can take share payments (#554): what [ShareProductFixture] gives, with a branch,
 * open books and a product whose terms are in force. Contributions have no route of their own yet,
 * so they are made through the service, in the transaction a route will open.
 */
internal class ShareAccountFixture(
    private val context: ApplicationContext,
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    /** The products, packs and settings of the tenant. */
    val products = ShareProductFixture(context, dsl, database)
    private val tenants =
        TenantAdminOrganisationFixture(bean<OrganisationProvisioningService>(), dsl)
    private val journals = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)

    /** A tenant with a branch and a product to pay for, and one who may post and see. */
    data class Society(
        val tenant: Tenant,
        val branch: UUID,
        val product: UUID,
        val poster: UUID,
    ) {
        val id: UUID = tenant.id
    }

    /** A society whose pack caps one member at [cap] percent and whose by-laws ask [minimum]. */
    fun society(
        cap: String? = "100",
        minimum: String = "1000",
    ): Society {
        val tenant = products.tenant(PackFlags(maxOwnership = cap), minimum)
        val branch = branch(tenant.id, "HQ")
        openBooks(tenant)
        return Society(
            tenant = tenant,
            branch = branch,
            product = product(tenant, "ORD"),
            poster = officer(tenant.id, SharePermissions.MOVEMENT_POST),
        )
    }

    /** The fiscal period of [tenant]'s business date, open, and its journal counter. */
    private fun openBooks(tenant: Tenant) {
        val today = tenant.today
        val now = OffsetDateTime.now()
        val year =
            dsl
                .insertInto(ACCOUNTING_FISCAL_YEAR)
                .set(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID, tenant.id)
                .set(ACCOUNTING_FISCAL_YEAR.YEAR_CODE, "FY${today.year}")
                .set(ACCOUNTING_FISCAL_YEAR.YEAR_NAME, "Financial year ${today.year}")
                .set(ACCOUNTING_FISCAL_YEAR.START_DATE, today.withDayOfYear(1))
                .set(ACCOUNTING_FISCAL_YEAR.END_DATE, today.withDayOfYear(today.lengthOfYear()))
                .set(ACCOUNTING_FISCAL_YEAR.CREATED_AT, now)
                .set(ACCOUNTING_FISCAL_YEAR.UPDATED_AT, now)
                .returning(ACCOUNTING_FISCAL_YEAR.ID)
                .fetchSingle()
                .id!!
        dsl
            .insertInto(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID, tenant.id)
            .set(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID, year)
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, today.monthValue)
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME, "Period ${today.monthValue}")
            .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, today.withDayOfMonth(1))
            .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, today.withDayOfMonth(today.lengthOfMonth()))
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, "OPEN")
            .set(ACCOUNTING_FISCAL_PERIOD.CREATED_AT, now)
            .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_AT, now)
            .execute()
        journals.insertJournalCounter(tenant.id, 1)
    }

    /** An ACTIVE branch [code] of the organisation. */
    fun branch(
        organisation: UUID,
        code: String,
    ): UUID = members.branch(organisation, code)

    /** A product [code] of [tenant], its terms approved from today; par 20, minimum paid 1000. */
    fun product(
        tenant: Tenant,
        code: String,
        shareClass: ShareClass = ShareClass.COMPULSORY,
    ): UUID =
        withRequestContext {
            val maker = ShareActor(tenant.maker, tenant.id)
            val created =
                bean<ShareProductService>().create(
                    CreateShareProductCommand(maker, code, "Shares $code", shareClass),
                )
            approveTerms(tenant, created.id, tenant.mappingSetId)
            created.id
        }

    /** Approves the next terms of [product] in [tenant], from today, posting by [mappingSet]. */
    fun approveTerms(
        tenant: Tenant,
        product: UUID,
        mappingSet: UUID,
    ) = withRequestContext {
        val versions = bean<ShareProductVersionService>()
        val terms =
            ShareTerms(
                effectiveFrom = tenant.today,
                parValue = BigDecimal("20"),
                minimumPaid = BigDecimal("1000"),
                transferable = true,
                refundRule = ShareRefundRule.NEVER,
                seizableOnDefault = false,
                mappingSetId = mappingSet,
                regulatorApprovalReference = null,
            )
        val version = versions.propose(ShareActor(tenant.maker, tenant.id), product, terms)
        versions.approve(ShareActor(tenant.checker, tenant.id), version.id)
    }

    /** A member [number] of [society]'s branch, `ACTIVE` unless [status] says otherwise. */
    fun member(
        society: Society,
        number: String?,
        status: String = "ACTIVE",
        branch: UUID = society.branch,
    ): UUID = members.member(society.id, branch, MemberSchemaFixture.Row(number, status))

    /** A person holding [codes], and the views they imply, tenant-wide or at [branch] only. */
    fun officer(
        organisation: UUID,
        vararg codes: String,
        branch: UUID? = null,
    ): UUID {
        val person = products.outsider()
        grant(organisation, person, codes, branch)
        return person
    }

    /** Lets [person] reverse as well, in the ledger too. */
    fun grantReversal(
        society: Society,
        person: UUID,
    ) = grant(
        society.id,
        person,
        arrayOf(SharePermissions.MOVEMENT_REVERSE, "journal.reverse"),
        null,
    )

    private fun grant(
        organisation: UUID,
        person: UUID,
        codes: Array<out String>,
        branch: UUID?,
    ) {
        withRequestContext {
            if (branch == null) {
                tenants.grantTenantPermissionsWithViews(organisation, person, *codes)
            } else {
                tenants.grantBranchPermissionsWithViews(organisation, branch, person, *codes)
            }
        }
    }

    /** Takes [amount] for shares from [member] as [by], in a posting transaction of its own. */
    @Suppress("LongParameterList") // Named at each call; most take the defaults.
    fun contribute(
        society: Society,
        member: UUID,
        amount: String,
        reference: String = "receipt-${uuidV7()}",
        by: UUID = society.poster,
        product: UUID = society.product,
    ): PostingReceipt {
        val command =
            ContributeSharesCommand(
                ShareActor(by, society.id),
                member,
                product,
                BigDecimal(amount),
                reference,
            )
        return asOfficer(society, by, sessionBranch(member)) {
            bean<PostingTransactions>().execute("share contribution test") {
                bean<ShareMovementService>().contribute(command)
            }
        }
    }

    /** Runs [block] as a request of [person] in [branch] would, which the ledger checks. */
    fun <T> asOfficer(
        society: Society,
        person: UUID,
        branch: UUID,
        block: () -> T,
    ): T =
        RequestContexts.with(
            RequestContext(
                tenant = TenantContext(society.id),
                branch = BranchContext(branch),
                actor = ActorContext(person, null, null, null),
            ),
        ) { withRequestContext { block() } }

    private fun sessionBranch(member: UUID): UUID =
        dsl
            .select(MEMBER.HOME_BRANCH_ID)
            .from(MEMBER)
            .where(MEMBER.ID.eq(member))
            .fetchSingle()
            .value1()!!

    /** Stores the society's switch for the second person on a share reversal (ADR 0064 S19). */
    fun switchReversals(
        society: Society,
        on: Boolean,
    ) = products.switchSecondPerson(
        society.tenant,
        on,
        TenantSettingCatalog.MAKER_CHECKER_SHARE_REVERSALS_KEY,
    )

    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)
}
